# AndroidHelp 客户端 ↔ 服务端通信协议

> 版本：`1`（信封 `version` 字段与 `hello.payload.protocolVersion` 均为 `1`）
> 适用端：AndroidHelp Android 客户端（被控端 Agent）
> 对应代码：`app/src/main/java/com/androidhelp/protocol/`（常量、信封、payload、二进制帧）、`connection/`（连接）、`terminal/`、`screen/`、`input/`、`files/`、`apps/`、`device/`
> 更新日期：2026-12-26

---

## 1. 总览

AndroidHelp 客户端是**被控端**：

- 客户端**只作为 WebSocket 客户端主动出站**连接用户自己的服务器，**不监听任何端口、不接受入站连接**；
- 文本帧（UTF-8 JSON）= 控制/信令；二进制帧 = 终端原始字节、H.264 码流、文件与 APK 数据块；
- 握手鉴权在 WebSocket 升级请求的 HTTP 头中完成（`Authorization: Bearer <token>`），**Token 不进入 URL**；
- 服务端（控制端的后端）向客户端发送「请求」，客户端返回「响应」；客户端也会主动上报「事件」；
- 客户端连接建立后会先发送 `hello`，随后按间隔发送 `ping`；一切业务能力（终端/投屏/输入/文件/应用/设备）都通过消息完成。

### 1.1 连接地址与鉴权

| 项目 | 规则 |
|---|---|
| 服务器地址 | 设置项。支持完整 URL：`wss://host:port/path`（可带查询串）；只填 `host:port` 时自动补全为 `wss://host:port/` |
| 默认路径 | 路径为空或 `/` 时使用根路径 `/`（不再自动补全 `/ws`） |
| 默认协议 | 默认允许 `wss://` 与 `ws://`（设置项「允许明文 ws」默认开启）；用户可在「设置」中关闭该开关以仅允许 `wss://` |
| 鉴权 | 连接时带请求头 `Authorization: Bearer <token>`（设置里的 Token 为空时不带该头）。凭证错误服务端应在 WebSocket 升级阶段返回 HTTP 401/403，客户端会提示「鉴权失败」并停止自动重连 |
| 其它请求头 | `User-Agent: AndroidHelp/<版本名>` |
| 心跳 | 客户端每 20 秒（可被 `hello.ack.heartbeatIntervalMs` 在 5s~120s 间调整）发一条 `ping` 请求；10 秒内未收到对应 `pong` 判定断线 |
| 断线重连 | 指数退避 1s → 2s → 4s → 8s → 16s → 30s（上限，±10% 抖动）；系统网络恢复时立即重连并重置退避；鉴权失败（401/403）或 `hello.ack` 返回 `ok=false` 时**不**自动重连 |
| 重复连接 | 同一时刻只允许一条活跃连接；连接中/已连接时再次请求连接会被忽略并记日志 |

### 1.2 帧与大小限制

| 限制 | 数值 |
|---|---|
| 单条文本帧上限 | 2 MiB（超过丢弃并记日志） |
| 单条二进制帧上限 | 1 MiB（含 12 字节帧头） |
| 文件分块大小 | 16 KiB ~ 512 KiB，默认 256 KiB（由 `start` 请求的 `chunkSize` 或默认值决定） |
| 文件/APK 并发上限 | 文件传输同时最多 4 个（下载 + 上传）；APK 安装同时只能 1 个 |
| 心跳 | `ping` 间隔 20s（或服务端指定值），`pong` 超时 10s |
| `screen.start` 等待就绪超时 | 15s |

---

## 2. 统一消息信封（文本帧）

所有文本帧都是一个 UTF-8 JSON 对象：

