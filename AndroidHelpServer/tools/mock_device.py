#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
AndroidHelp 最小模拟设备（Mock Device）
=======================================
按 docs/PROTOCOL.md（协议版本 1）实现的服务端联调用模拟被控端：
  - 主动出站连接服务端 /ws，带 Authorization: Bearer <token> 鉴权；
  - 发送 hello / 回应 ping / 周期上报 device.status；
  - 终端：terminal.open 后输出 mock-sh# 提示符，原样回显输入（Ctrl+C 回显 ^C，exit 结束会话）；
  - 投屏：screen.start 后按协议发送伪造的 SPS/PPS 与 H.264 帧（数据是随机字节，仅用于验证
          路由/订阅/控制台界面状态，浏览器 WebCodecs 可能解码失败，属正常现象）；
  - 文件：内存假文件系统（file.list/stat/mkdir/rename/delete/download/upload 全支持）；
  - 应用：假应用列表，APK 安装/卸载/启动/强停/启停均返回成功；
  - 输入：input.touch/tap/swipe/text/key 返回成功（input.text 校验 ASCII）。

用法：
  python tools/mock_device.py --url ws://127.0.0.1:8080/ws --token <设备接入 Token> --name "Mock Pixel 8"

依赖：Python 3.9+，websockets >= 13（pip install "websockets>=13"）
"""
import argparse
import asyncio
import hashlib
import json
import random
import re
import signal
import struct
import sys
import time
import uuid

try:
    from websockets.asyncio.client import connect
    from websockets.exceptions import ConnectionClosed, InvalidStatus
except Exception as exc:  # pragma: no cover
    print("需要 websockets >= 13：pip install \"websockets>=13\"（导入失败：%s）" % exc, file=sys.stderr)
    sys.exit(1)

HEADER = struct.Struct(">BBHII")
FRAME_SCREEN = 0x01
FRAME_CODEC = 0x02
FRAME_TERM_IN = 0x10
FRAME_TERM_OUT = 0x11
FRAME_DL = 0x20
FRAME_UL = 0x21
FRAME_INSTALL = 0x22
FLAG_KEYFRAME = 0x01

PKG_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")
FAKE_SPS_PPS = (b"\x00\x00\x00\x01\x67\x42\x00\x1e\x9a\x74\x0b\x0f\xc8"
                b"\x00\x00\x00\x01\x68\xce\x3c\x80")


def now_ms() -> int:
    return int(time.time() * 1000)


class ProtoError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def new_id() -> str:
    return "ah-" + format(int(time.time() * 1000), "x") + "-" + uuid.uuid4().hex[:6]


class MockDevice:
    def __init__(self, args):
        self.args = args
        self.ws = None
        self.send_lock = asyncio.Lock()
        self.hello_id = None
        self.term_seq = 1
        self.stream_seq = 1
        self.transfer_seq = 1
        self.ping_seq = 0
        self.ping_waiters = {}
        self.tasks = []
        self.terminals = {}
        self.screen = None
        self.downloads = {}
        self.uploads = {}
        self.partials = {}       # path -> bytearray（.ahpart 临时文件）
        self.install = None
        self.cpu_usage = 12.0
        self.status_timer = None
        self.ping_timer = None
        self.closed_by_signal = False

        # 内存假文件系统
        now = now_ms()
        self.fs = {
            "/sdcard": {"type": "dir", "mtime": now - 86400000, "mode": "771"},
            "/sdcard/Download": {"type": "dir", "mtime": now - 3600000, "mode": "771"},
            "/sdcard/DCIM": {"type": "dir", "mtime": now - 7200000, "mode": "771"},
            "/sdcard/DCIM/Camera": {"type": "dir", "mtime": now - 7200000, "mode": "771"},
            "/sdcard/DCIM/Camera/IMG_0001.jpg": {"type": "file", "data": b"\xff\xd8\xff\xe0" + b"mock-jpeg" * 200 + b"\xff\xd9", "mtime": now - 7000000, "mode": "660"},
            "/sdcard/a.txt": {"type": "file", "data": b"hello AndroidHelp\n", "mtime": now - 600000, "mode": "660"},
            "/sdcard/big.bin": {"type": "file", "data": os_urandom_bytes(2 * 1024 * 1024), "mtime": now - 120000, "mode": "660"},
            "/sdcard/\u4e2d\u6587\u540d\u79f0.txt": {"type": "file", "data": "\u4f60\u597d\uff0cAndroidHelp\uff01\n".encode("utf-8"), "mtime": now - 300000, "mode": "644"},
            "/data/local/tmp": {"type": "dir", "mtime": now - 86400000, "mode": "771"},
        }
        self.apps = [
            {"packageName": "com.example.notes", "label": "示例笔记", "versionName": "1.2.3", "versionCode": 123, "isSystem": False, "enabled": True},
            {"packageName": "com.example.camera2", "label": "示例相机", "versionName": "3.0.1", "versionCode": 301, "isSystem": False, "enabled": True},
            {"packageName": "com.android.settings", "label": "设置", "versionName": "16", "versionCode": 36, "isSystem": True, "enabled": True},
            {"packageName": "com.android.chrome", "label": "Chrome", "versionName": "131.0", "versionCode": 131, "isSystem": True, "enabled": True},
            {"packageName": "com.example.disabled", "label": "已停用的示例应用", "versionName": "0.9", "versionCode": 9, "isSystem": False, "enabled": False},
        ]

    # ------------------------------------------------------------------
    # 基础收发
    # ------------------------------------------------------------------
    def log(self, *a):
        print(time.strftime("[%H:%M:%S]"), *a, flush=True)

    async def send_json(self, obj):
        data = json.dumps(obj, ensure_ascii=False)
        async with self.send_lock:
            await self.ws.send(data)

    async def send_binary(self, ftype: int, flags: int, channel: int, payload: bytes):
        frame = HEADER.pack(ftype, flags, 0, channel, len(payload)) + payload
        async with self.send_lock:
            await self.ws.send(frame)

    async def reply(self, env, payload=None, ok=True, code=None, message=None):
        obj = {"version": 1, "id": new_id(), "type": env.get("type"), "reqId": env.get("id"), "ts": now_ms(), "ok": ok}
        if ok:
            if payload is not None:
                obj["payload"] = payload
        else:
            obj["error"] = {"code": code or "E_INTERNAL", "message": message or "mock error"}
        await self.send_json(obj)

    async def reply_error(self, env, code, message):
        await self.reply(env, ok=False, code=code, message=message)

    async def event(self, typ, payload):
        await self.send_json({"version": 1, "id": new_id(), "type": typ, "ts": now_ms(), "payload": payload})

    # ------------------------------------------------------------------
    # 设备信息与状态
    # ------------------------------------------------------------------
    def device_info(self):
        a = self.args
        return {
            "deviceName": a.name,
            "model": a.model,
            "manufacturer": a.manufacturer,
            "brand": a.brand,
            "androidVersion": a.android,
            "sdkInt": a.sdk,
            "appVersion": "1.0.0-mock",
            "appVersionCode": 1,
            "privilegeMode": a.privilege,
            "privilegeSummary": {"root": "Root（uid=0）", "shizuku": "Shizuku（uid=2000）", "none": "未授权"}.get(a.privilege, a.privilege),
            "screen": {"width": 1080, "height": 2400, "densityDpi": 420, "rotation": 0},
            "kernelVersion": "5.15.123-android14-mock",
            "protocolVersion": 1,
            "capabilities": ["terminal", "screen", "input", "files", "apps", "device"],
            "locale": "zh-CN",
        }

    def status_payload(self):
        # CPU 使用率随机游走，其余固定
        self.cpu_usage = max(2.0, min(95.0, self.cpu_usage + random.uniform(-4, 4)))
        total_mem = 8 * 1024 ** 3
        avail_mem = 3 * 1024 ** 3
        used_mem = total_mem - avail_mem
        total_st = 128 * 1024 ** 3
        free_st = 60 * 1024 ** 3
        used_st = total_st - free_st
        return {
            "timestamp": now_ms(),
            "battery": {"percent": 86, "charging": True, "plugged": "usb", "temperatureC": 31.5, "voltageMv": 4100, "health": "good"},
            "cpu": {"usagePercent": round(self.cpu_usage, 1), "cores": 8, "load1": 1.2, "load5": 0.9, "load15": 0.7},
            "memory": {"totalBytes": total_mem, "availableBytes": avail_mem, "usedBytes": used_mem, "usagePercent": round(used_mem / total_mem * 100, 1)},
            "storage": {"totalBytes": total_st, "freeBytes": free_st, "usedBytes": used_st, "usagePercent": round(used_st / total_st * 100, 1)},
            "network": {"connected": True, "type": "wifi", "ipv4": ["192.168.1.50"], "ipv6": ["2408:8207:1234::5"]},
            "screen": {"on": True, "locked": False, "rotation": 0, "width": 1080, "height": 2400},
            "uptimeSeconds": 123456,
            "model": self.args.model,
            "androidVersion": self.args.android,
            "sdkInt": self.args.sdk,
            "privilegeMode": self.args.privilege,
        }

    async def h_device_info_get(self, env, p):
        await self.reply(env, self.device_info())

    async def h_device_status_get(self, env, p):
        await self.reply(env, self.status_payload())

    async def status_loop(self):
        try:
            await asyncio.sleep(1.0)
            while True:
                await self.event("device.status", self.status_payload())
                await asyncio.sleep(max(1.0, float(self.args.status_interval)))
        except asyncio.CancelledError:
            pass
        except ConnectionClosed:
            pass

    async def ping_loop(self):
        try:
            while True:
                self.ping_seq += 1
                pid = "mock-ping-%d" % self.ping_seq
                ts = now_ms()
                self.ping_waiters[pid] = asyncio.get_event_loop().create_future()
                await self.send_json({"version": 1, "id": pid, "type": "ping", "ts": ts, "payload": {"ts": ts}})
                await asyncio.sleep(15)
        except asyncio.CancelledError:
            pass
        except ConnectionClosed:
            pass

    # ------------------------------------------------------------------
    # 终端
    # ------------------------------------------------------------------
    async def h_terminal_open(self, env, p):
        if self.args.privilege == "none":
            raise ProtoError("E_NO_PRIVILEGE", "未获得 Root 或 Shizuku 授权")
        cols = int(p.get("cols") or 80)
        rows = int(p.get("rows") or 24)
        if cols < 1 or cols > 1000 or rows < 1 or rows > 1000:
            raise ProtoError("E_BAD_REQUEST", "cols/rows 越界")
        shell = p.get("shell") or "sh"
        if shell not in ("sh", "bash"):
            raise ProtoError("E_BAD_REQUEST", "不支持的 shell")
        sid = self.term_seq
        self.term_seq += 1
        self.terminals[sid] = {"cols": cols, "rows": rows}
        await self.reply(env, {"sessionId": sid, "cols": cols, "rows": rows, "shell": "/system/bin/sh", "privilegeMode": self.args.privilege})
        await self.send_binary(FRAME_TERM_OUT, 0, sid, ("mock-sh (%dx%d) # " % (cols, rows)).encode())

    async def h_terminal_resize(self, env, p):
        sid = int(p.get("sessionId") or 0)
        if sid not in self.terminals:
            raise ProtoError("E_SESSION_NOT_FOUND", "终端会话不存在")
        cols = int(p.get("cols") or 0)
        rows = int(p.get("rows") or 0)
        if cols < 1 or cols > 1000 or rows < 1 or rows > 1000:
            raise ProtoError("E_BAD_REQUEST", "cols/rows 越界")
        self.terminals[sid]["cols"] = cols
        self.terminals[sid]["rows"] = rows
        await self.reply(env, None)
        self.log("terminal.resize session=%d -> %dx%d" % (sid, cols, rows))

    async def h_terminal_close(self, env, p):
        sid = int(p.get("sessionId") or 0)
        if sid not in self.terminals:
            raise ProtoError("E_SESSION_NOT_FOUND", "终端会话不存在")
        self.terminals.pop(sid, None)
        await self.reply(env, None)
        await self.event("terminal.exit", {"sessionId": sid, "exitCode": 0, "signal": 1})

    async def on_term_input(self, sid, data: bytes):
        if sid not in self.terminals:
            return
        try:
            text = data.decode("utf-8", "replace")
        except Exception:
            text = ""
        self.log("term[%d] input %r" % (sid, text[:80]))
        if data == b"\x03":
            await self.send_binary(FRAME_TERM_OUT, 0, sid, b"^C\r\nmock-sh# ")
            return
        if text.strip() in ("exit", "logout") and ("\n" in text or "\r" in text):
            self.terminals.pop(sid, None)
            await self.send_binary(FRAME_TERM_OUT, 0, sid, b"logout\r\n")
            await self.event("terminal.exit", {"sessionId": sid, "exitCode": 0, "signal": 0})
            return
        out = data
        if "\n" in text or "\r" in text:
            out = data.replace(b"\r", b"") + b"\r\nmock-sh# "
        await self.send_binary(FRAME_TERM_OUT, 0, sid, out)

    # ------------------------------------------------------------------
    # 投屏
    # ------------------------------------------------------------------
    async def h_screen_start(self, env, p):
        if self.screen and self.screen.get("running"):
            raise ProtoError("E_SCREEN_ALREADY_RUNNING", "已有投屏会话进行中")
        if self.args.no_screen:
            raise ProtoError("E_SCREEN_PERMISSION_REQUIRED", "手机端尚未授权投屏")
        scale = p.get("scale") or "720p"
        if scale not in ("original", "1080p", "720p"):
            raise ProtoError("E_BAD_REQUEST", "scale 非法")
        bit_rate = max(100000, min(50000000, int(p.get("bitRate") or 4000000)))
        frame_rate = max(5, min(60, int(p.get("frameRate") or 30)))
        w, h = (720, 1600) if scale == "720p" else (1080, 2400)
        sid = self.stream_seq
        self.stream_seq += 1
        self.screen = {
            "running": True, "streamId": sid, "width": w, "height": h, "bitRate": bit_rate,
            "frameRate": frame_rate, "rotation": 0, "codec": "h264", "pts": 0, "keyframe_next": True, "config_sent": False,
        }
        await self.reply(env, {
            "streamId": sid, "width": w, "height": h, "bitRate": bit_rate, "frameRate": frame_rate, "codec": "h264", "rotation": 0,
        })
        task = asyncio.create_task(self.screen_loop(sid))
        self.tasks.append(task)
        self.log("screen.start stream=%d %dx%d fps=%d bitrate=%d" % (sid, w, h, frame_rate, bit_rate))

    async def screen_loop(self, sid):
        fps = max(1, min(60, int(self.args.screen_fps)))
        key_every = max(1, fps * 2)  # 每 2 秒一个关键帧（与真实客户端一致）
        n = 0
        try:
            await asyncio.sleep(0.05)
            while True:
                s = self.screen
                if not s or not s.get("running") or s["streamId"] != sid:
                    return
                if not s["config_sent"]:
                    await self.send_binary(FRAME_CODEC, 0, sid, FAKE_SPS_PPS)
                    s["config_sent"] = True
                s["pts"] += int(1_000_000 / fps)
                key = bool(s["keyframe_next"]) or (n > 0 and n % key_every == 0)
                s["keyframe_next"] = False
                if key:
                    au = b"\x00\x00\x00\x01\x65" + random.randbytes(random.randint(800, 1800))
                else:
                    au = b"\x00\x00\x00\x01\x41" + random.randbytes(random.randint(150, 600))
                payload = struct.pack(">q", s["pts"]) + au
                await self.send_binary(FRAME_SCREEN, FLAG_KEYFRAME if key else 0, sid, payload)
                n += 1
                await asyncio.sleep(1.0 / fps)
        except asyncio.CancelledError:
            pass
        except ConnectionClosed:
            pass

    def _current_stream_id(self, p):
        if p.get("streamId") is not None:
            return int(p.get("streamId"))
        return self.screen["streamId"] if self.screen and self.screen.get("running") else None

    async def h_screen_keyframe(self, env, p):
        if not self.screen or not self.screen.get("running"):
            raise ProtoError("E_SCREEN_NOT_RUNNING", "当前没有投屏会话")
        if self._current_stream_id(p) != self.screen["streamId"]:
            raise ProtoError("E_BAD_REQUEST", "streamId 与当前投屏会话不符")
        self.screen["keyframe_next"] = True
        await self.reply(env, None)

    async def h_screen_stop(self, env, p):
        if not self.screen or not self.screen.get("running"):
            raise ProtoError("E_SCREEN_NOT_RUNNING", "当前没有投屏会话")
        sid = self.screen["streamId"]
        if self._current_stream_id(p) != sid:
            raise ProtoError("E_BAD_REQUEST", "streamId 与当前投屏会话不符")
        self.screen["running"] = False
        await self.reply(env, None)
        await self.event("screen.stopped", {"streamId": sid, "reason": "requested"})

    # ------------------------------------------------------------------
    # 输入注入
    # ------------------------------------------------------------------
    @staticmethod
    def _norm(p, *keys):
        for k in keys:
            v = p.get(k)
            if not isinstance(v, (int, float)) or v < 0 or v > 1:
                raise ProtoError("E_BAD_REQUEST", "坐标 %s 必须是 0~1 的归一化数值" % k)

    async def h_input_touch(self, env, p):
        action = p.get("action")
        if action not in ("down", "move", "up"):
            raise ProtoError("E_BAD_REQUEST", "action 非法")
        self._norm(p, "x", "y")
        await self.reply(env, {"queued": True})

    async def h_input_tap(self, env, p):
        self._norm(p, "x", "y")
        await self.reply(env, {"output": "tap ok"})

    async def h_input_swipe(self, env, p):
        self._norm(p, "x1", "y1", "x2", "y2")
        await self.reply(env, {"output": "swipe ok"})

    async def h_input_text(self, env, p):
        text = p.get("text")
        if not isinstance(text, str) or not text:
            raise ProtoError("E_BAD_REQUEST", "text 不能为空")
        if len(text) > 4096 or any(not (0x20 <= ord(ch) <= 0x7e) for ch in text):
            raise ProtoError("E_UNSUPPORTED_TEXT", "input text 仅支持 ASCII 可见字符 0x20~0x7E")
        self.log("input.text %r" % text)
        await self.reply(env, {"output": "text ok"})

    async def h_input_key(self, env, p):
        key = p.get("key")
        if key is None or str(key) == "":
            raise ProtoError("E_BAD_REQUEST", "key 不能为空")
        self.log("input.key %s" % key)
        await self.reply(env, {"key": str(key), "output": "key ok"})

    # ------------------------------------------------------------------
    # 文件系统（内存）
    # ------------------------------------------------------------------
    def _check_abs(self, path):
        if not isinstance(path, str) or not path.startswith("/") or "\x00" in path:
            raise ProtoError("E_INVALID_PATH", "路径必须是设备绝对路径")
        parts = []
        for seg in path.split("/"):
            if seg in ("", "."):
                continue
            if seg == "..":
                if parts:
                    parts.pop()
            else:
                parts.append(seg)
        return "/" + "/".join(parts)

    def _parent(self, path):
        if path == "/":
            return "/"
        return path.rsplit("/", 1)[0] or "/"

    def _children(self, dirpath):
        prefix = "/" if dirpath == "/" else dirpath + "/"
        out = []
        for p in self.fs:
            if p == dirpath or not p.startswith(prefix):
                continue
            rest = p[len(prefix):]
            if "/" not in rest:
                out.append(p)
        return sorted(out, key=lambda q: (0 if self.fs[q]["type"] == "dir" else 1, q.rsplit("/", 1)[-1].lower()))

    def _entry(self, path):
        node = self.fs[path]
        size = len(node.get("data", b"")) if node["type"] == "file" else 4096
        return {
            "name": path.rsplit("/", 1)[-1] or "/", "path": path, "type": node["type"],
            "size": size, "mtimeMs": int(node.get("mtime", now_ms())), "mode": node.get("mode", "660"),
        }

    def _stat_payload(self, path):
        node = self.fs[path]
        size = len(node.get("data", b"")) if node["type"] == "file" else 4096
        return {
            "path": path, "type": node["type"], "size": size, "mtimeMs": int(node.get("mtime", now_ms())),
            "mode": node.get("mode", "660"), "readable": True, "writable": True, "executable": node["type"] == "dir",
        }

    def _remove_tree(self, path):
        keys = [p for p in self.fs if p == path or p.startswith(path + "/")]
        for p in keys:
            self.fs.pop(p, None)
        return len(keys)

    async def h_file_list(self, env, p):
        path = self._check_abs(p.get("path"))
        if path not in self.fs:
            raise ProtoError("E_NOT_FOUND", "路径不存在：" + path)
        if self.fs[path]["type"] != "dir":
            raise ProtoError("E_NOT_DIRECTORY", "不是目录：" + path)
        await self.reply(env, {"path": path, "entries": [self._entry(c) for c in self._children(path)]})

    async def h_file_stat(self, env, p):
        path = self._check_abs(p.get("path"))
        if path not in self.fs:
            raise ProtoError("E_NOT_FOUND", "路径不存在：" + path)
        await self.reply(env, self._stat_payload(path))

    async def h_file_mkdir(self, env, p):
        path = self._check_abs(p.get("path"))
        parents = p.get("parents", True)
        if path in self.fs:
            if self.fs[path]["type"] == "dir":
                await self.reply(env, {"path": path})
                return
            raise ProtoError("E_ALREADY_EXISTS", "目标已存在且不是目录")
        parent = self._parent(path)
        if parent not in self.fs:
            if not parents:
                raise ProtoError("E_NOT_FOUND", "父目录不存在")
            # 逐级创建
            acc = ""
            for seg in [s for s in parent.split("/") if s]:
                acc += "/" + seg
                if acc not in self.fs:
                    self.fs[acc] = {"type": "dir", "mtime": now_ms(), "mode": "771"}
        elif self.fs[parent]["type"] != "dir":
            raise ProtoError("E_NOT_DIRECTORY", "父路径不是目录")
        self.fs[path] = {"type": "dir", "mtime": now_ms(), "mode": "771"}
        await self.reply(env, {"path": path})

    async def h_file_rename(self, env, p):
        src = self._check_abs(p.get("src"))
        dst = self._check_abs(p.get("dst"))
        if src == dst or src == "/" or dst == "/":
            raise ProtoError("E_BAD_REQUEST", "源与目标非法")
        if src not in self.fs:
            raise ProtoError("E_NOT_FOUND", "源不存在")
        if dst in self.fs:
            raise ProtoError("E_ALREADY_EXISTS", "目标已存在")
        if self.fs[src]["type"] == "dir" and dst.startswith(src + "/"):
            raise ProtoError("E_BAD_REQUEST", "不能把目录移动到自己的子目录")
        parent = self._parent(dst)
        if parent not in self.fs:
            raise ProtoError("E_NOT_FOUND", "目标父目录不存在")
        if self.fs[parent]["type"] != "dir":
            raise ProtoError("E_NOT_DIRECTORY", "目标父路径不是目录")
        moved = {}
        for k in [q for q in self.fs if q == src or q.startswith(src + "/")]:
            newk = dst + k[len(src):]
            moved[newk] = self.fs.pop(k)
        self.fs.update(moved)
        await self.reply(env, {"src": src, "dst": dst})

    async def h_file_delete(self, env, p):
        path = self._check_abs(p.get("path"))
        recursive = bool(p.get("recursive", False))
        if path == "/":
            raise ProtoError("E_BAD_REQUEST", "拒绝删除根目录")
        if path not in self.fs:
            raise ProtoError("E_NOT_FOUND", "路径不存在")
        node = self.fs[path]
        if node["type"] == "dir":
            kids = [q for q in self.fs if q.startswith(path + "/")]
            if kids and not recursive:
                raise ProtoError("E_NOT_EMPTY", "目录非空")
            deleted = self._remove_tree(path)
        else:
            self.fs.pop(path, None)
            deleted = 1
        await self.reply(env, {"path": path, "deleted": deleted})

    async def h_file_download_start(self, env, p):
        path = self._check_abs(p.get("path"))
        if path not in self.fs:
            raise ProtoError("E_NOT_FOUND", "文件不存在：" + path)
        if self.fs[path]["type"] == "dir":
            raise ProtoError("E_IS_DIRECTORY", "不能下载目录")
        data = bytes(self.fs[path].get("data", b""))
        try:
            offset = int(p.get("offset") or 0)
            chunk = int(p.get("chunkSize") or 262144)
        except Exception:
            raise ProtoError("E_BAD_REQUEST", "offset/chunkSize 非法")
        if offset < 0 or offset > len(data):
            raise ProtoError("E_BAD_REQUEST", "offset 越界")
        chunk = max(16 * 1024, min(512 * 1024, chunk))
        tid = self.transfer_seq
        self.transfer_seq += 1
        self.downloads[tid] = {"cancelled": False, "task": None}
        await self.reply(env, {"transferId": tid, "path": path, "size": len(data), "offset": offset, "chunkSize": chunk})
        task = asyncio.create_task(self.download_loop(tid, path, data, offset, chunk))
        self.downloads[tid]["task"] = task
        self.tasks.append(task)

    async def download_loop(self, tid, path, data: bytes, offset: int, chunk: int):
        total = len(data)
        try:
            pos = offset
            last_progress = time.monotonic()
            last_pct = -1.0
            while pos < total:
                if self.downloads.get(tid, {}).get("cancelled"):
                    return
                part = data[pos:pos + chunk]
                await self.send_binary(FRAME_DL, 0, tid, struct.pack(">q", pos) + part)
                pos += len(part)
                pct = (pos / total * 100.0) if total else 100.0
                if time.monotonic() - last_progress >= 0.5 or abs(pct - last_pct) >= 5.0:
                    last_progress = time.monotonic()
                    last_pct = pct
                    await self.event("file.transfer.progress", {
                        "transferId": tid, "direction": "download", "path": path,
                        "transferred": pos, "total": total, "percent": round(pct, 2),
                    })
                if self.args.chunk_delay > 0:
                    await asyncio.sleep(self.args.chunk_delay)
            if self.downloads.get(tid, {}).get("cancelled"):
                return
            payload = {"transferId": tid, "direction": "download", "path": path, "size": total}
            if offset == 0:
                payload["sha256"] = hashlib.sha256(data).hexdigest()
            await self.event("file.transfer.complete", payload)
        except asyncio.CancelledError:
            pass
        except ConnectionClosed:
            pass
        finally:
            self.downloads.pop(tid, None)

    async def h_file_download_cancel(self, env, p):
        tid = int(p.get("transferId") or 0)
        t = self.downloads.get(tid)
        if t is None:
            raise ProtoError("E_TRANSFER_NOT_FOUND", "transferId 不存在")
        t["cancelled"] = True
        task = t.get("task")
        if task:
            task.cancel()
        await self.reply(env, None)

    async def h_file_upload_start(self, env, p):
        path = self._check_abs(p.get("path"))
        try:
            size = int(p.get("size"))
            offset = int(p.get("offset") or 0)
        except Exception:
            raise ProtoError("E_BAD_REQUEST", "size/offset 非法")
        if size < 0 or offset < 0 or offset > size:
            raise ProtoError("E_BAD_REQUEST", "size/offset 非法")
        overwrite = bool(p.get("overwrite", True))
        sha_expected = (p.get("sha256") or "").lower() or None
        chunk = max(16 * 1024, min(512 * 1024, int(p.get("chunkSize") or 262144)))
        parent = self._parent(path)
        if parent not in self.fs:
            raise ProtoError("E_NOT_FOUND", "父目录不存在")
        if self.fs[parent]["type"] != "dir":
            raise ProtoError("E_NOT_DIRECTORY", "父路径不是目录")
        if path in self.fs and self.fs[path]["type"] == "dir":
            raise ProtoError("E_IS_DIRECTORY", "目标是一个目录")
        if offset == 0:
            if path in self.fs and not overwrite:
                raise ProtoError("E_ALREADY_EXISTS", "目标已存在且 overwrite=false")
            self.partials[path] = bytearray()
        else:
            buf = self.partials.get(path)
            if buf is None or len(buf) != offset:
                raise ProtoError("E_RESUME_MISMATCH", "续传失败：临时文件不存在或大小与 offset 不一致")
        tid = self.transfer_seq
        self.transfer_seq += 1
        self.uploads[tid] = {
            "path": path, "size": size, "offset": offset, "overwrite": overwrite, "sha256": sha_expected,
            "chunkSize": chunk, "expected": offset, "last_progress": 0.0, "last_pct": -1.0,
        }
        await self.reply(env, {"transferId": tid, "path": path, "offset": offset, "chunkSize": chunk, "tempPath": path + ".ahpart"})

    async def on_upload_frame(self, tid, payload: bytes):
        task = self.uploads.get(tid)
        if not task:
            return
        if len(payload) < 8:
            await self.fail_upload(tid, "数据帧缺少 offset")
            return
        (offset,) = struct.unpack(">q", payload[:8])
        data = payload[8:]
        if offset != task["expected"]:
            await self.fail_upload(tid, "数据块 offset 不连续（期望 %d，收到 %d）" % (task["expected"], offset))
            return
        if offset + len(data) > task["size"]:
            await self.fail_upload(tid, "数据超出声明大小")
            return
        buf = self.partials.setdefault(task["path"], bytearray())
        if len(buf) < offset:
            await self.fail_upload(tid, "临时文件大小异常")
            return
        del buf[offset:]
        buf.extend(data)
        task["expected"] = offset + len(data)
        now = time.monotonic()
        pct = (task["expected"] / task["size"] * 100.0) if task["size"] else 100.0
        if now - task["last_progress"] >= 0.5 or abs(pct - task["last_pct"]) >= 5.0:
            task["last_progress"] = now
            task["last_pct"] = pct
            await self.event("file.transfer.progress", {
                "transferId": tid, "direction": "upload", "path": task["path"],
                "transferred": task["expected"], "total": task["size"], "percent": round(pct, 2),
            })

    async def fail_upload(self, tid, message):
        task = self.uploads.pop(tid, None)
        if not task:
            return
        await self.event("file.transfer.failed", {
            "transferId": tid, "direction": "upload", "path": task["path"], "code": "E_IO", "message": message,
        })

    async def h_file_upload_complete(self, env, p):
        tid = int(p.get("transferId") or 0)
        task = self.uploads.get(tid)
        if not task:
            raise ProtoError("E_TRANSFER_NOT_FOUND", "transferId 不存在")
        path = task["path"]
        buf = self.partials.get(path, bytearray())
        if len(buf) != task["size"]:
            raise ProtoError("E_IO", "上传不完整（已收到 %d / 共 %d 字节），临时文件已保留可续传" % (len(buf), task["size"]))
        sha_expected = (p.get("sha256") or "").lower() or task["sha256"]
        sha_actual = hashlib.sha256(bytes(buf)).hexdigest() if task["offset"] == 0 else ""
        if task["offset"] == 0 and sha_expected and sha_actual != sha_expected:
            self.uploads.pop(tid, None)
            self.partials.pop(path, None)
            raise ProtoError("E_CHECKSUM_MISMATCH", "SHA-256 校验失败")
        if path in self.fs and self.fs[path]["type"] == "dir":
            raise ProtoError("E_IS_DIRECTORY", "目标是一个目录")
        if path in self.fs and not task["overwrite"]:
            raise ProtoError("E_ALREADY_EXISTS", "目标已存在")
        self.fs[path] = {"type": "file", "data": bytes(buf), "mtime": now_ms(), "mode": "660"}
        self.uploads.pop(tid, None)
        self.partials.pop(path, None)
        payload = {"path": path, "size": task["size"]}
        if task["offset"] == 0:
            payload["sha256"] = sha_actual
        await self.reply(env, payload)

    async def h_file_upload_cancel(self, env, p):
        tid = int(p.get("transferId") or 0)
        task = self.uploads.pop(tid, None)
        if not task:
            raise ProtoError("E_TRANSFER_NOT_FOUND", "transferId 不存在")
        if p.get("deleteTemp", True):
            self.partials.pop(task["path"], None)
        await self.reply(env, None)

    # ------------------------------------------------------------------
    # 应用管理
    # ------------------------------------------------------------------
    async def h_app_list(self, env, p):
        include_system = p.get("includeSystem", True)
        apps = [dict(a) for a in self.apps if include_system or not a["isSystem"]]
        apps.sort(key=lambda a: (1 if a["isSystem"] else 0, str(a.get("label") or "").lower()))
        await self.reply(env, {"apps": apps})

    async def h_app_install_start(self, env, p):
        if self.install is not None:
            raise ProtoError("E_BUSY", "已有 APK 安装任务进行中")
        try:
            size = int(p.get("size"))
        except Exception:
            raise ProtoError("E_BAD_REQUEST", "size 非法")
        if size <= 0:
            raise ProtoError("E_BAD_REQUEST", "size 必须大于 0")
        iid = self.transfer_seq
        self.transfer_seq += 1
        self.install = {
            "id": iid, "size": size, "fileName": p.get("fileName") or "app.apk",
            "sha256": (p.get("sha256") or "").lower() or None, "data": bytearray(), "expected": 0,
        }
        await self.reply(env, {"installId": iid, "chunkSize": 262144})
        self.log("app.install.start id=%d file=%s size=%d" % (iid, self.install["fileName"], size))

    async def on_install_frame(self, iid, payload: bytes):
        inst = self.install
        if not inst or inst["id"] != iid or len(payload) < 8:
            return
        (offset,) = struct.unpack(">q", payload[:8])
        data = payload[8:]
        if offset != inst["expected"] or offset + len(data) > inst["size"]:
            self.log("app.install 数据块非法，中止安装 id=%d" % iid)
            self.install = None
            return
        inst["data"].extend(data)
        inst["expected"] = offset + len(data)

    async def h_app_install_complete(self, env, p):
        iid = int(p.get("installId") or 0)
        inst = self.install
        if not inst or inst["id"] != iid:
            raise ProtoError("E_INSTALL_NOT_FOUND", "installId 不存在")
        if len(inst["data"]) != inst["size"]:
            self.install = None
            raise ProtoError("E_IO", "APK 接收不完整")
        if inst["sha256"] and hashlib.sha256(bytes(inst["data"])).hexdigest() != inst["sha256"]:
            self.install = None
            raise ProtoError("E_CHECKSUM_MISMATCH", "APK SHA-256 校验失败")
        fname = inst["fileName"]
        self.install = None
        self.apps.append({
            "packageName": "com.example.installed" + str(self.transfer_seq), "label": "已安装：" + fname,
            "versionName": "1.0", "versionCode": 1, "isSystem": False, "enabled": True,
        })
        await self.reply(env, {"installId": iid, "success": True, "packageName": None, "message": "Success"})
        self.log("app.install.complete id=%d 成功" % iid)

    async def h_app_install_cancel(self, env, p):
        iid = int(p.get("installId") or 0)
        if not self.install or self.install["id"] != iid:
            raise ProtoError("E_INSTALL_NOT_FOUND", "installId 不存在")
        self.install = None
        await self.reply(env, None)

    def _find_app(self, pkg):
        for a in self.apps:
            if a["packageName"] == pkg:
                return a
        return None

    @staticmethod
    def _check_pkg(p):
        pkg = p.get("packageName")
        if not isinstance(pkg, str) or not PKG_RE.match(pkg):
            raise ProtoError("E_BAD_REQUEST", "packageName 非法")
        return pkg

    async def h_app_uninstall(self, env, p):
        pkg = self._check_pkg(p)
        if self.args.privilege == "none":
            raise ProtoError("E_NO_PRIVILEGE", "未获得 Root 或 Shizuku 授权")
        self.apps = [a for a in self.apps if a["packageName"] != pkg]
        await self.reply(env, {"success": True, "output": "Success", "message": None})

    async def h_app_force_stop(self, env, p):
        pkg = self._check_pkg(p)
        if self.args.privilege == "none":
            raise ProtoError("E_NO_PRIVILEGE", "未获得 Root 或 Shizuku 授权")
        await self.reply(env, {"success": True, "output": "Success", "message": None})

    async def h_app_launch(self, env, p):
        pkg = self._check_pkg(p)
        if self.args.privilege == "none":
            raise ProtoError("E_NO_PRIVILEGE", "未获得 Root 或 Shizuku 授权")
        await self.reply(env, {"success": True, "output": "Events injected: 1", "message": None})

    async def h_app_set_enabled(self, env, p):
        pkg = self._check_pkg(p)
        if self.args.privilege == "none":
            raise ProtoError("E_NO_PRIVILEGE", "未获得 Root 或 Shizuku 授权")
        app = self._find_app(pkg)
        enabled = bool(p.get("enabled", True))
        if app:
            app["enabled"] = enabled
        await self.reply(env, {"success": True, "output": "Success", "message": None})

    # ------------------------------------------------------------------
    # 消息分发
    # ------------------------------------------------------------------
    def build_dispatch(self):
        return {
            "terminal.open": self.h_terminal_open,
            "terminal.resize": self.h_terminal_resize,
            "terminal.close": self.h_terminal_close,
            "screen.start": self.h_screen_start,
            "screen.stop": self.h_screen_stop,
            "screen.keyframe": self.h_screen_keyframe,
            "input.touch": self.h_input_touch,
            "input.tap": self.h_input_tap,
            "input.swipe": self.h_input_swipe,
            "input.text": self.h_input_text,
            "input.key": self.h_input_key,
            "file.list": self.h_file_list,
            "file.stat": self.h_file_stat,
            "file.mkdir": self.h_file_mkdir,
            "file.rename": self.h_file_rename,
            "file.delete": self.h_file_delete,
            "file.download.start": self.h_file_download_start,
            "file.download.cancel": self.h_file_download_cancel,
            "file.upload.start": self.h_file_upload_start,
            "file.upload.complete": self.h_file_upload_complete,
            "file.upload.cancel": self.h_file_upload_cancel,
            "app.list": self.h_app_list,
            "app.install.start": self.h_app_install_start,
            "app.install.complete": self.h_app_install_complete,
            "app.install.cancel": self.h_app_install_cancel,
            "app.uninstall": self.h_app_uninstall,
            "app.forceStop": self.h_app_force_stop,
            "app.launch": self.h_app_launch,
            "app.setEnabled": self.h_app_set_enabled,
            "device.info.get": self.h_device_info_get,
            "device.status.get": self.h_device_status_get,
        }

    async def handle_text(self, ws, raw: str):
        try:
            env = json.loads(raw)
        except Exception:
            self.log("收到非 JSON 文本帧，已忽略")
            return
        if not isinstance(env, dict):
            return
        typ = env.get("type")
        req_id = env.get("reqId")
        # 1) 响应
        if req_id and "ok" in env:
            if typ == "hello.ack":
                if env.get("ok"):
                    self.log("握手成功：", json.dumps(env.get("payload") or {}, ensure_ascii=False))
                    self.after_ready()
                else:
                    err = env.get("error") or {}
                    self.log("握手被拒绝：%s %s" % (err.get("code"), err.get("message")))
                    await ws.close()
                return
            if typ == "pong":
                fut = self.ping_waiters.pop(req_id, None)
                if fut and not fut.done():
                    fut.set_result(env)
            else:
                fut = self.ping_waiters.pop(req_id, None)
                if fut and not fut.done():
                    fut.set_result(env)
            return
        # 2) 设备发出的请求（服务端对我们 ping 的响应会带 reqId，已在上面处理）
        if typ == "ping" and env.get("id"):
            payload = env.get("payload") or {}
            ts = payload.get("ts", env.get("ts", now_ms()))
            await self.send_json({
                "version": 1, "id": new_id(), "type": "pong", "reqId": env.get("id"), "ts": now_ms(), "ok": True,
                "payload": {"ts": ts, "serverTs": now_ms()},
            })
            return
        # 3) 服务端发来的请求
        handler = self.dispatch.get(typ)
        if handler is None:
            await self.reply_error(env, "E_UNKNOWN_TYPE", "mock 设备未实现消息类型：%s" % typ)
            return
        try:
            await handler(env, env.get("payload") or {})
        except ProtoError as pe:
            await self.reply_error(env, pe.code, pe.message)
        except ConnectionClosed:
            raise
        except Exception as exc:  # pragma: no cover
            self.log("处理 %s 异常：%r" % (typ, exc))
            try:
                await self.reply_error(env, "E_INTERNAL", "mock 内部异常：%s" % exc)
            except Exception:
                pass

    async def handle_binary(self, data: bytes):
        if len(data) < 12:
            return
        ftype, flags, _reserved, channel, plen = HEADER.unpack_from(data, 0)
        payload = data[12:12 + plen]
        if ftype == FRAME_TERM_IN:
            await self.on_term_input(channel, payload)
        elif ftype == FRAME_UL:
            await self.on_upload_frame(channel, payload)
        elif ftype == FRAME_INSTALL:
            await self.on_install_frame(channel, payload)

    def after_ready(self):
        if self.status_timer is None:
            self.status_timer = asyncio.create_task(self.status_loop())
        if self.args.send_ping and self.ping_timer is None:
            self.ping_timer = asyncio.create_task(self.ping_loop())

    async def run_once(self, url, token):
        headers = {"Authorization": "Bearer " + token, "User-Agent": "AndroidHelp/mock-device"}
        async with connect(url, additional_headers=headers, max_size=2 * 1024 * 1024, open_timeout=10) as ws:
            self.ws = ws
            self.hello_id = "hello-" + uuid.uuid4().hex[:8]
            hello = {"version": 1, "id": self.hello_id, "type": "hello", "ts": now_ms(), "payload": self.device_info()}
            await self.send_json(hello)
            self.log("已连接 %s（设备名：%s，权限：%s），等待 hello.ack…" % (url, self.args.name, self.args.privilege))
            async for message in ws:
                if isinstance(message, (bytes, bytearray)):
                    await self.handle_binary(bytes(message))
                else:
                    await self.handle_text(ws, message)

    async def run(self):
        self.dispatch = self.build_dispatch()
        url = self.args.url
        token = self.args.token
        if not token:
            print("错误：必须通过 --token 提供服务端控制台「设置」页里的设备接入 Token", file=sys.stderr)
            sys.exit(2)
        first = True
        while not self.closed_by_signal:
            try:
                await self.run_once(url, token)
                self.log("连接已关闭，2 秒后重连…")
            except InvalidStatus as exc:
                status = getattr(getattr(exc, "response", None), "status_code", None)
                if status in (401, 403):
                    self.log("鉴权失败（HTTP %s）：请确认 --token 与控制台「设置」页的设备接入 Token 一致" % status)
                    sys.exit(3)
                self.log("连接失败：%s，2 秒后重试…" % exc)
            except (OSError, ConnectionClosed, asyncio.TimeoutError) as exc:
                if self.closed_by_signal:
                    break
                self.log("连接断开/失败：%r，2 秒后重试…" % (exc,))
            except Exception as exc:  # pragma: no cover
                if self.closed_by_signal:
                    break
                self.log("运行异常：%r，2 秒后重试…" % (exc,))
            self.reset_runtime()
            try:
                await asyncio.sleep(2)
            except asyncio.CancelledError:
                break

    def reset_runtime(self):
        for t in self.tasks:
            t.cancel()
        self.tasks = []
        if self.status_timer:
            self.status_timer.cancel()
            self.status_timer = None
        if self.ping_timer:
            self.ping_timer.cancel()
            self.ping_timer = None
        self.terminals.clear()
        self.downloads.clear()
        self.uploads.clear()
        self.screen = None
        self.install = None
        self.ping_waiters.clear()


def os_urandom_bytes(n: int) -> bytes:
    return random.randbytes(n)


def main():
    ap = argparse.ArgumentParser(description="AndroidHelp 最小模拟设备（联调用）")
    ap.add_argument("--url", default="ws://127.0.0.1:8080/ws", help="服务端设备接入地址（默认 ws://127.0.0.1:8080/ws）")
    ap.add_argument("--token", default="", help="设备接入 Token（控制台「设置」页查看/复制）")
    ap.add_argument("--name", default="Mock Pixel 8", help="设备名（deviceName）")
    ap.add_argument("--model", default="Pixel 8", help="型号")
    ap.add_argument("--manufacturer", default="Google", help="厂商")
    ap.add_argument("--brand", default="google", help="品牌")
    ap.add_argument("--android", default="16", help="Android 版本字符串")
    ap.add_argument("--sdk", type=int, default=36, help="API 级别")
    ap.add_argument("--privilege", default="root", choices=["root", "shizuku", "none"], help="模拟的权限模式")
    ap.add_argument("--screen-fps", type=int, default=10, help="模拟投屏帧率（伪造帧，默认 10）")
    ap.add_argument("--status-interval", type=float, default=5.0, help="device.status 上报间隔秒（默认 5）")
    ap.add_argument("--chunk-delay", type=float, default=0.02, help="下载每块之后的延迟秒（默认 0.02）")
    ap.add_argument("--no-screen", action="store_true", help="模拟未授权投屏（screen.start 返回 E_SCREEN_PERMISSION_REQUIRED）")
    ap.add_argument("--send-ping", action="store_true", help="模拟设备侧每 15 秒发一次 ping 请求（测试服务端 pong）")
    args = ap.parse_args()

    dev = MockDevice(args)

    async def _main():
        try:
            loop = asyncio.get_running_loop()
            for sig in (signal.SIGINT, signal.SIGTERM):
                try:
                    loop.add_signal_handler(sig, lambda: (setattr(dev, "closed_by_signal", True), asyncio.ensure_future(_cancel_all(dev))))
                except (NotImplementedError, RuntimeError):
                    pass
        except Exception:
            pass
        await dev.run()

    try:
        asyncio.run(_main())
    except KeyboardInterrupt:
        pass


async def _cancel_all(dev):
    for t in dev.tasks:
        t.cancel()
    if dev.status_timer:
        dev.status_timer.cancel()
    if dev.ping_timer:
        dev.ping_timer.cancel()


if __name__ == "__main__":
    main()