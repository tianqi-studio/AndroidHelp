#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
AndroidHelp 最小模拟服务端（仅用于本地联调验证 Android 客户端，不实现完整服务端）

依赖：
    Python 3.9+，websockets >= 13（pip install "websockets>=13"）

用法：
    python3 tools/mock_server.py --host 0.0.0.0 --port 8765 --path /ws --token 123456
    （不传 --token 则不校验鉴权；客户端设置里填 ws://<电脑IP>:8765/ws 并打开「允许明文 ws」，
      或经 TLS 反向代理后填 wss://...）

已实现（足够验证客户端主链路）：
    - HTTP 升级阶段的路径校验与 Token 鉴权（Authorization: Bearer <token>，失败返回 401）
    - hello / hello.ack 握手（打印设备信息），device.info / device.status 事件展示
    - 心跳：收到 ping 回 pong；可选主动 ping 客户端
    - 终端：terminal.open / resize / close，二进制帧 0x10 输入 / 0x11 输出（控制台实时显示手机 PTY 输出）
    - 投屏：screen.start / stop / keyframe，统计 0x02 配置帧与 0x01 视频帧；screen.config / screen.stopped 事件
    - 输入：input.touch / tap / swipe / text / key / input.error 事件
    - 文件：file.list / stat / mkdir / rename / delete；download（0x20 数据块落盘）；upload（0x21 分块发送）
    - 应用：app.list / uninstall / forceStop / launch / setEnabled；app.install.start/complete/cancel（0x22 数据块）
    - 设备信息/状态：device.info.get / device.status.get
    - 交互式控制台：启动后在终端里输入 help 查看命令

说明：
    mock 不执行任何 shell 命令。终端的真实 PTY 在手机上，mock 只是把控制台输入发过去、
    把手机 PTY 的输出打印出来（即“终端回显”）。
"""

import argparse
import asyncio
import hashlib
import json
import os
import shlex
import struct
import sys
import time
import uuid
from http import HTTPStatus

try:
    from websockets.asyncio.server import serve
except ImportError:  # pragma: no cover
    print("需要 websockets >= 13，请先执行: pip install 'websockets>=13'", file=sys.stderr)
    raise SystemExit(1)

PROTOCOL_VERSION = 1

# ---- 二进制帧类型（与 app/src/main/java/com/androidhelp/protocol/ProtocolConstants.kt 对应） ----
BIN_SCREEN_FRAME = 0x01
BIN_SCREEN_CONFIG = 0x02
BIN_TERMINAL_INPUT = 0x10
BIN_TERMINAL_OUTPUT = 0x11
BIN_FILE_DOWNLOAD = 0x20
BIN_FILE_UPLOAD = 0x21
BIN_APP_INSTALL = 0x22

HEADER = struct.Struct(">BBHII")  # type(1) flags(1) reserved(2) channelId(4) payloadLen(4)


def encode_frame(ftype: int, channel_id: int, payload: bytes, flags: int = 0) -> bytes:
    return HEADER.pack(ftype, flags, 0, channel_id, len(payload)) + payload


def decode_frame(data: bytes):
    if len(data) < HEADER.size:
        return None
    ftype, flags, _reserved, channel_id, length = HEADER.unpack_from(data, 0)
    payload = data[HEADER.size:HEADER.size + length]
    if len(payload) != length:
        return None
    return ftype, flags, channel_id, payload


def now_ms() -> int:
    return int(time.time() * 1000)


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


HELP_TEXT = """
可用命令（控制台即“控制端”）：
  help                              显示本帮助
  info                              发送 device.info.get，打印设备信息
  status                            发送 device.status.get，打印设备状态摘要
  ping                              主动向客户端发 ping（客户端会回 pong）
  apps [no-system]                  发送 app.list
  ls <path>                         发送 file.list
  stat <path>                       发送 file.stat
  mkdir <path>                      发送 file.mkdir
  rm <path> [recursive]             发送 file.delete
  mv <src> <dst>                    发送 file.rename
  download <remotePath> [localPath] 从手机下载文件（0x20 数据块）到本机
  upload <localPath> <remotePath>   上传本机文件到手机（0x21 数据块，自动算 sha256）
  term-open [cols rows]             发送 terminal.open（默认 80x24）
  term-input <text...>              向当前终端会话发送一行文本（自动追加回车）
  term-raw <text...>                向当前终端发送原始文本（支持 \\n \\r \\t \\xHH 转义）
  term-ctrlc                        向当前终端发送 Ctrl+C（字节 0x03）
  term-resize <cols> <rows>         发送 terminal.resize
  term-close                        发送 terminal.close
  screen-start [scale] [bitrate] [fps]  发送 screen.start（scale: original/1080p/720p）
  screen-stop                       发送 screen.stop
  keyframe                          发送 screen.keyframe
  tap <x> <y> [durationMs]          发送 input.tap（x/y 为 0~1 归一化坐标）
  swipe <x1> <y1> <x2> <y2> [ms]    发送 input.swipe
  touch <down|move|up> <x> <y>      发送 input.touch
  text <ascii text...>              发送 input.text（仅 ASCII）
  key <name>                        发送 input.key（如 back/home/wakeup/sleep/volume_up）
  quit                              退出 mock 服务端