```json
{
  "version": 1,
  "id": "ah-m5x1k2-1",
  "type": "terminal.open",
  "reqId": "srv-100",
  "ts": 1766700000000,
  "ok": true,
  "payload": { "sessionId": 1, "cols": 80, "rows": 24, "shell": "/system/bin/sh", "privilegeMode": "root" }
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `version` | int | 是 | 协议版本，当前为 `1`。客户端遇到更大版本会记警告并按兼容方式尽量处理 |
| `id` | string | 是 | 发送方生成的唯一消息 id（客户端形如 `ah-<时间36进制>-<序号>`，服务端自定） |
| `type` | string | 是 | 消息类型，见第 4 节 |
| `reqId` | string | 否 | **响应**中必填：取值为对应请求的 `id`。事件与请求不带此字段 |
| `ts` | int64 | 否 | 发送方时间戳（Unix 毫秒） |
| `ok` | bool | 否 | **响应**中必填：`true` 成功，`false` 失败。请求与事件不带此字段 |
| `payload` | object | 否 | 业务参数/结果；无数据的成功响应省略或为 `null` |
| `error` | object | 否 | `ok=false` 时必填：`{ "code": "E_...", "message": "人类可读说明", "details": "可选补充" }` |

### 2.1 三种消息形态

1. **请求**（服务端 → 客户端，少数由客户端发起如 `hello`/`ping`）：
   `{ "version":1, "id":"<req-id>", "type":"<类型>", "payload":{...} }`
2. **响应**（接收请求的一方返回，**`type` 与对应请求相同**）：
   成功：`{ "version":1, "id":"<new-id>", "type":"<同请求类型>", "reqId":"<req-id>", "ok":true, "payload":{...} }`
   失败：`{ "version":1, "id":"<new-id>", "type":"<同请求类型>", "reqId":"<req-id>", "ok":false, "error":{ "code":"E_...", "message":"..." } }`
3. **事件**（无需响应，不带 `reqId`/`ok`）：
   `{ "version":1, "id":"<new-id>", "type":"<事件类型>", "ts":1766700000000, "payload":{...} }`

> 客户端的 `hello` 是“请求式”的：它带 `id`，服务端用 `type:"hello.ack"`、`reqId:<hello.id>`、`ok` 响应。
> 服务端主动发的 `ping` 也是请求，客户端用 `type:"pong"`、`reqId:<ping.id>`、`ok:true` 响应。

### 2.2 错误码（`error.code` / 事件里的 `code`）

| 错误码 | 含义 |
|---|---|
| `E_BAD_REQUEST` | 参数缺失/格式错误/JSON 非法 |
| `E_UNKNOWN_TYPE` | 未知的消息类型（客户端无对应处理器） |
| `E_UNSUPPORTED_VERSION` | 协议版本不支持（预留） |
| `E_UNSUPPORTED` | 不支持的操作（例如 Shizuku 版本缺少进程接口、不支持下载的路径类型） |
| `E_INTERNAL` | 客户端内部未捕获异常 |
| `E_TIMEOUT` | 操作超时 |
| `E_BUSY` | 资源忙（已有 APK 安装中、上传缓冲已满等） |
| `E_CANCELLED` | 操作被取消 |
| `E_AUTH_FAILED` | 鉴权失败（服务端可在 `hello.ack` 错误中使用） |
| `E_NO_PRIVILEGE` | 未获得 Root 或 Shizuku 授权，远程功能不可用 |
| `E_PERMISSION_DENIED` | 提权身份无权访问该路径/资源 |
| `E_SESSION_NOT_FOUND` | 终端会话不存在 |
| `E_SCREEN_PERMISSION_REQUIRED` | 手机端尚未授权投屏，或授权令牌已失效/已使用（Android 14+ 一次一用） |
| `E_SCREEN_ALREADY_RUNNING` | 已有投屏会话进行中 |
| `E_SCREEN_NOT_RUNNING` | 当前没有投屏会话 |
| `E_SCREEN_UNAVAILABLE` | 投屏管线不可用/启动超时/服务被终止/连接断开 |
| `E_ENCODER_ERROR` | 编码器或投屏管线错误 |
| `E_UNSUPPORTED_TEXT` | `input.text` 收到非 ASCII 可见字符（Android `input text` 限制） |
| `E_INPUT_FAILED` | 输入注入命令执行失败（`input` 命令返回非 0 或超时） |
| `E_NOT_FOUND` | 路径/文件不存在 |
| `E_ALREADY_EXISTS` | 目标已存在 |
| `E_INVALID_PATH` | 路径为空、非绝对路径、含 NUL 等 |
| `E_IS_DIRECTORY` | 目标/源是目录（如对目录下载） |
| `E_NOT_DIRECTORY` | 不是目录（如对文件列目录） |
| `E_NOT_EMPTY` | 目录非空（`file.delete` 且 `recursive=false`） |
| `E_IO` | 读写/传输 IO 错误（含上传不完整、offset 不连续等） |
| `E_TOO_MANY_TRANSFERS` | 并发传输已达上限（4） |
| `E_TRANSFER_NOT_FOUND` | transferId 不存在 |
| `E_RESUME_MISMATCH` | 断点续传失败：临时文件不存在或大小与 `offset` 不一致 |
| `E_CHECKSUM_MISMATCH` | SHA-256 校验失败 |
| `E_INSTALL_FAILED` | 安装失败（预留；当前安装失败放在 `app.install.complete` 的 `success/message` 中返回） |
| `E_INSTALL_NOT_FOUND` | installId 不存在 |
| `E_PACKAGE_NOT_FOUND` | 包不存在（预留） |

---

## 3. 二进制帧

二进制帧用于大块/原始数据，所有多字节整数均为**大端序（Big-Endian）**。

### 3.1 帧结构（固定 12 字节帧头 + payload）

| 偏移 | 大小 | 字段 | 类型 | 说明 |
|---|---|---|---|---|
| 0 | 1 | `type` | uint8 | 帧类型，见 3.2 |
| 1 | 1 | `flags` | uint8 | 标志位，见 3.3 |
| 2 | 2 | `reserved` | uint16 | 保留，固定为 0 |
| 4 | 4 | `channelId` | uint32 | 会话/通道 id，含义随 type 而定（见 3.2） |
| 8 | 4 | `payloadLen` | uint32 | 后面 payload 的字节数（不含帧头） |
| 12 | `payloadLen` | `payload` | bytes | 数据负载 |

约束：`payloadLen ≤ 1 MiB - 12`；`payloadLen` 与实际长度不符或超过上限的帧被丢弃并记日志（不会导致断线）。

### 3.2 帧类型

| type | 名称 | 方向 | channelId | payload 布局 |
|---|---|---|---|---|
| `0x01` | `SCREEN_FRAME` | 客户端 → 服务端 | `streamId` | `int64 ptsUs`（大端，编码器输出时间戳微秒） + H.264 Annex-B 访问单元字节 |
| `0x02` | `SCREEN_CODEC_CONFIG` | 客户端 → 服务端 | `streamId` | SPS/PPS（`csd-0`）原始字节（Annex-B，含起始码 `00 00 00 01`） |
| `0x10` | `TERMINAL_INPUT` | 服务端 → 客户端 | 终端 `sessionId` | 键盘输入原始字节（UTF-8 文本或控制字符，如 `\x03`=Ctrl+C），原样写入 PTY，不做转义 |
| `0x11` | `TERMINAL_OUTPUT` | 客户端 → 服务端 | 终端 `sessionId` | PTY 输出原始字节（不做 UTF-8 边界对齐，按字节流处理） |
| `0x20` | `FILE_DOWNLOAD_DATA` | 客户端 → 服务端 | `transferId` | `int64 offset`（该数据块在文件中的起始字节偏移，大端） + 数据字节 |
| `0x21` | `FILE_UPLOAD_DATA` | 服务端 → 客户端 | `transferId` | `int64 offset`（大端） + 数据字节 |
| `0x22` | `APP_INSTALL_DATA` | 服务端 → 客户端 | `installId` | `int64 offset`（大端） + APK 数据字节 |

> 文件/APK 数据块的 `offset` 必须严格连续（首个数据块 offset = `start` 响应里的 `offset`，之后每块 offset = 上一块 offset + 上一块数据长度）；出现跳号、重复或超出声明大小时任务立即失败。

### 3.3 flags 位定义

| 位 | 值 | 适用 type | 含义 |
|---|---|---|---|
| bit0 | `0x01` | `SCREEN_FRAME` | 该帧是关键帧（IDR / 同步帧） |
| 其它位 | — | — | 保留为 0 |

示例：一个关键帧视频帧，`streamId=1`，ptsUs=123456789，数据长 5000 字节：

```
01 01 00 00 | 00 00 00 01 | 00 00 13 88 | 00 00 00 00 07 5B CD 15 | <5000 字节 H.264>
type flags   reserved     channelId    payloadLen   ptsUs(int64 BE)     AU data
```

---

## 4. 业务消息

约定：
- 「方向」中 **S→C** 表示服务端发给客户端的**请求**（客户端返回响应）；**C→S** 表示客户端发出的事件/请求。
- payload 中标注「必填=否」的字段可省略；省略时取默认值（见「默认」列或说明）。客户端 JSON 解析开启了 `ignoreUnknownKeys`，服务端可安全地增加未来字段。
- 响应 `ok=false` 时 `payload` 为 `null`。

### 4.1 握手与心跳

#### C→S `hello`（请求式，连接建立后的第一条业务消息）

```json
{
  "version": 1,
  "id": "hello-m5x1k2-1",
  "type": "hello",
  "ts": 1766700000000,
  "payload": {
    "deviceName": "Pixel 8",
    "model": "Pixel 8",
    "manufacturer": "Google",
    "brand": "google",
    "androidVersion": "16",
    "sdkInt": 36,
    "appVersion": "1.0.0",
    "appVersionCode": 1,
    "privilegeMode": "root",
    "privilegeSummary": "Root（uid=0）",
    "screen": { "width": 1080, "height": 2400, "densityDpi": 420, "rotation": 0 },
    "kernelVersion": "5.15.123-android14-11",
    "protocolVersion": 1,
    "capabilities": ["terminal", "screen", "input", "files", "apps", "device"],
    "locale": "zh-CN"
  }
}
```

| 字段（payload） | 类型 | 必填 | 说明 |
|---|---|---|---|
| `deviceName` | string | 是 | 设置中的设备名（默认 `Build.MODEL`） |
| `model` / `manufacturer` / `brand` | string | 是 | 设备型号/厂商/品牌 |
| `androidVersion` | string | 是 | 系统版本号（如 `16`） |
| `sdkInt` | int | 是 | API 级别（26 ~ 37） |
| `appVersion` / `appVersionCode` | string / int64 | 是 | 客户端版本名/版本号 |
| `privilegeMode` | string | 是 | 当前生效的提权方式：`root` \| `shizuku` \| `none` |
| `privilegeSummary` | string | 是 | 人类可读描述 |
| `screen` | object | 是 | `{width,height,densityDpi,rotation}`，真实分辨率像素、旋转为 0/1/2/3（0°、90°、180°、270°） |
| `kernelVersion` | string | 是 | 内核版本（`os.version`） |
| `protocolVersion` | int | 是 | `1` |
| `capabilities` | string[] | 是 | 固定为 `["terminal","screen","input","files","apps","device"]` |
| `locale` | string | 否 | 语言标签，如 `zh-CN` |

#### S→C `hello.ack`（响应 `hello`）

成功：

```json
{
  "version": 1,
  "id": "srv-1",
  "type": "hello.ack",
  "reqId": "hello-m5x1k2-1",
  "ok": true,
  "payload": { "serverVersion": "mock-1.0", "sessionId": "sess-1", "heartbeatIntervalMs": 20000 }
}
```

| 字段（payload） | 类型 | 必填 | 默认 | 说明 |
|---|---|---|---|---|
| `serverVersion` | string | 否 | — | 仅用于日志展示 |
| `sessionId` | string | 否 | — | 服务端会话标识 |
| `heartbeatIntervalMs` | int | 否 | 20000 | 建议心跳间隔，客户端仅接受 5000~120000，超出则忽略 |
| `maxFileChunkSize` | int | 否 | — | 预留字段，客户端当前按默认/请求参数分块，不强制采用 |

失败（例如版本不兼容或鉴权未通过）：`ok=false`，`error.code` 为 `E_AUTH_FAILED` 或 `E_UNSUPPORTED_VERSION`。客户端收到 `ok=false` 后会断开连接、不再自动重连，并在界面提示原因。

#### 心跳

- **C→S `ping`**（请求）：`{ "id":"ping-...", "type":"ping", "ts":1766700020000, "payload": { "ts": 1766700020000 } }`
- **S→C `pong`**（响应）：`{ "type":"pong", "reqId":"<ping.id>", "ok":true, "payload": { "ts": 1766700020000, "serverTs": 1766700020005 } }`
- 客户端 10 秒内未收到 `pong` 会主动断开并按退避重连。
- 服务端也可以主动发 `ping` 请求，客户端会立即回 `pong`（`reqId` 为服务端 ping 的 `id`）。
- 另外 OkHttp 还开启了 WebSocket 协议层 Ping 帧（20 秒），作为底层兜底。

#### C→S `device.info`（事件）

当提权模式变化时（检测完成 / Shizuku 授权结果变化等），若已连接，客户端会补发一条 `device.info` 事件，payload 与 `hello` 完全相同（设备名使用最新设置）。

#### S→C `device.info.get`（请求）

无 payload 或 `{}`；响应 payload 与 `hello` 的 payload 相同（`DeviceInfoPayload`）。

### 4.2 设备状态

#### C→S `device.status`（事件，周期上报） / `device.status.get`（S→C 请求，按需查询）

- 周期上报间隔由手机设置「状态上报间隔」决定（1~60 秒，默认 5 秒），连接期间每隔该间隔发送一条 `device.status` 事件。
- S→C `device.status.get`（无 payload）→ 响应 payload 为同一结构。

```json
{
  "version": 1,
  "id": "ah-...",
  "type": "device.status",
  "ts": 1766700005000,
  "payload": {
    "timestamp": 1766700005000,
    "battery": { "percent": 85, "charging": true, "plugged": "usb", "temperatureC": 31.5, "voltageMv": 4100, "health": "good" },
    "cpu": { "usagePercent": 12.3, "cores": 8, "load1": 1.2, "load5": 0.9, "load15": 0.7 },
    "memory": { "totalBytes": 8000000000, "availableBytes": 3600000000, "usedBytes": 4400000000, "usagePercent": 55.0 },
    "storage": { "totalBytes": 120000000000, "freeBytes": 60000000000, "usedBytes": 60000000000, "usagePercent": 50.0 },
    "network": { "connected": true, "type": "wifi", "ipv4": ["192.168.1.5"], "ipv6": [] },
    "screen": { "on": true, "locked": false, "rotation": 0, "width": 1080, "height": 2400 },
    "uptimeSeconds": 123456,
    "model": "Pixel 8",
    "androidVersion": "16",
    "sdkInt": 36,
    "privilegeMode": "root"
  }
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `timestamp` | int64 | 采集时间（Unix 毫秒） |
| `battery.percent` | int | 0~100 |
| `battery.charging` | bool | 是否在充电（充电中或已充满） |
| `battery.plugged` | string | `ac` \| `usb` \| `wireless` \| `dock` \| `none` |
| `battery.temperatureC` | double? | 电池温度（℃），取不到时为 `null`（省略） |
| `battery.voltageMv` | int? | 电压（mV），取不到时省略 |
| `battery.health` | string | `unknown` \| `good` \| `overheat` \| `dead` \| `over_voltage` \| `cold` \| `failure` |
| `cpu.usagePercent` | double? | 两次 `/proc/stat` 采样的差分结果（0~100）；**首次采样没有基准时为 `null`（省略）** |
| `cpu.cores` | int | 逻辑核心数 |
| `cpu.load1/5/15` | double? | `/proc/loadavg` |
| `memory.*` | int64 / double | `/proc/meminfo`（失败时回退 `ActivityManager.MemoryInfo`） |
| `storage.*` | int64 / double | `/data` 分区的 `StatFs` |
| `network.connected` | bool | 当前是否有活跃网络 |
| `network.type` | string | `wifi` \| `cellular` \| `ethernet` \| `vpn` \| `other` \| `none` |
| `network.ipv4` / `ipv6` | string[] | 当前网络地址（IPv6 已过滤 `::1` 与 `fe80::` 链路本地地址） |
| `screen.on` | bool | 屏幕是否亮着（`PowerManager.isInteractive`） |
| `screen.locked` | bool | 是否处于锁屏状态（`KeyguardManager.isKeyguardLocked`） |
| `screen.rotation` / `width` / `height` | int | 当前旋转与真实分辨率 |
| `uptimeSeconds` | int64 | 开机时长（秒，`SystemClock.elapsedRealtime()/1000`） |
| `model` / `androidVersion` / `sdkInt` / `privilegeMode` | — | 同上 |

---

## 5. 终端（PTY）

每个会话对应一个独立的伪终端（`openpty`）与一个 shell 子进程；支持多会话并发（`sessionId` 从 1 递增）。
输出/输入走二进制帧，避免 base64 膨胀；窗口大小、开关走 JSON。

| 方向 | 类型 | 形态 | payload |
|---|---|---|---|
| S→C | `terminal.open` | 请求 | `TerminalOpenPayload` |
| 响应 | `terminal.open` | 响应 | `TerminalOpenedPayload` |
| S→C | *二进制 `0x10` `TERMINAL_INPUT`* | 二进制帧 | channelId=sessionId，payload=原始输入字节 |
| C→S | *二进制 `0x11` `TERMINAL_OUTPUT`* | 二进制帧 | channelId=sessionId，payload=PTY 输出原始字节 |
| S→C | `terminal.resize` | 请求 | `TerminalResizePayload`，成功响应无 payload |
| S→C | `terminal.close` | 请求 | `TerminalClosePayload`，成功响应无 payload |
| C→S | `terminal.exit` | 事件 | `TerminalExitPayload`（会话结束/被关闭后必然发送一次） |

### 5.1 `terminal.open`

请求 payload：

| 字段 | 类型 | 必填 | 默认 | 说明 |
|---|---|---|---|---|
| `cols` | int | 否 | 80 | 列数，1~1000 |
| `rows` | int | 否 | 24 | 行数，1~1000 |
| `shell` | string | 否 | `sh` | `sh`（`/system/bin/sh`）或 `bash`（`/system/bin/bash`，设备无 bash 时自动回退 sh，并在响应 `shell` 里返回实际路径） |

```json
{ "version":1, "id":"srv-2", "type":"terminal.open", "payload": { "cols": 120, "rows": 40, "shell": "sh" } }
```

成功响应 payload（`TerminalOpenedPayload`）：

```json
{ "version":1, "id":"ah-...", "type":"terminal.open", "reqId":"srv-2", "ok":true,
  "payload": { "sessionId": 1, "cols": 120, "rows": 40, "shell": "/system/bin/sh", "privilegeMode": "root" } }
```

可能错误：`E_NO_PRIVILEGE`（未授权）、`E_BAD_REQUEST`（cols/rows 越界、不支持的 shell）、`E_INTERNAL`（helper 部署/进程启动失败）。

> 实现说明：客户端把 NDK 编译的 `libpty_helper.so` 复制到 `/data/local/tmp/androidhelp/` 后，以提权身份启动 `libpty_helper.so <shell路径> <cols> <rows>`；helper 用 `openpty(3)+fork()+setsid()+TIOCSCTTY` 建立真 PTY，再 `exec` shell。因此 `vim`/`top`、Ctrl+C、`TIOCSWINSZ`（`stty size`）均按真实终端工作。

### 5.2 终端输入 / 输出（二进制帧）

- 输入：S→C 二进制帧 `type=0x10`（`TERMINAL_INPUT`），`channelId=sessionId`，`payload` 为要写入 PTY 主端的原始字节。
  例：输入 `ls -l\n` → payload = `6C 73 20 2D 6C 0A`；Ctrl+C → payload = `03`。
- 输出：C→S 二进制帧 `type=0x11`（`TERMINAL_OUTPUT`），`channelId=sessionId`，`payload` 为 PTY 输出原始字节（单帧最大约 16 KiB 块，可能从任意 UTF-8 字节处切分，接收方应按字节流累积）。
- 背压策略：每个会话的输出待发送队列上限 **4 MiB**；超过后丢弃最新输出并每 2 秒最多记一条 WARN 日志（累计丢弃字节数写入日志），不会 OOM。握手/心跳/其它业务不受影响（共用同一条 WebSocket，但终端帧由 OkHttp 发送队列独立排队）。

### 5.3 `terminal.resize`

```json
{ "version":1, "id":"srv-3", "type":"terminal.resize", "payload": { "sessionId": 1, "cols": 100, "rows": 30 } }
```

客户端对 PTY 主端执行 `ioctl(TIOCSWINSZ)`（内核自动向 shell 发送 SIGWINCH），成功响应 payload 为 `null`。
错误：`E_SESSION_NOT_FOUND`、`E_BAD_REQUEST`（cols/rows 越界）。

### 5.4 `terminal.close`

```json
{ "version":1, "id":"srv-4", "type":"terminal.close", "payload": { "sessionId": 1 } }
```

客户端向 helper 发关闭控制帧 → 发送 SIGHUP 给 shell 进程组 → 1.5 秒内未退出升级为 `SIGTERM`/`SIGKILL`，回收 fd 与子进程；随后发送 `terminal.exit` 事件。响应 `ok=true`（payload 为 `null`）；会话不存在返回 `E_SESSION_NOT_FOUND`。

### 5.5 C→S `terminal.exit`（事件）

```json
{ "version":1, "id":"ah-...", "type":"terminal.exit", "ts":1766700100000,
  "payload": { "sessionId": 1, "exitCode": 0, "signal": 0 } }
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `sessionId` | int | 会话 id |
| `exitCode` | int | 退出码；被信号杀死时为 `128 + signal` |
| `signal` | int | 终止信号编号（如 9=SIGKILL、15=SIGTERM、1=SIGHUP）；正常退出为 0 |

无论是 shell 自然退出还是控制端 `terminal.close` / 权限模式变化 / 连接断开导致会话被清理，都会发送本事件（连接已断时发送失败则丢失）。

---

## 6. 投屏（MediaProjection + H.264 硬编码）

**授权限制（平台强制）**：
- 手机用户需在 App 的「权限引导」页点击「授权投屏」，通过系统 `createScreenCaptureIntent()` 同意录屏；
- Android 14+：必须先启动 `mediaProjection` 类型前台服务并 `startForeground()`，才能调用 `getMediaProjection()`；
- Android 14+：**一次授权令牌只能调用一次 `createVirtualDisplay()`**（一次投屏会话）。会话结束、出错或连接断开后令牌作废，下次投屏前需要用户重新授权（`screen.start` 会返回 `E_SCREEN_PERMISSION_REQUIRED`，控制端应提示用户去手机 App 重新点「授权投屏」）。

| 方向 | 类型 | 形态 | 说明 |
|---|---|---|---|
| S→C | `screen.start` | 请求 | 启动投屏会话 |
| 响应 | `screen.start` | 响应 | `ScreenStartedPayload`（实际编码参数） |
| C→S | *二进制 `0x02` `SCREEN_CODEC_CONFIG`* | 二进制帧 | SPS/PPS（Annex-B） |
| C→S | *二进制 `0x01` `SCREEN_FRAME`* | 二进制帧 | `int64 ptsUs` + H.264 Annex-B 访问单元；`flags bit0=1` 表示关键帧 |
| S→C | `screen.stop` | 请求 | 停止投屏 |
| S→C | `screen.keyframe` | 请求 | 请求立即产生关键帧 |
| C→S | `screen.config` | 事件 | 旋转/分辨率变化，已重建编码管线 |
| C→S | `screen.stopped` | 事件 | 会话结束（请求停止、系统/用户停止、错误） |

### 6.1 `screen.start`

请求 payload（全部可选；省略时使用手机 App「设置 → 投屏参数」里的默认值）：

| 字段 | 类型 | 必填 | 默认 | 说明 |
|---|---|---|---|---|
| `scale` | string | 否 | 设置值（默认 `720p`） | `original` 原画 \| `1080p` \| `720p`。1080p/720p 表示**短边上限**（不放大）：例如 1080×2400 原画在 720p 下为 720×1600 |
| `bitRate` | int | 否 | 设置值（默认 4000000） | 目标码率 bps，夹取到 100000~50000000 |
| `frameRate` | int | 否 | 设置值（默认 30） | 目标帧率 fps，夹取到 5~60 |

```json
{ "version":1, "id":"srv-10", "type":"screen.start", "payload": { "scale": "720p", "bitRate": 3000000, "frameRate": 30 } }
```

成功响应 payload（`ScreenStartedPayload`）：

```json
{ "version":1, "id":"ah-...", "type":"screen.start", "reqId":"srv-10", "ok":true,
  "payload": { "streamId": 1, "width": 720, "height": 1600, "bitRate": 3000000, "frameRate": 30, "codec": "h264", "rotation": 0 } }
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `streamId` | int | 投屏流 id，从 1 递增；对应二进制帧 `channelId` |
| `width` / `height` | int | 实际采集/编码尺寸（已按编码器对齐要求对齐，且为编码器支持尺寸） |
| `bitRate` / `frameRate` | int | 实际使用的码率（bps）与帧率 |
| `codec` | string | 固定 `h264`（`video/avc`） |
| `rotation` | int | 建立管线时的屏幕旋转（0/1/2/3） |

可能错误：`E_SCREEN_PERMISSION_REQUIRED`（手机端未授权/令牌已用/过期）、`E_SCREEN_ALREADY_RUNNING`、`E_BAD_REQUEST`（scale 非法）、`E_ENCODER_ERROR`（编码器初始化失败或不支持该分辨率）、`E_SCREEN_UNAVAILABLE`（超时 15 秒 / 服务启动失败）。

**数据顺序**：本响应发出后，客户端依次发送 `SCREEN_CODEC_CONFIG`（SPS/PPS）与关键帧/普通帧（`SCREEN_FRAME`）。帧率由 VirtualDisplay 刷新驱动；编码器每 2 秒自动产生一个关键帧，也可通过 `screen.keyframe` 立即请求同步帧。

### 6.2 `screen.stop`

```json
{ "version":1, "id":"srv-11", "type":"screen.stop", "payload": { "streamId": 1 } }
```

`streamId` 可省略（省略则停止当前会话；给了但与当前不符返回 `E_BAD_REQUEST`；没有会话返回 `E_SCREEN_NOT_RUNNING`）。
客户端释放 MediaCodec / Surface / VirtualDisplay / MediaProjection，停止前台服务，响应 `ok=true`，并发送 `screen.stopped {streamId, reason:"requested"}` 事件。

### 6.3 `screen.keyframe`

```json
{ "version":1, "id":"srv-12", "type":"screen.keyframe", "payload": { "streamId": 1 } }
```

`streamId` 可省略（校验规则同上）。客户端调用 `MediaCodec.setParameters(PARAMETER_KEY_REQUEST_SYNC_FRAME)`，随后会输出一个 `flags.KEYFRAME=1` 的帧。响应 `ok=true`（无 payload）。错误：`E_SCREEN_NOT_RUNNING`、`E_BAD_REQUEST`。

### 6.4 C→S `screen.config`（事件）

屏幕旋转或分辨率变化时，客户端**不重新创建 VirtualDisplay**，而是释放旧编码器 → `VirtualDisplay.resize(w,h,dpi)` → `setSurface(新编码器输入 Surface)`。完成后发送：

```json
{ "version":1, "id":"ah-...", "type":"screen.config", "ts":1766700200000,
  "payload": { "streamId": 1, "width": 1600, "height": 720, "rotation": 1, "bitRate": 3000000, "frameRate": 30 } }
```

随后会重新发送 `SCREEN_CODEC_CONFIG`（新 SPS/PPS）和关键帧。控制端收到后应重置解码器尺寸。

### 6.5 C→S `screen.stopped`（事件）

```json
{ "version":1, "id":"ah-...", "type":"screen.stopped", "ts":1766700300000,
  "payload": { "streamId": 1, "reason": "user", "message": "系统或用户停止了屏幕共享" } }
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `streamId` | int | 结束的投屏流 id |
| `reason` | string | `requested`（控制端 `screen.stop`）\| `user`（系统/用户停止：系统弹窗停止共享、通知栏「停止投屏」）\| `error`（编码器错误、服务被终止等） |
| `message` | string | 可选说明 |

**已知限制**：息屏时 `VirtualDisplay` 不会产生新的帧（Android 平台限制，控制端应提示用户亮屏）；息屏期间如需操作需先 `input.key wakeup`。

---

## 7. 输入注入（反向操控）

所有坐标 `x`、`y`、`x1`…`y2` 都是 **0~1 归一化坐标**（相对于当前屏幕真实宽高；客户端按 `round(v * (size - 1))` 换算为像素，并随屏幕旋转自动取当前尺寸）。
所有输入命令都通过提权身份执行（`input` 命令），经由一条常驻提权 `sh` 严格按到达顺序逐条执行。

| 方向 | 类型 | 形态 | 说明 |
|---|---|---|---|
| S→C | `input.touch` | 请求 | 触控流 down/move/up（入队即响应） |
| S→C | `input.tap` | 请求 | 点击 / 长按（执行完响应） |
| S→C | `input.swipe` | 请求 | 滑动（执行完响应） |
| S→C | `input.text` | 请求 | 文本输入（仅 ASCII 可见字符） |
| S→C | `input.key` | 请求 | 远程按键 / 休眠 / 唤醒（执行完响应） |
| C→S | `input.error` | 事件 | `input.touch` 异步执行失败时上报 |

离散命令（tap/swipe/text/key）成功响应 payload 为 `InputResultPayload`：`{ "key": "back", "output": "..." }`（`key` 仅 `input.key` 有；`output` 为命令原始输出，可省略）。执行失败返回 `ok=false`、`error.code` 为 `E_INPUT_FAILED`（或 `E_UNSUPPORTED_TEXT`/`E_BAD_REQUEST`/`E_NO_PRIVILEGE`）。

### 7.1 `input.touch`

```json
{ "version":1, "id":"srv-20", "type":"input.touch", "payload": { "action": "down", "x": 0.5, "y": 0.75 } }
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `action` | string | 是 | `down` \| `move` \| `up` |
| `x` / `y` | double | 是 | 0~1 归一化坐标（越界返回 `E_BAD_REQUEST`） |

成功响应（入队后立即返回）：`payload = { "queued": true }`。

实现说明：
- **Android 11+（API 30+）**：每条事件对应 `input motionevent DOWN|MOVE|UP <px> <py>`，由常驻 shell 严格有序执行；队尾尚未执行的 `MOVE` 会被最新 `MOVE` 合并替换（避免拖动越拖越积压）。
- **Android 8~10**：系统没有 `input motionevent`，降级为：`down` 记录起点、`move` 记录最新坐标、`up` 时执行一条 `input swipe x1 y1 x2 y2 <按住时长ms>` 完成整段手势。
- 异步执行失败（`input` 返回非 0 或 shell 异常）会发送 `input.error` 事件，同一动作 500ms 内不重复上报：

```json
{ "version":1, "id":"ah-...", "type":"input.error", "payload": { "action": "touch.move", "code": "E_INPUT_FAILED", "message": "..." } }
```

> 性能提示：每次 `input` 调用都会启动一个 `app_process`（约 100~400ms），因此由控制端逐条发的 MOVE 无法达到 60fps 丝滑拖动；需要平滑滑动/惯性滑动时请直接发 `input.swipe`（单条 `input swipe` 内部由系统平滑插值）。

### 7.2 `input.tap`

```json
{ "version":1, "id":"srv-21", "type":"input.tap", "payload": { "x": 0.5, "y": 0.5, "durationMs": 0 } }
```

| 字段 | 类型 | 必填 | 默认 | 说明 |
|---|---|---|---|---|
| `x` / `y` | double | 是 | — | 0~1 归一化坐标 |
| `durationMs` | int | 否 | 0 | 0 为普通点击（`input tap`）；>0 为长按（`input swipe x y x y durationMs`，上限 60000ms） |

### 7.3 `input.swipe`

```json
{ "version":1, "id":"srv-22", "type":"input.swipe", "payload": { "x1": 0.8, "y1": 0.5, "x2": 0.2, "y2": 0.5, "durationMs": 300 } }
```

| 字段 | 类型 | 必填 | 默认 | 说明 |
|---|---|---|---|---|
| `x1`/`y1`/`x2`/`y2` | double | 是 | — | 起止归一化坐标 |
| `durationMs` | int | 否 | 300 | 滑动时长，夹取 1~60000ms |

### 7.4 `input.text`

```json
{ "version":1, "id":"srv-23", "type":"input.text", "payload": { "text": "hello world" } }
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `text` | string | 是 | 非空，最长 4096 字符；**仅支持 ASCII 可见字符 0x20~0x7E**（含空格） |

- 实现：`input text '<单引号转义后的文本>'`。
- **限制**：含中文、emoji、换行等非 ASCII 字符时返回 `E_UNSUPPORTED_TEXT`（`Android` 的 `input text` 只支持虚拟键盘字符映射表内的 ASCII 字符，这是平台限制；客户端明确拒绝而不是悄悄输入错误内容）。

### 7.5 `input.key`

```json
{ "version":1, "id":"srv-24", "type":"input.key", "payload": { "key": "back" } }
```

`key` 取值：
- 别名：`back`、`home`、`recents`（多任务）、`power`、`volume_up`、`volume_down`、`mute`、`wakeup`（唤醒）、`sleep`（休眠/锁屏）、`enter`、`menu`、`tab`、`backspace`、`delete`、`search`、`camera`、`dpad_up`、`dpad_down`、`dpad_left`、`dpad_right`、`dpad_center`、`media_play_pause`、`media_next`、`media_previous`
- 或直接写 `KEYCODE_XXX`（如 `KEYCODE_BACK`）
- 或数字 keycode（0~1000）

执行：`input keyevent <KEYCODE>`. 不支持的 key 返回 `E_BAD_REQUEST`。
休眠/唤醒：`{"key":"sleep"}` → `KEYCODE_SLEEP`；`{"key":"wakeup"}` → `KEYCODE_WAKEUP`。**不绕过锁屏密码**。

---

## 8. 文件传输

路径一律为**设备绝对路径**，由客户端规范化（折叠 `.` 与 `..`）；非绝对路径返回 `E_INVALID_PATH`。底层通过提权 shell（root 或 Shizuku 的 shell 身份）访问：root 可访问任意路径；Shizuku 为 shell 权限，受限目录返回 `E_PERMISSION_DENIED`。

### 8.1 `file.list`

请求：`{ "path": "/sdcard" }` → 响应 payload：

```json
{
  "path": "/sdcard",
  "entries": [
    { "name": "Download", "path": "/sdcard/Download", "type": "dir", "size": 4096, "mtimeMs": 1766700000000, "mode": "771" },
    { "name": "a.txt", "path": "/sdcard/a.txt", "type": "file", "size": 12, "mtimeMs": 1766700000000, "mode": "660" }
  ]
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `name` | string | 条目名 |
| `path` | string | 完整绝对路径 |
| `type` | string | `file` \| `dir` \| `link` \| `other` |
| `size` | int64 | 字节数（符号链接为指向目标的大小，失败为 0） |
| `mtimeMs` | int64 | 修改时间（毫秒） |
| `mode` | string | 八进制权限串（如 `644`、`755`；取不到时为空串） |

排序：目录在前，再按名称忽略大小写升序。错误：`E_NOT_FOUND`、`E_NOT_DIRECTORY`、`E_INVALID_PATH`、`E_PERMISSION_DENIED`。

### 8.2 `file.stat`

请求：`{ "path": "/sdcard/a.txt" }` → 响应 payload：

```json
{ "path": "/sdcard/a.txt", "type": "file", "size": 12, "mtimeMs": 1766700000000, "mode": "660",
  "readable": true, "writable": true, "executable": false }
```

### 8.3 `file.mkdir`

请求：`{ "path": "/sdcard/newdir", "parents": true }`（`parents` 默认 `true`，等价 `mkdir -p`；`false` 时父目录不存在返回 `E_NOT_FOUND`）
→ 响应 payload：`{ "path": "/sdcard/newdir" }`。目标已存在且是目录时幂等成功；存在且不是目录返回 `E_ALREADY_EXISTS`。

### 8.4 `file.rename`

请求：`{ "src": "/sdcard/a.txt", "dst": "/sdcard/b.txt" }` → 响应 payload：`{ "src": "...", "dst": "..." }`。
错误：`E_NOT_FOUND`（源不存在）、`E_ALREADY_EXISTS`（目标已存在）、`E_BAD_REQUEST`（源=目标、根目录、把目录移到自己的子目录）、`E_PERMISSION_DENIED`、`E_IO`。

### 8.5 `file.delete`

请求：`{ "path": "/sdcard/a.txt", "recursive": false }` → 响应 payload：`{ "path": "...", "deleted": 1 }`。

| 类型 | `recursive=false` | `recursive=true` |
|---|---|---|
| 文件 / 符号链接 | `rm -f` 删除 | 同左 |
| 目录 | `rmdir`；非空返回 `E_NOT_EMPTY` | `rm -rf` 递归删除目录及内容 |

拒绝删除根目录 `/`（`E_BAD_REQUEST`）；不存在返回 `E_NOT_FOUND`。

### 8.6 下载（手机 → 控制端）

1. **S→C `file.download.start`**：

   | 字段 | 类型 | 必填 | 默认 | 说明 |
   |---|---|---|---|---|
   | `path` | string | 是 | — | 要下载的文件绝对路径（不能是目录） |
   | `offset` | int64 | 否 | 0 | 断点续传起始偏移（0~文件大小）；`offset=size` 时发送 0 个数据块直接完成 |
   | `chunkSize` | int | 否 | 256 KiB | 每个二进制数据块的最大字节数，夹取 16 KiB~512 KiB |

   响应 payload（`FileDownloadStartResult`）：

   ```json
   { "transferId": 1, "path": "/sdcard/big.bin", "size": 104857600, "offset": 0, "chunkSize": 262144 }
   ```

   `transferId` 为客户端分配的全局递增整数（下载/上传/安装共用同一序列）。

2. **C→S 二进制帧 `0x20` `FILE_DOWNLOAD_DATA`**：按顺序发送文件数据块，`channelId=transferId`，payload = `int64 offset` + 数据（`offset` 从响应中的 `offset` 开始，逐块递增）。

3. **C→S 事件 `file.transfer.progress`**（约每 500ms 或进度变化 ≥5% 一次）：

   ```json
   { "type":"file.transfer.progress", "payload": { "transferId":1, "direction":"download", "path":"/sdcard/big.bin",
     "transferred": 5242880, "total": 104857600, "percent": 5.0 } }
   ```

   `transferred` 为文件中的绝对位置（0..total）；`total` 为文件总大小。

4. **结束事件**：
   - 成功 **C→S `file.transfer.complete`**：

     ```json
     { "type":"file.transfer.complete", "payload": { "transferId":1, "direction":"download", "path":"/sdcard/big.bin",
       "size": 104857600, "sha256": "cf80..." } }
     ```

     `sha256` 为整文件 SHA-256（小写十六进制）；**仅当 `offset=0` 时计算**，续传下载（offset>0）时为 `null`（省略）。
   - 失败 **C→S `file.transfer.failed`**：

     ```json
     { "type":"file.transfer.failed", "payload": { "transferId":1, "direction":"download", "path":"/sdcard/big.bin",
       "code":"E_IO", "message":"..." } }
     ```

5. **S→C `file.download.cancel`**：`{ "transferId": 1 }` → 响应 `ok=true`。取消后客户端立即停止发送，**不再发送**进度/完成/失败事件；未知 id 返回 `E_TRANSFER_NOT_FOUND`。

- 并发上限 4 个（下载+上传合计），超出返回 `E_TOO_MANY_TRANSFERS`。
- 大文件全程流式（`tail -c +<offset+1>` 读，每块 ≤512 KiB），内存占用与文件大小无关。
- 如果连接持续拥塞导致某块重试 25 次（约 5 秒）仍无法入队，会失败并发送 `file.transfer.failed {code:"E_IO"}`。

### 8.7 上传（控制端 → 手机）

1. **S→C `file.upload.start`**：

   | 字段 | 类型 | 必填 | 默认 | 说明 |
   |---|---|---|---|---|
   | `path` | string | 是 | — | 目标文件绝对路径；父目录必须已存在且是目录 |
   | `size` | int64 | 是 | — | 文件总大小（字节，≥0） |
   | `offset` | int64 | 否 | 0 | 断点续传偏移（0~size）；`>0` 时要求临时文件 `<path>.ahpart` 存在且大小恰好等于 `offset`，否则 `E_RESUME_MISMATCH` |
   | `overwrite` | bool | 否 | `true` | 目标文件已存在时是否允许覆盖；`false` 时返回 `E_ALREADY_EXISTS` |
   | `sha256` | string | 否 | — | 整文件 SHA-256（64 位十六进制）；可在 `start` 或 `complete` 中提供 |
   | `chunkSize` | int | 否 | 256 KiB | 期望的分块大小，夹取 16 KiB~512 KiB |

   响应 payload（`FileUploadStartResult`）：

   ```json
   { "transferId": 2, "path": "/sdcard/up.bin", "offset": 0, "chunkSize": 262144,
     "tempPath": "/sdcard/up.bin.ahpart" }
   ```

   数据先写入临时文件 `<path>.ahpart`（`offset=0` 时截断重写，`offset>0` 时追加）。

2. **S→C 二进制帧 `0x21` `FILE_UPLOAD_DATA`**：`channelId=transferId`，payload = `int64 offset` + 数据。
   - `offset` 必须严格连续（第一块 = 响应里的 `offset`），否则任务中止并发送 `file.transfer.failed`；
   - `offset + 数据长度` 超过 `size` 同样中止；同一任务数据块超过 32 块缓冲会返回 `E_BUSY` 并中止。

3. **C→S 事件 `file.transfer.progress`**（`direction:"upload"`，`transferred` 为累计已写入字节数）。

4. **S→C `file.upload.complete`**：`{ "transferId": 2, "sha256": "可选" }`
   客户端等待写入完成 → 校验 `已收字节数 == size` → 校验 SHA-256（若提供；**`offset>0` 的续传跳过整体校验**，日志会提示）→ 把临时文件 `mv -f` 为 `path`。

   成功响应 payload（`FileUploadResult`）：

   ```json
   { "version":1, "id":"ah-...", "type":"file.upload.complete", "reqId":"srv-30", "ok":true,
     "payload": { "path": "/sdcard/up.bin", "size": 10485760, "sha256": "9f2c..." } }
   ```

   - 若校验失败：响应 `ok=false`（`E_CHECKSUM_MISMATCH` 时删除损坏临时文件；`E_IO` 表示不完整，**临时文件保留**，可用 `file.upload.start` 带 `offset=已接收字节数` 续传）；同时（除校验失败等 complete 阶段错误外）中途失败已通过 `file.transfer.failed` 事件通知。
   - `sha256` 在响应中可能为 `null`（`offset>0` 续传无法计算整文件哈希）。

5. **S→C `file.upload.cancel`**：`{ "transferId": 2, "deleteTemp": true }` → 响应 `ok=true`；`deleteTemp` 默认 `true`（删除 `.ahpart` 临时文件）；取消后不再发送事件。

**极端边界说明**：`overwrite=false` 且目标文件在 `complete` 时才出现（并发竞争）同样返回 `E_ALREADY_EXISTS`，临时文件保留。

---

## 9. 应用管理

### 9.1 `app.list`

请求：`{ "includeSystem": true }`（默认 `true`）→ 响应 payload：

```json
{ "apps": [
  { "packageName": "com.example.app", "label": "示例应用", "versionName": "1.2.3", "versionCode": 123,
    "isSystem": false, "enabled": true }
] }
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `packageName` | string | 包名 |
| `label` | string | 应用名（`PackageManager.getApplicationLabel`） |
| `versionName` | string? | 版本名（可能为 `null`） |
| `versionCode` | int64 | 版本号（`longVersionCode` / 旧版 `versionCode`） |
| `isSystem` | bool | `FLAG_SYSTEM` 或 `FLAG_UPDATED_SYSTEM_APP` |
| `enabled` | bool | 当前是否启用 |

排序：第三方应用在前，再按 `label` 忽略大小写升序。该操作不需要提权（依赖 Manifest 声明的 `QUERY_ALL_PACKAGES` 权限）。

### 9.2 APK 流式安装

1. **S→C `app.install.start`**：

   | 字段 | 类型 | 必填 | 说明 |
   |---|---|---|---|
   | `fileName` | string | 否 | 仅用于日志展示 |
   | `size` | int64 | 是 | APK 字节数（>0） |
   | `sha256` | string | 否 | 整包 SHA-256（64 位十六进制），提供时在 `complete` 前校验 |

   响应 payload：`{ "installId": 3, "chunkSize": 262144 }`。同一时刻只允许一个安装任务，否则 `E_BUSY`。

2. **S→C 二进制帧 `0x22` `APP_INSTALL_DATA`**：`channelId=installId`，payload = `int64 offset` + APK 数据块（offset 必须从 0 开始连续，规则同上传；缓冲 32 块，满则 `E_BUSY` 中止）。

3. **C→S 事件 `app.install.progress`**：`{ "installId": 3, "received": 1048576, "total": 10485760 }`（约每 500ms 或 ≥5% 一次）。

4. **S→C `app.install.complete`**：`{ "installId": 3 }`
   客户端等待落盘 → 校验大小与 sha256（若提供）→ 以提权身份执行 `pm install -r --user 0 /data/local/tmp/androidhelp/install-3.apk`（最长 180 秒）→ 清理临时文件。
   响应（`ok=true`，安装结果在 payload 中）：

   ```json
   { "version":1, "id":"ah-...", "type":"app.install.complete", "reqId":"srv-40", "ok":true,
     "payload": { "installId": 3, "success": true, "message": "Success" } }
   ```

   | 字段 | 类型 | 说明 |
   |---|---|---|
   | `installId` | int | 安装任务 id |
   | `success` | bool | `pm install` 是否成功（退出码 0 且输出含 `Success` 不含 `Failure`） |
   | `packageName` | string? | 预留，当前为 `null`（不从 `pm install` 输出解析） |
   | `message` | string? | `pm install` 的原始输出（失败时为 `Failure [INSTALL_FAILED_...]` 等原始错误） |

   数据接收阶段出错（offset 不连续、写入失败、sha 不匹配、接收不完整等）时返回 `ok=false` 与对应错误码；`success=false` 表示 APK 已接收完整但 `pm install` 失败（响应仍为 `ok=true`）。

5. **S→C `app.install.cancel`**：`{ "installId": 3 }` → 响应 `ok=true`，中止接收并删除临时文件；未知 id 返回 `E_INSTALL_NOT_FOUND`。

### 9.3 其它应用操作

所有操作通过提权 shell 执行，返回 `ok=true` + `AppOpResult`（除非参数非法/无权限）：

```json
{ "success": true, "output": "Success", "message": null }
```

| 类型 | 请求 payload | 执行的命令 | `success` 判定 |
|---|---|---|---|
| `app.uninstall` | `{ "packageName": "com.x", "keepData": false }` | `pm uninstall [-k] --user 0 <pkg>` | 退出码 0 且输出不含 failure/error/exception/does not exist |
| `app.forceStop` | `{ "packageName": "com.x" }` | `am force-stop <pkg>` | 同上 |
| `app.launch` | `{ "packageName": "com.x", "activity": "可选，如 .MainActivity 或 全限定类名" }` | 无 `activity`：`monkey -p <pkg> -c android.intent.category.LAUNCHER 1`；有 `activity`：`am start -n <pkg>/<activity>` | monkey：退出码 0 且输出包含 `Events injected: 1` 且无 `no activities`/`aborted`；am start：退出码 0 且无 `Error`/`Exception` |
| `app.setEnabled` | `{ "packageName": "com.x", "enabled": false }` | 启用：`pm enable --user 0 <pkg>`；停用：`pm disable-user --user 0 <pkg>` | 同上的通用判定 |

- `packageName` 必须是合法的 Android 包名（`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$`），否则 `E_BAD_REQUEST`；`activity` 只允许 `[A-Za-z0-9_.$/]`。
- 失败时 `success=false`，`message` 包含原始错误输出（如 `monkey aborted`、`Error: ...`、`Failure [...]`）。
- 停用系统关键应用可能导致设备异常，控制端需自行确认；本客户端不做白名单限制。

---

## 10. 典型时序

### 10.1 连接 → 握手 → 心跳 → 终端

```
Client                                          Server
  |---- HTTP Upgrade (Authorization: Bearer t) --->|
  |<--------------- 101 Switching Protocols -------|
  |-- hello -------------------------------------->|
  |<------------------------------- hello.ack -----|
  |== 20s 后 ping (reqId=ping-1) =================>|
  |<-------------------------- pong (reqId=ping-1)|
  |<---------------------- terminal.open{80,24} ---|
  |-- terminal.opened{sessionId:1,...} ----------->|
  |== 二进制 0x11 [channelId=1] "sh-5.2# " ========>|
  |<== 二进制 0x10 [channelId=1] "ls\n" ===========|
  |== 二进制 0x11 [channelId=1] 输出... ===========>|
  |<------------------- terminal.resize{1,120,40} -|
  |-- terminal.resize ok ------------------------->|
  |<------------------------- terminal.close{1} ---|
  |-- terminal.close ok -------------------------->|
  |-- terminal.exit{sessionId:1,exitCode:0} ------>|
```

### 10.2 投屏

```
User(手机) 点「授权投屏」 → 系统弹窗允许 → App 暂存令牌（PermissionReady）
Server -- screen.start{scale:"720p",bitRate:3000000,frameRate:30} --> Client
Client: 启动 ScreenCaptureService(mediaProjection FGS) → startForeground → getMediaProjection
        → registerCallback → 配置 MediaCodec(H.264 Surface) → createVirtualDisplay
Client -- screen.start ok {streamId:1,width:720,height:1600,...} --> Server
Client == 0x02 SCREEN_CODEC_CONFIG (SPS/PPS) ==> Server
Client == 0x01 SCREEN_FRAME (keyframe, ptsUs+AU) ==> Server
Client == 0x01 SCREEN_FRAME (P-frame) ... ==> Server
（旋转）Client -- screen.config{streamId:1,width:1600,height:720,rotation:1} --> Server
        Client == 0x02 新 SPS/PPS ==> 关键帧 ==>
Server -- screen.keyframe{streamId:1} --> Client → 下一帧 flags.KEYFRAME=1
Server -- screen.stop{streamId:1} --> Client
Client -- screen.stop ok --> Server
Client -- screen.stopped{streamId:1,reason:"requested"} -->
```

### 10.3 上传文件（含断点续传）

```
Server -- file.upload.start{path:"/sdcard/up.bin",size:10485760,overwrite:true,sha256:"9f2c..."} --> Client
Client -- file.upload.start ok {transferId:2,path,offset:0,chunkSize:262144,tempPath:"/sdcard/up.bin.ahpart"} --> Server
Server == 0x21 FILE_UPLOAD_DATA [offset=0] ==> Client   （重复直到 10MB）
Client -- file.transfer.progress{transferId:2,direction:"upload",transferred:...,total:10485760,percent:...} --> Server
（若中途断线：重新 upload.start 带 offset=已写入字节数 即可从 .ahpart 续传）
Server -- file.upload.complete{transferId:2} --> Client
Client -- file.upload.complete ok {path:"/sdcard/up.bin",size:10485760,sha256:"9f2c..."} --> Server
```

---

## 11. 版本与扩展约定

- 信封 `version` 字段标识协议主版本，当前为 `1`。不兼容的修改必须递增该值；服务端可在 `hello.ack` 中通过 `error.code = E_UNSUPPORTED_VERSION` 拒绝旧客户端。
- 新增可选字段属于兼容扩展：客户端解析 JSON 时忽略未知字段；新增 payload 字段必须有合理默认值或在文档中注明「必填=否」。
- 新增消息类型使用 `<模块>.<动作>` 命名（如 `file.xxx`、`app.xxx`、`input.xxx`、`screen.xxx`）。
- 二进制帧 `flags` 未用位、`reserved` 字段保留给未来扩展（当前必须为 0，接收方应忽略）。
- 客户端常量定义位于 `protocol/ProtocolConstants.kt`（`Protocol`、`BinaryType`、`BinaryFlags`、`ErrorCode`、`Msg`），payload 定义位于 `protocol/Payloads.kt`，二进制帧编解码位于 `protocol/BinaryFrame.kt`。本文档与上述代码保持一一对应。