""".strip()


class MockServer:
    def __init__(self, path: str = "/ws", token: str = ""):
        self.path = path
        self.token = token
        self.conn = None
        self.connected = asyncio.Event()
        self.stop_event = asyncio.Event()
        self.pending: dict[str, asyncio.Future] = {}
        self._seq = 0
        self._session = ""

        # 会话状态
        self.term_session_id = None
        self.term_window = (80, 24)
        self.term_output_bytes = 0
        self.screen_stream_id = None
        self.screen_frames = 0
        self.screen_keyframes = 0
        self.screen_last_config = None
        self.downloads: dict[int, dict] = {}
        self.uploads: dict[int, dict] = {}
        self.installs: dict[int, dict] = {}
        self._status_count = 0
        self._last_progress_print: dict[int, float] = {}

    # ------------------------------------------------------------------
    # 底层发送
    # ------------------------------------------------------------------
    def next_id(self, prefix: str = "srv") -> str:
        self._seq += 1
        return f"{prefix}-{self._seq}"

    async def send_json(self, obj: dict):
        if self.conn is None:
            raise ConnectionError("客户端未连接")
        await self.conn.send(json.dumps(obj, ensure_ascii=False, separators=(",", ":")))

    async def send_request(self, mtype: str, payload=None, timeout: float = 20.0):
        req_id = self.next_id()
        env = {"version": PROTOCOL_VERSION, "id": req_id, "type": mtype}
        if payload is not None:
            env["payload"] = payload
        fut = asyncio.get_running_loop().create_future()
        self.pending[req_id] = fut
        await self.send_json(env)
        try:
            return await asyncio.wait_for(fut, timeout=timeout)
        finally:
            self.pending.pop(req_id, None)

    async def send_binary(self, ftype: int, channel_id: int, payload: bytes, flags: int = 0):
        if self.conn is None:
            raise ConnectionError("客户端未连接")
        await self.conn.send(encode_frame(ftype, channel_id, payload, flags))

    # ------------------------------------------------------------------
    # 接收循环
    # ------------------------------------------------------------------
    async def handle_connection(self, connection):
        self.conn = connection
        self.connected.set()
        peer = connection.remote_address
        print(f"\n[+] 客户端已连接：{peer[0]}:{peer[1]}")
        try:
            async for message in connection:
                if isinstance(message, (bytes, bytearray)):
                    await self.handle_binary(bytes(message))
                else:
                    await self.handle_text(message)
        except Exception as e:  # 连接异常断开
            print(f"\n[!] 连接中断：{type(e).__name__}: {e}")
        finally:
            self.conn = None
            self.connected.clear()
            self.term_session_id = None
            for fut in list(self.pending.values()):
                if not fut.done():
                    fut.set_exception(ConnectionError("连接已关闭"))
            self.pending.clear()
            self.downloads.clear()
            self.uploads.clear()
            self.installs.clear()
            print("\n[-] 客户端连接已断开，等待重新连接…")

    async def handle_text(self, text: str):
        try:
            env = json.loads(text)
        except Exception:
            print(f"[!] 收到无法解析的文本帧：{text[:200]}")
            return
        mtype = env.get("type", "")
        req_id = env.get("reqId")
        if req_id and req_id in self.pending and not self.pending[req_id].done():
            self.pending[req_id].set_result(env)
            return

        ok = env.get("ok")
        if ok is False:
            err = env.get("error") or {}
            print(f"[!] 客户端返回错误 {mtype}：{err.get('code')} {err.get('message')}")
            return

        payload = env.get("payload") or {}
        if mtype == "hello":
            self._session = uuid.uuid4().hex[:8]
            print("=" * 72)
            print(f"[hello] 设备：{payload.get('deviceName')} / {payload.get('manufacturer')} {payload.get('model')}")
            print(f"        Android {payload.get('androidVersion')} (API {payload.get('sdkInt')})，"
                  f"App {payload.get('appVersion')}，提权={payload.get('privilegeMode')}（{payload.get('privilegeSummary')}）")
            scr = payload.get("screen") or {}
            print(f"        屏幕：{scr.get('width')}x{scr.get('height')} dpi={scr.get('densityDpi')} rotation={scr.get('rotation')}")
            print(f"        内核：{payload.get('kernelVersion')}，协议版本={payload.get('protocolVersion')}，能力={payload.get('capabilities')}")
            print("=" * 72)
            await self.send_json({
                "version": PROTOCOL_VERSION,
                "id": self.next_id(),
                "type": "hello.ack",
                "reqId": env.get("id"),
                "ok": True,
                "payload": {
                    "serverVersion": "AndroidHelp mock 1.0",
                    "sessionId": self._session,
                    "heartbeatIntervalMs": 20000,
                },
            })
        elif mtype == "ping":
            await self.send_json({
                "version": PROTOCOL_VERSION,
                "id": self.next_id(),
                "type": "pong",
                "reqId": env.get("id"),
                "ok": True,
                "payload": {"ts": payload.get("ts"), "serverTs": now_ms()},
            })
        elif mtype == "pong":
            print("[pong] 收到客户端 pong")
        elif mtype == "device.info":
            print(f"[device.info] {payload.get('deviceName')}，提权={payload.get('privilegeMode')}（{payload.get('privilegeSummary')}）")
        elif mtype == "device.status":
            self._status_count += 1
            if self._status_count <= 2 or self._status_count % 10 == 0:
                bat = payload.get("battery") or {}
                cpu = payload.get("cpu") or {}
                mem = payload.get("memory") or {}
                net = payload.get("network") or {}
                print(f"[device.status #{self._status_count}] 电量 {bat.get('percent')}%（充电={bat.get('charging')}） "
                      f"CPU {cpu.get('usagePercent')}% 内存 {mem.get('usagePercent')}% "
                      f"网络 {net.get('type')} {net.get('ipv4')}")
        elif mtype == "terminal.exit":
            print(f"\n[terminal.exit] session={payload.get('sessionId')} exitCode={payload.get('exitCode')} signal={payload.get('signal')}")
            if payload.get("sessionId") == self.term_session_id:
                self.term_session_id = None
        elif mtype == "screen.stopped":
            print(f"\n[screen.stopped] stream={payload.get('streamId')} reason={payload.get('reason')} message={payload.get('message')}")
            self.screen_stream_id = None
        elif mtype == "screen.config":
            self.screen_last_config = payload
            print(f"\n[screen.config] {payload.get('width')}x{payload.get('height')} rotation={payload.get('rotation')} "
                  f"bitRate={payload.get('bitRate')} fps={payload.get('frameRate')}")
        elif mtype == "file.transfer.progress":
            tid = payload.get("transferId")
            now = time.monotonic()
            if now - self._last_progress_print.get(tid, 0) >= 1.0 or payload.get("percent") in (100.0, 100):
                self._last_progress_print[tid] = now
                print(f"[{payload.get('direction')} #{tid}] {payload.get('percent')}% "
                      f"({payload.get('transferred')}/{payload.get('total')}) {payload.get('path')}")
        elif mtype == "file.transfer.complete":
            print(f"[file.transfer.complete] #{payload.get('transferId')} {payload.get('direction')} {payload.get('path')} "
                  f"size={payload.get('size')} sha256={payload.get('sha256')}")
            st = self.downloads.pop(payload.get("transferId"), None)
            if st is not None:
                st["file"].close()
                print(f"    → 已保存到 {st['local_path']}（写入 {st['written']} 字节）")
        elif mtype == "file.transfer.failed":
            print(f"[file.transfer.failed] #{payload.get('transferId')} {payload.get('direction')} "
                  f"{payload.get('code')} {payload.get('message')}")
            st = self.downloads.pop(payload.get("transferId"), None)
            if st is not None:
                st["file"].close()
            self.uploads.pop(payload.get("transferId"), None)
        elif mtype == "app.install.progress":
            print(f"[app.install.progress] #{payload.get('installId')} {payload.get('received')}/{payload.get('total')}")
        elif mtype == "input.error":
            print(f"[input.error] action={payload.get('action')} {payload.get('code')} {payload.get('message')}")
        else:
            print(f"[事件] {mtype} {json.dumps(payload, ensure_ascii=False)[:300]}")

    async def handle_binary(self, data: bytes):
        frame = decode_frame(data)
        if frame is None:
            print(f"[!] 收到畸形二进制帧（{len(data)} 字节）")
            return
        ftype, flags, channel_id, payload = frame
        if ftype == BIN_TERMINAL_OUTPUT:
            self.term_output_bytes += len(payload)
            # 直接把手机 PTY 的输出原样写到控制台（终端回显）
            sys.stdout.write(payload.decode("utf-8", errors="replace"))
            if not payload.endswith(b"\n"):
                sys.stdout.flush()
        elif ftype == BIN_SCREEN_CONFIG:
            print(f"\n[screen] 收到 CODEC_CONFIG（SPS/PPS）stream={channel_id} {len(payload)} 字节：{payload[:16].hex()}…")
        elif ftype == BIN_SCREEN_FRAME:
            self.screen_frames += 1
            keyframe = bool(flags & 0x01)
            if keyframe:
                self.screen_keyframes += 1
            if self.screen_frames <= 3 or self.screen_frames % 30 == 0 or keyframe:
                pts_us = struct.unpack_from(">q", payload, 0)[0] if len(payload) >= 8 else 0
                print(f"[screen] 帧 #{self.screen_frames} stream={channel_id} {'KEYFRAME' if keyframe else 'P-frame'} "
                      f"pts={pts_us}us size={len(payload) - 8}B  (关键帧累计 {self.screen_keyframes})")
        elif ftype == BIN_FILE_DOWNLOAD:
            st = self.downloads.get(channel_id)
            if st is None or len(payload) < 8:
                return
            offset = struct.unpack_from(">q", payload, 0)[0]
            chunk = payload[8:]
            f = st["file"]
            f.seek(offset)
            f.write(chunk)
            st["written"] += len(chunk)
            st["end"] = max(st["end"], offset + len(chunk))
        else:
            print(f"[!] 未处理的二进制帧 type=0x{ftype:02x} channel={channel_id} len={len(payload)}")

    # ------------------------------------------------------------------
    # 控制台命令
    # ------------------------------------------------------------------
    def _require_conn(self) -> bool:
        if self.conn is None:
            print("（客户端尚未连接，命令已忽略）")
            return False
        return True

    def _print_result(self, resp: dict):
        ok = resp.get("ok")
        if ok:
            payload = resp.get("payload")
            print("  ← ok " + (json.dumps(payload, ensure_ascii=False)[:1200] if payload is not None else ""))
        else:
            err = resp.get("error") or {}
            print(f"  ← 失败 {err.get('code')}: {err.get('message')}")

    async def console_loop(self):
        while not self.stop_event.is_set():
            try:
                line = await asyncio.to_thread(input, "mock> ")
            except (EOFError, KeyboardInterrupt):
                self.stop_event.set()
                return
            line = line.strip()
            if not line:
                continue
            try:
                await self.handle_command(line)
            except Exception as e:
                print(f"[!] 命令执行异常：{type(e).__name__}: {e}")

    async def handle_command(self, line: str):
        try:
            args = shlex.split(line)
        except ValueError as e:
            print(f"命令解析失败：{e}")
            return
        cmd, rest = args[0].lower(), args[1:]

        if cmd in ("quit", "exit"):
            self.stop_event.set()
            return
        if cmd == "help":
            print(HELP_TEXT)
            return
        if not self._require_conn():
            return

        if cmd == "ping":
            t0 = time.monotonic()
            resp = await self.send_request("ping", {"ts": now_ms()})
            print(f"  ← pong（{int((time.monotonic() - t0) * 1000)}ms）：{resp.get('payload')}")
            return
        if cmd == "info":
            self._print_result(await self.send_request("device.info.get"))
            return
        if cmd == "status":
            resp = await self.send_request("device.status.get")
            if resp.get("ok"):
                p = resp.get("payload") or {}
                print(f"  设备状态 @ {p.get('timestamp')}")
                print(f"    电量: {p.get('battery')}")
                print(f"    CPU: {p.get('cpu')}")
                print(f"    内存: {p.get('memory')}")
                print(f"    存储: {p.get('storage')}")
                print(f"    网络: {p.get('network')}")
                print(f"    屏幕: {p.get('screen')}")
                print(f"    运行时长: {p.get('uptimeSeconds')}s  提权: {p.get('privilegeMode')}")
            else:
                self._print_result(resp)
            return
        if cmd == "apps":
            resp = await self.send_request("app.list", {"includeSystem": "no-system" not in rest})
            if resp.get("ok"):
                apps = (resp.get("payload") or {}).get("apps") or []
                print(f"  共 {len(apps)} 个应用：")
                for a in apps[:30]:
                    print(f"    {a.get('packageName')}  {a.get('label')}  v{a.get('versionName')}({a.get('versionCode')}) "
                          f"{'系统' if a.get('isSystem') else '第三方'} {'启用' if a.get('enabled') else '停用'}")
                if len(apps) > 30:
                    print(f"    … 其余 {len(apps) - 30} 个省略")
            else:
                self._print_result(resp)
            return
        if cmd == "ls":
            if not rest:
                print("用法: ls <path>")
                return
            self._print_result(await self.send_request("file.list", {"path": rest[0]}))
            return
        if cmd == "stat":
            if not rest:
                print("用法: stat <path>")
                return
            self._print_result(await self.send_request("file.stat", {"path": rest[0]}))
            return
        if cmd == "mkdir":
            if not rest:
                print("用法: mkdir <path>")
                return
            self._print_result(await self.send_request("file.mkdir", {"path": rest[0], "parents": True}))
            return
        if cmd == "rm":
            if not rest:
                print("用法: rm <path> [recursive]")
                return
            self._print_result(await self.send_request("file.delete", {"path": rest[0], "recursive": "recursive" in rest[1:]}))
            return
        if cmd == "mv":
            if len(rest) < 2:
                print("用法: mv <src> <dst>")
                return
            self._print_result(await self.send_request("file.rename", {"src": rest[0], "dst": rest[1]}))
            return
        if cmd == "download":
            await self.cmd_download(rest)
            return
        if cmd == "upload":
            await self.cmd_upload(rest)
            return
        if cmd == "term-open":
            cols = int(rest[0]) if len(rest) > 0 else 80
            rows = int(rest[1]) if len(rest) > 1 else 24
            resp = await self.send_request("terminal.open", {"cols": cols, "rows": rows, "shell": "sh"})
            if resp.get("ok"):
                p = resp.get("payload") or {}
                self.term_session_id = p.get("sessionId")
                self.term_window = (p.get("cols", cols), p.get("rows", rows))
                self.term_output_bytes = 0
                print(f"  已打开终端会话 #{self.term_session_id}（{p.get('cols')}x{p.get('rows')}，{p.get('shell')}，{p.get('privilegeMode')}）")
                print("  现在输入 term-input id 或 term-input top 查看手机 PTY 的实时输出（term-ctrlc 发送 Ctrl+C）")
            else:
                self._print_result(resp)
            return
        if cmd in ("term-input", "term-raw"):
            if self.term_session_id is None:
                print("当前没有终端会话，请先 term-open")
                return
            text = line.split(None, 1)[1] if len(line.split(None, 1)) > 1 else ""
            if cmd == "term-input":
                data = (text + "\n").encode("utf-8")
            else:
                data = text.encode("utf-8").decode("unicode_escape").encode("latin1", errors="ignore") if "\\x" in text or "\\n" in text or "\\r" in text or "\\t" in text else text.encode("utf-8")
                if not data:
                    data = text.encode("utf-8")
            await self.send_binary(BIN_TERMINAL_INPUT, self.term_session_id, data)
            print(f"  → 0x10 TERMINAL_INPUT #{self.term_session_id}：{data!r}")
            return
        if cmd == "term-ctrlc":
            if self.term_session_id is None:
                print("当前没有终端会话")
                return
            await self.send_binary(BIN_TERMINAL_INPUT, self.term_session_id, b"\x03")
            print("  → 0x10 TERMINAL_INPUT：Ctrl+C (0x03)")
            return
        if cmd == "term-resize":
            if self.term_session_id is None or len(rest) < 2:
                print("用法: term-resize <cols> <rows>（需先 term-open）")
                return
            cols, rows = int(rest[0]), int(rest[1])
            self._print_result(await self.send_request("terminal.resize", {"sessionId": self.term_session_id, "cols": cols, "rows": rows}))
            return
        if cmd == "term-close":
            if self.term_session_id is None:
                print("当前没有终端会话")
                return
            self._print_result(await self.send_request("terminal.close", {"sessionId": self.term_session_id}))
            return
        if cmd == "screen-start":
            payload = {}
            if len(rest) > 0:
                payload["scale"] = rest[0]
            if len(rest) > 1:
                payload["bitRate"] = int(rest[1])
            if len(rest) > 2:
                payload["frameRate"] = int(rest[2])
            resp = await self.send_request("screen.start", payload, timeout=25.0)
            if resp.get("ok"):
                p = resp.get("payload") or {}
                self.screen_stream_id = p.get("streamId")
                self.screen_frames = 0
                self.screen_keyframes = 0
                print(f"  投屏已启动：streamId={self.screen_stream_id} {p.get('width')}x{p.get('height')} "
                      f"{p.get('frameRate')}fps {p.get('bitRate')}bps codec={p.get('codec')} rotation={p.get('rotation')}")
            else:
                self._print_result(resp)
            return
        if cmd == "screen-stop":
            payload = {"streamId": self.screen_stream_id} if self.screen_stream_id is not None else {}
            self._print_result(await self.send_request("screen.stop", payload))
            return
        if cmd == "keyframe":
            payload = {"streamId": self.screen_stream_id} if self.screen_stream_id is not None else {}
            self._print_result(await self.send_request("screen.keyframe", payload))
            return
        if cmd == "tap":
            if len(rest) < 2:
                print("用法: tap <x> <y> [durationMs]")
                return
            payload = {"x": float(rest[0]), "y": float(rest[1])}
            if len(rest) > 2:
                payload["durationMs"] = int(rest[2])
            self._print_result(await self.send_request("input.tap", payload))
            return
        if cmd == "swipe":
            if len(rest) < 4:
                print("用法: swipe <x1> <y1> <x2> <y2> [ms]")
                return
            payload = {"x1": float(rest[0]), "y1": float(rest[1]), "x2": float(rest[2]), "y2": float(rest[3])}
            if len(rest) > 4:
                payload["durationMs"] = int(rest[4])
            self._print_result(await self.send_request("input.swipe", payload, timeout=70.0))
            return
        if cmd == "touch":
            if len(rest) < 3:
                print("用法: touch <down|move|up> <x> <y>")
                return
            self._print_result(await self.send_request("input.touch", {"action": rest[0], "x": float(rest[1]), "y": float(rest[2])}))
            return
        if cmd == "text":
            if not rest:
                print("用法: text <ascii text...>")
                return
            text = line.split(None, 1)[1]
            self._print_result(await self.send_request("input.text", {"text": text}))
            return
        if cmd == "key":
            if not rest:
                print("用法: key <name>（如 back/home/recents/wakeup/sleep/volume_up）")
                return
            self._print_result(await self.send_request("input.key", {"key": rest[0]}))
            return
        print(f"未知命令：{cmd}（输入 help 查看帮助）")

    async def cmd_download(self, rest):
        if not rest:
            print("用法: download <remotePath> [localPath]")
            return
        remote = rest[0]
        local = rest[1] if len(rest) > 1 else f"./downloaded_{os.path.basename(remote) or 'file'}"
        resp = await self.send_request("file.download.start", {"path": remote, "offset": 0, "chunkSize": 262144})
        if not resp.get("ok"):
            self._print_result(resp)
            return
        p = resp.get("payload") or {}
        tid = p.get("transferId")
        f = open(local, "wb")
        self.downloads[tid] = {"file": f, "local_path": local, "expected": p.get("size", 0), "written": 0, "end": p.get("offset", 0)}
        print(f"  下载任务 #{tid} 已创建：{remote}（{p.get('size')} 字节）→ {local}，数据块到达时会自动写入…")

    async def cmd_upload(self, rest):
        if len(rest) < 2:
            print("用法: upload <localPath> <remotePath>")
            return
        local, remote = rest[0], rest[1]
        if not os.path.isfile(local):
            print(f"本地文件不存在：{local}")
            return
        size = os.path.getsize(local)
        digest = await asyncio.to_thread(sha256_file, local)
        resp = await self.send_request("file.upload.start", {
            "path": remote, "size": size, "offset": 0, "overwrite": True, "sha256": digest, "chunkSize": 262144,
        })
        if not resp.get("ok"):
            self._print_result(resp)
            return
        p = resp.get("payload") or {}
        tid = p.get("transferId")
        chunk_size = int(p.get("chunkSize") or 262144)
        print(f"  上传任务 #{tid} 已创建：{local} → {remote}（{size} 字节，chunk={chunk_size}，sha256={digest[:16]}…）")
        sent = 0
        with open(local, "rb") as f:
            while True:
                chunk = f.read(chunk_size)
                if not chunk:
                    break
                payload = struct.pack(">q", sent) + chunk
                await self.send_binary(BIN_FILE_UPLOAD, tid, payload)
                sent += len(chunk)
                await asyncio.sleep(0.005)
        complete = await self.send_request("file.upload.complete", {"transferId": tid, "sha256": digest}, timeout=60.0)
        self._print_result(complete)


async def main_async(args):
    server = MockServer(path=args.path, token=args.token)
    console_task = asyncio.create_task(server.console_loop())

    def process_request(connection, request):
        # 路径校验（忽略查询串）
        req_path = request.path.split("?", 1)[0]
        if req_path != args.path:
            return connection.respond(HTTPStatus.NOT_FOUND, f"Not Found: {args.path}\n")
        if args.token:
            auth = request.headers.get("Authorization", "")
            if auth != f"Bearer {args.token}":
                print("[!] 鉴权失败：缺少或错误的 Authorization: Bearer <token>")
                return connection.respond(HTTPStatus.UNAUTHORIZED, "Unauthorized\n")
        return None

    async with serve(
        server.handle_connection,
        args.host,
        args.port,
        process_request=process_request,
        max_size=2 * 1024 * 1024,   # 允许 1MB 二进制帧
        ping_interval=None,         # 不依赖 WS 协议层 ping，由应用层 ping/pong 验证
    ):
        print(f"AndroidHelp mock 服务端已启动：ws://{args.host}:{args.port}{args.path}")
        print("鉴权：" + (f"需要 Authorization: Bearer {args.token}" if args.token else "未开启（客户端 Token 随便填）"))
        print("在下方控制台输入 help 查看命令\n")
        await server.stop_event.wait()
        console_task.cancel()
        try:
            await console_task
        except (asyncio.CancelledError, Exception):
            pass


def main():
    parser = argparse.ArgumentParser(description="AndroidHelp 最小模拟服务端")
    parser.add_argument("--host", default="0.0.0.0", help="监听地址（默认 0.0.0.0）")
    parser.add_argument("--port", type=int, default=8765, help="监听端口（默认 8765）")
    parser.add_argument("--path", default="/ws", help="WebSocket 路径（默认 /ws）")
    parser.add_argument("--token", default="", help="要求的 Bearer Token（留空不校验鉴权）")
    args = parser.parse_args()
    try:
        asyncio.run(main_async(args))
    except KeyboardInterrupt:
        print("\n已退出")


if __name__ == "__main__":
    main()