# AndroidHelp Server（Windows 服务端）

AndroidHelp 的 Windows 服务端应用：**Go 单文件 exe + `go:embed` 内嵌浏览器 Web 控制台**，零运行时依赖。
手机上的 AndroidHelp 客户端（被控端）主动出站连接本服务端，用户在浏览器打开控制台，对已连接的手机进行远程操作：设备列表、终端（xterm.js）、实时投屏与操控（WebCodecs 解码 + 鼠标/键盘/快捷键）、文件传输、应用管理、设备状态、远程按键。

- **协议**：严格按客户端产出的 [`docs/PROTOCOL.md`](docs/PROTOCOL.md)（version 1，原样拷贝未修改）实现；服务端只做**协议中转 + 状态管理 + 界面**，具体的终端 / 投屏 / 文件 / 应用等执行逻辑都在 Android 客户端。
- **控制台**：原生 HTML / CSS / JS（ES Modules），简体中文，无任何 CDN 外链，xterm.js 本地打包在 `web/vendor/`，断网环境可用。
- **鉴权**：单管理员密码 + cookie 会话；首次启动在控制台窗口打印一次性「初始化码」，输入后才能设置密码；设备接入用设备 Token（`Authorization: Bearer <token>`）。
- **持久化**：SQLite（纯 Go 驱动 `modernc.org/sqlite`，免 cgo）；配置 `config.json`。
- **frp 友好**：监听本地端口，不依赖公网 IP / 真实客户端 IP / 自行终结 TLS（均可选）。

---

## 1. 快速开始

### 1.1 直接运行（已编译好的 exe）

1. 把 `AndroidHelpServer.exe` 放到一个**可写目录**（例如 `D:\AndroidHelpServer\`），双击运行。
2. 控制台窗口会打印：

```
================================================================
  AndroidHelp Server v1.1.0（协议版本 1）
----------------------------------------------------------------
  数据目录 : D:\AndroidHelpServer\data
  配置文件 : D:\AndroidHelpServer\config.json（首次运行已自动生成默认配置）
  数据库   : D:\AndroidHelpServer\data\androidhelp.db
  TLS      : 未启用（HTTP，可由 frp / 反向代理终结 TLS）
----------------------------------------------------------------
  控制台访问地址（用 Chrome / Edge 打开）:
    http://localhost:8080
    http://192.168.x.x:8080
  设备接入地址（手机 App「设置 → 服务器地址」填写）:
    ws://127.0.0.1:8080/
----------------------------------------------------------------
  【首次使用 · 一次性初始化码】

        初始化码：  ABCD-EFGH
...
```

3. 浏览器会自动打开 `http://localhost:8080`（加 `-no-browser` 可禁用）。首次进入是**初始化页**：输入窗口里的一次性初始化码，设置管理员密码（至少 8 位，输入两次）→ 自动登录。**初始化完成后初始化码立即失效，且不再显示**（如果想重新初始化，只能删除 `data/androidhelp.db` 后重启）。
4. 登录后在左下角「**设置**」页查看 / 复制「**设备接入 Token**」。
5. 手机端（AndroidHelp 客户端）接入：
   - 安装并打开 AndroidHelp App；
   - 「权限」页：完成 Root 授权，或启动 Shizuku 后点「请求授权」；需要远程投屏时点「授权投屏」并允许系统录屏弹窗（Android 14+ 每次授权只能投屏一次，停止后需要重新授权）；
   - 「设置」页填写**服务器地址**与**设备 Token**（见 §3）；
   - 回到首页点「连接」。连接成功后控制台左侧设备列表出现这台设备（在线）。
6. 关闭服务端：在窗口按 `Ctrl+C`，会安全关闭监听、断开连接并关闭数据库。

### 1.2 启动参数

| 参数 | 说明 |
|---|---|
| `-config <path>` | 指定配置文件路径（默认：exe 同目录 `config.json`；exe 所在目录不可写时为 `%LOCALAPPDATA%\AndroidHelpServer\config.json`） |
| `-port <port>` | 覆盖配置中的监听端口（保留原监听主机），例如 `AndroidHelpServer.exe -port 8081` |
| `-no-browser` | 启动后不自动打开浏览器 |
| `-version` | 打印版本号并退出 |

- 端口被占用时，窗口会打印中文报错与解决办法（换 `-port` 或改配置 `listenAddr`）并退出。
- 数据目录解析顺序：配置里的 `dataDir`（非空且可写）→ exe 同目录 `data/` → `%LOCALAPPDATA%\AndroidHelpServer\`。
- 开机自启：本程序不注册 Windows 服务；可用「任务计划程序」创建「登录时」触发的任务运行 `AndroidHelpServer.exe -no-browser`（或带 `-config`）。

---

## 2. 环境要求与构建

- **Go 1.23 或更高版本**（`go.mod` 声明 `go 1.23.0`；本工程在 Go 1.23.0 上编译通过）。运行 exe 不需要安装 Go。
- 目标平台：Windows 10 / 11 x64。控制台浏览器：桌面版 Chrome / Edge（WebCodecs `VideoDecoder` 需要 Chrome/Edge 94+，建议最新版）。

### 2.1 Windows 上构建

双击 `build.bat`（或在 cmd / PowerShell 中执行）：

```bat
build.bat
```

脚本依次执行：检查 `go` → `go mod tidy` → `go build -trimpath -ldflags "-s -w" -o AndroidHelpServer.exe .`。
产物为单个 `AndroidHelpServer.exe`（约 11 MB），无任何 DLL / 运行库依赖。

手动命令（PowerShell）：

```powershell
$env:CGO_ENABLED = "0"
go mod tidy
go build -trimpath -ldflags "-s -w" -o AndroidHelpServer.exe .
```

### 2.2 Linux / macOS 交叉编译 Windows exe

`modernc.org/sqlite` 是纯 Go 驱动，**不需要 cgo / MinGW**：

```bash
CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o AndroidHelpServer.exe .
```

（在 Linux 上想本地调试运行服务端：`CGO_ENABLED=0 go build -o ahserver . && ./ahserver -no-browser`。）

### 2.3 前端第三方库（xterm.js）说明

前端不使用任何 npm 构建框架（原生 JS ES Modules + CSS），只有 xterm.js 及其 FitAddon 被本地化放到 `web/vendor/`，由 `go:embed` 打进 exe：

| 文件 | 来源包与版本 | 包内路径 |
|---|---|---|
| `web/vendor/xterm.js` | `@xterm/xterm@5.5.0` | `node_modules/@xterm/xterm/lib/xterm.js` |
| `web/vendor/xterm.css` | `@xterm/xterm@5.5.0` | `node_modules/@xterm/xterm/css/xterm.css` |
| `web/vendor/addon-fit.js` | `@xterm/addon-fit@0.10.0` | `node_modules/@xterm/addon-fit/lib/addon-fit.js` |

重新获取方法：

```bash
npm install @xterm/xterm@5.5.0 @xterm/addon-fit@0.10.0
cp node_modules/@xterm/xterm/lib/xterm.js web/vendor/xterm.js
cp node_modules/@xterm/xterm/css/xterm.css web/vendor/xterm.css
cp node_modules/@xterm/addon-fit/lib/addon-fit.js web/vendor/addon-fit.js
```

工程已包含上述 3 个文件，直接 `go build` 即可，无需 Node 环境。

### 2.4 目录结构

```
AndroidHelpServer/
├─ main.go                  入口：flag、配置加载、启动 HTTP(S) 服务、启动横幅、自动打开浏览器、优雅退出
├─ console_windows.go       Windows 控制台 UTF-8 代码页（保证中文横幅正常显示）
├─ go.mod / go.sum
├─ build.bat                一键编译 AndroidHelpServer.exe
├─ config.example.json      配置示例
├─ internal/
│  ├─ config/               配置加载/默认值、数据目录解析、本机局域网地址计算
│  ├─ store/                SQLite：kv 设置、会话、设备历史、操作日志
│  ├─ auth/                 管理员密码（bcrypt）、初始化码、会话、登录限速
│  ├─ proto/                与 docs/PROTOCOL.md 一一对应的信封/payload 结构体、错误码、二进制帧编解码
│  ├─ hub/                  设备连接注册表、控制台连接、请求/响应配对、终端/投屏/文件传输状态机、路由
│  └─ api/                  HTTP 处理器、控制台 WebSocket、设备 WebSocket、文件上传下载/APK 安装端点、静态资源
├─ web/                     内嵌前端（go:embed）
│  ├─ embed.go
│  ├─ index.html
│  ├─ css/app.css
│  ├─ js/{app,api,ws,ui,terminal,screen,files,apps,status,settings,logs}.js
│  └─ vendor/               xterm.js 5.5.0 + addon-fit 0.10.0（本地文件，无外链）
├─ docs/PROTOCOL.md         客户端协议文档（原样拷贝，不修改）
├─ tools/mock_device.py     最小模拟设备（Python + websockets，联调用）
└─ README.md
```

---

## 3. 客户端接入说明

- 手机 App「设置 → 服务器地址」支持完整 URL（`wss://host:port/path`、`ws://...`）或只填 `host:port`（自动补全为 `wss://host:port/`，根路径 `/`）。
- **本服务端的设备 WebSocket 端点是根路径 `/`，默认连接地址为 `ws://127.0.0.1:8080/`**（监听端口改动时地址端口随之变化；启用 TLS 时为 `wss://127.0.0.1:<端口>/`）：
  - 根路径 `/` 同时是控制台首页：带 `Upgrade: websocket` 头的请求按设备接入处理（校验 `Authorization: Bearer <token>` 后升级），普通浏览器访问 `/` 仍返回控制台页面；
  - 明文直连：`ws://127.0.0.1:8080/`（手机 App 的「**允许明文 ws**」默认已开启，一般无需改动；如手动关闭过，需在设置里重新打开）；
  - 公网经 frp HTTPS：`wss://你的域名/`（不需要打开明文 ws 开关）；
  - 兼容别名：`/ws` 仅保留用于兼容旧版已安装的 Android 客户端（旧版会把仅含 `/` 的地址自动补全为 `/ws`）；新版客户端默认已改为根路径 `/`，控制台与文档不再显示该地址。
- **设备 Token**：控制台「设置」页可查看 / 复制 / 重新生成。手机端把 Token 填到 App「设置」的 Token 一栏；客户端连接时放在请求头 `Authorization: Bearer <token>`（不进入 URL）。凭证错误时服务端在 WebSocket 升级阶段返回 HTTP **401**，客户端提示「鉴权失败」并停止自动重连。
- **重新生成设备 Token**：旧 Token 立即失效，**当前所有在线设备会被立即断开**；需要在每台手机 App 里更新 Token 并重新点「连接」。
- **设备 ID 派生规则**（协议 `hello` 未携带 deviceId，属服务端实现细节）：`dev-` + `sha256(manufacturer + "\0" + model + "\0" + deviceName + "\0" + kernelVersion)` 的前 12 位十六进制。同一台手机（信息不变）重连会识别为同一设备并替换旧连接；如果在手机 App 里修改了「设备名」，会生成一条新的设备记录，旧记录保留为离线历史。
- 设备列表与设备记录中保存：名称、型号、厂商/品牌、Android 版本、SDK、权限模式（root / shizuku / none）、权限说明、App 版本、屏幕分辨率/DPI/旋转、内核版本、能力、语言、远端地址、连接时间、最后在线时间、最近一次状态快照（内存）。
- 心跳：服务端在 `hello.ack` 中下发 `heartbeatIntervalMs`（默认 20000，来自配置 `heartbeatIntervalSec`）；服务端对客户端 `ping` 立即回 `pong`；服务端每 15 秒发 WebSocket Ping 帧并在 60 秒无任何数据时判定离线。离线时会清理该设备的终端会话、投屏会话与进行中的文件/安装任务，并通知所有控制台。

---

## 4. 使用说明（Web 控制台）

> 浏览器要求：桌面版 Chrome / Edge（投屏解码依赖 WebCodecs `VideoDecoder`，不支持时会提示换浏览器）。界面为简体中文；时间按浏览器本地时区显示；文件大小自动 B/KB/MB/GB；当前设备与标签页在 URL hash 中（如 `#/device/dev-xxxx/files`），刷新可恢复。

1. **初始化 / 登录页**：未初始化时输入初始化码 + 两次密码；已初始化时输入密码登录。连续失败 5 次后按来源 IP 锁定（60s 起，随失败次数翻倍至最多 15 分钟），按钮显示剩余等待秒数。
2. **左侧设备列表**：每台设备显示名称、型号/Android 版本、在线/离线、权限徽标（Root 绿 / Shizuku 蓝 / 未授权 橙）、权限说明或最后在线时间；点击进入设备详情。顶部橙色横幅在控制台 WebSocket 断线时提示「正在自动重连」。
3. **设备详情页标签**：
   - **终端**：xterm.js 多标签（「+ 新建终端」/标签关闭按钮）；输入实时发送（`0x10 TERMINAL_INPUT`），输出按字节流写入（`0x11`）；容器尺寸变化自动 `fit()` 并发送 `terminal.resize`；Ctrl+C / Ctrl+D 等控制字符原样发送；会话结束（`terminal.exit`）、控制台断线会在终端内用彩色文字明确提示。切换标签页时终端会话保持运行；离开设备详情页时自动关闭会话。
   - **屏幕 / 操控**：
     - 选择画质（720p / 1080p / 原画）、码率（2/4/8 Mbps）、帧率（15/30/60 fps）→「开始投屏」（`screen.start`）、「停止投屏」（`screen.stop`）、「请求关键帧」（`screen.keyframe`）、「全屏」；
     - 自动订阅（`screen.subscribe`）：收到 `0x02` SPS/PPS 后由 WebCodecs `VideoDecoder`（Annex-B 模式）解码 `0x01` 帧并绘制到 canvas；解析 SPS 生成 `avc1.PPCCLL` codec 字符串；关键帧前自动附加缓存 SPS/PPS；解码队列积压时丢弃非关键帧降载；`screen.config`（旋转/分辨率变化）后重建解码器并等待新配置与关键帧；`screen.stopped` 按原因（requested / user / error / disconnected）提示；
     - 若手机未授权投屏（`E_SCREEN_PERMISSION_REQUIRED`）会弹出明确的重新授权指引；
     - **鼠标**：左键点击 = 点击（down→up）；按住拖动 = 连续 `input.touch`（down → move 节流 45ms 合并 → up）；滚轮 = 上下滑动（`input.swipe`，260ms 节流）；右键 = 返回（`input.key back`）；坐标按画面 canvas 实际显示区域换算为 0~1 归一化坐标；
     - **快捷键工具栏**：返回 / Home / 多任务 / 电源 / 音量+ / 音量− / 休眠 / 唤醒；
     - **文本输入**：输入框 + 发送（仅 ASCII 可见字符 0x20~0x7E，前端预校验，设备返回 `E_UNSUPPORTED_TEXT` 会 toast 提示）；勾选「键盘直接操控」后点击画面获取焦点即可直接打字（90ms 合并为 `input.text`），Enter/Backspace/Delete/Esc/Tab/方向键/Home 映射为 `input.key`，Ctrl/Alt/Meta 组合键保留给浏览器；
     - 状态显示：状态徽标（推流中/未推流）、分辨率·旋转·码率·帧率、已接收帧数与最新帧时间；`input.error` 事件以 toast 提示（2.5 秒内相同错误不重复）。
   - **文件**：路径面包屑 + 「↑ 上级」/「刷新」/「新建文件夹」；表格列：名称 / 大小 / 修改时间 / 权限 / 操作；
     - 下载：点击「下载」先发 `file.stat` 校验，再由浏览器直接请求 `/api/devices/{id}/files/download?path=...`（服务端流式转发，`Content-Length` + `Content-Disposition: attachment; filename*=UTF-8''...`，中文文件名正确编码）；
     - 上传：可选择多个文件，`XMLHttpRequest` 流式上传到 `/api/devices/{id}/files/upload`，显示已传/总大小、百分比、进度条与「取消」按钮；数据发完但设备还在校验/落盘时会提示等待；取消/刷新离开会触发服务端向设备发送 `file.upload.cancel`（删除 `.ahpart` 临时文件）；
     - 新建文件夹（`file.mkdir`）、重命名（`file.rename`）、删除（确认弹窗；删除目录时可勾选「递归删除目录及其内容」，非空目录未勾选会收到 `E_NOT_EMPTY` 提示）；
     - 传输任务列表：本页上传任务（浏览器端进度 + 取消）与服务端任务表（`transfer` 事件实时更新，含下载/上传/安装的方向、路径、大小、进度、状态、错误）。
   - **应用**：搜索框（名称/包名）、「包含系统应用」开关、「刷新」、「安装 APK…」；表格列：应用 / 包名 / 版本 / 系统或第三方 / 已启用或已停用 / 操作（启动、强行停止、停用或启用、卸载；强行停止/停用/卸载有确认弹窗；操作中按钮禁用防重复；失败展示设备返回的 `message`/`output`）；
     - 安装 APK：选择本地 `.apk` → XHR 上传到 `/api/devices/{id}/apps/install?fileName=...` → 显示上传进度/「正在设备上执行 pm install（最长约 180 秒）」/安装成功或失败原因（`pm install` 原始输出）/取消按钮；同一设备同时只允许 1 个安装任务（否则 `E_BUSY`）。
   - **状态**：设备信息卡（全部 hello 字段 + 连接来源/时间）；实时指标卡片：电量（百分比/充电/供电方式/温度/电压/健康）、CPU（使用率/核心数/负载）、内存（百分比进度条/已用/可用/总计）、存储（/data）、网络（连接/类型/IPv4/IPv6）、屏幕（亮灭/锁屏/旋转/分辨率）、运行信息（开机时长等）；两张手写 canvas 迷你折线图（CPU 与内存最近 60 次上报，0~100% 刻度网格、渐变填充、最新值标注）；数据来自 `device.status` 事件，超过 12 秒未更新时自动发 `device.status.get` 补拉。
4. **设置页**：修改管理员密码（bcrypt 存储；修改后其它会话立即失效，当前会话保持登录）；设备接入 Token（显示/隐藏、复制、重新生成带确认弹窗）；控制台登录会话有效期（1~30 天）；客户端接入说明（本机/局域网 ws 地址、wss 说明、Token 填法、权限与投屏授权步骤）；关于（版本、协议版本、监听地址、TLS、信任代理、数据目录、配置文件路径）。
5. **操作日志页**：时间 / 操作 / 设备 / 结果 / 详情；按设备、类型筛选；刷新按钮；新日志通过 WebSocket `log` 事件实时刷新（600ms 防抖）；最多显示最近 300 条。

### 4.1 控制台内部协议（浏览器 WebSocket，非设备协议）

控制台 WebSocket 端点：`GET /api/console/ws`（必须已登录的会话 cookie；校验 `Origin` 与 `Host` 一致，防跨站 WebSocket 劫持；服务端上限 64 个并发控制台连接）。应用层每 25 秒由浏览器发 `{"op":"ping"}`，服务端回 `{"event":"pong"}`。

**浏览器 → 服务端**

```json
{"op":"req","rid":"c-1","deviceId":"dev-xxxx","type":"file.list","payload":{"path":"/sdcard"},"timeoutMs":30000}
{"op":"term.input","deviceId":"dev-xxxx","sessionId":1,"data":"<base64 原始字节>"}
{"op":"watch","deviceId":"dev-xxxx"}            // 订阅该设备的终端输出/状态/传输/投屏事件（同一时刻一个设备）
{"op":"unwatch"}
{"op":"screen.subscribe","deviceId":"dev-xxxx"} // 订阅投屏二进制画面（只发给订阅者；订阅时立即补发缓存的 SPS/PPS + 关键帧并触发一次 screen.keyframe）
{"op":"screen.unsubscribe","deviceId":"dev-xxxx"}
{"op":"ping"}
```

`op:"req"` 的 `type` 只允许白名单（`internal/hub/console.go: consoleRequestTimeouts`）：`terminal.open/resize/close`、`screen.start/stop/keyframe`、`input.touch/tap/swipe/text/key`、`file.list/stat/mkdir/rename/delete`、`app.list/launch/forceStop/uninstall/setEnabled`、`device.info.get`、`device.status.get`。`timeoutMs` 可覆盖默认超时（服务端夹取 1~300 秒，客户端等待 `timeoutMs+8s`）。

**服务端 → 浏览器（JSON 文本事件）**

| event | 说明 |
|---|---|
| `hello` | 连接建立：`{serverVersion, protocolVersion}` |
| `devices` | 初始设备列表（`devices: DeviceSummary[]`） |
| `device` | 设备上线 / 信息更新（`device: DeviceSummary`），广播给所有控制台 |
| `device.offline` | 设备离线（`deviceId, device`），广播给所有控制台 |
| `watch` | `watch` 的应答快照：`{deviceId, device, screenState, status, statusAt, transfers}` |
| `resp` | `op:"req"` 的响应：`{rid, ok:true, payload?}` 或 `{rid, ok:false, error:{code,message}}`；设备离线立即返回 `E_DEVICE_OFFLINE`，超时 `E_TIMEOUT` |
| `term.output` | `{deviceId, sessionId, data(base64)}`，转发给 watch 该设备的控制台 |
| `term.exit` | `{deviceId, sessionId, exitCode, signal, reason?}` |
| `status` | `{deviceId, status, statusAt}`（设备周期上报） |
| `screen.state` | `{deviceId, state:{running,streamId,width,height,bitRate,frameRate,rotation,codec,subscribers}}` |
| `screen.config` | `{deviceId, streamId, width, height, rotation, bitRate, frameRate}`（旋转/分辨率变化） |
| `screen.stopped` | `{deviceId, streamId, reason, message}` |
| `input.error` | `{deviceId, action, code, message}` |
| `transfer` | `{deviceId, transfer:{id,direction,path,total,transferred,status,error,startedAt,updatedAt}}` |
| `log` | `{log: OpLog}` 新操作日志实时推送 |

**服务端 → 浏览器（二进制投屏包，`ws.binaryType="arraybuffer"`，大端序）**

```
kind=1 配置帧: [1 u8][streamId u32][len u32][SPS/PPS bytes]
kind=2 视频帧: [2 u8][streamId u32][flags u8][ptsUs i64][len u32][H.264 Annex-B AU bytes]
```

**HTTP API 一览**（除 `/api/status`、`/api/init`、`/api/login` 外都需要会话 cookie；所有 `POST` 都要求 `X-Requested-With: AndroidHelpConsole` 防 CSRF，且带 `Origin` 时要求与 Host 一致）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/status` | `{initialized, version, protocolVersion, tlsEnabled, serverTime}` |
| POST | `/api/init` | `{initCode, password}` → 设置管理员密码并自动登录（下发会话 cookie） |
| POST | `/api/login` | `{password}` → 登录；限速时 429 + `retryAfterSeconds` |
| POST | `/api/logout` | 退出登录并作废会话 |
| GET | `/api/me` | 当前会话信息 |
| GET | `/api/info` | 版本、监听地址、本机/局域网控制台与设备接入地址等 |
| GET | `/api/devices` / `/api/devices/{id}` | 设备列表 / 单个设备摘要（含 terminals、screenState、transfers、最近 status） |
| GET | `/api/devices/{id}/transfers` | 传输任务列表（最近 100 条，新→旧） |
| GET | `/api/devices/{id}/files/download?path=&offset=` | 流式下载（`Content-Length`、`Content-Disposition: attachment; filename*=UTF-8''...`） |
| POST | `/api/devices/{id}/files/upload?path=&offset=&overwrite=&sha256=` | 流式上传（必须带 `Content-Length`；成功返回 `{ok:true, transferId, path, size, sha256}`） |
| POST | `/api/devices/{id}/apps/install?fileName=` | 流式上传 APK 并安装（返回 `{ok:true, installId, success, message, packageName}`） |
| GET | `/api/logs?limit=&deviceId=&action=` | 操作日志（`limit` 最大 1000，默认 200） |
| GET | `/api/settings` | 设备 Token、会话时长、接入地址、数据目录等 |
| POST | `/api/settings/password` | `{oldPassword, newPassword}`（至少 8 位；其它会话失效） |
| POST | `/api/settings/session-ttl` | `{days}` 1~30（对新登录会话生效） |
| POST | `/api/settings/device-token/regenerate` | 重新生成设备 Token 并断开所有在线设备（返回 `{deviceToken, disconnected}`） |
| GET | `/api/console/ws` | 控制台 WebSocket |
| GET | `/`（带 `Upgrade: websocket`） | **设备** WebSocket（请求头 `Authorization: Bearer <token>`；无 Upgrade 头时返回控制台首页） |
| GET | `/ws` | 设备 WebSocket 兼容别名（仅兼容旧版客户端，不再对外展示） |

统一错误响应：`{"ok":false,"error":{"code":"E_...","message":"..."}}`；HTTP 状态码按错误类型映射（401 未登录、403 CSRF/权限、404 不存在、429 限流/传输过多、503 设备离线、504 设备超时、502 设备侧错误等）。

---

## 5. frp 转发配置与公网安全提示

服务端默认监听 `0.0.0.0:8080`；如果只想让本机 frpc 转发，把 `listenAddr` 改成 `127.0.0.1:8080` 更安全。frp 官方文档：<https://github.com/fatedier/frp>（以下为 frp v0.52+ 的 `frpc.toml` 写法，字段含义以所用 frp 版本为准）。

### 5.1 方案 A（推荐）：frp HTTPS 代理（TLS 由 frp 服务端 / 前置反代终结）

`frpc.toml`：

```toml
serverAddr = "frp.example.com"
serverPort = 7000
auth.method = "token"
auth.token = "请替换为强随机字符串"
transport.useEncryption = true
transport.useCompression = false          # 视频/APK 已压缩，不要再开压缩

[[proxies]]
name = "androidhelp-web"
type = "https"
customDomains = ["ah.example.com"]
localIP = "127.0.0.1"
localPort = 8080
```

- frps 侧需要为该域名提供 HTTPS 入口（frps 的 `vhostHTTPSPort = 443` + 证书配置，或用 nginx / Caddy 终结 TLS 后反代到 frps 或直接反代 `127.0.0.1:8080`，反代时保留 `Host` 头并传递 WebSocket Upgrade 与 `X-Forwarded-For`/`X-Forwarded-Proto`）。
- 浏览器访问 `https://ah.example.com`；手机 App 填 `wss://ah.example.com/`（**不需要**打开「允许明文 ws」）。
- 若反代改写了 Host，可在 `config.json` 打开 `"trustProxy": true`，服务端会用 `X-Forwarded-For` 做登录限速/日志来源、`X-Forwarded-Proto` 判定 Secure cookie、`X-Forwarded-Host` 参与 Origin 校验。**不在反向代理后面时不要打开**（默认 `false`，不盲信请求头）。

### 5.2 方案 B：frp HTTP 代理（frp 侧提供 HTTPS）

```toml
[[proxies]]
name = "androidhelp-http"
type = "http"
customDomains = ["ah.example.com"]
locations = ["/"]
localIP = "127.0.0.1"
localPort = 8080
```

- 同样支持 WebSocket Upgrade（`/`（设备接入）与 `/api/console/ws`）。公网务必配合 frps 的 HTTPS 入口（`vhostHTTPSPort` 或前置反代），不要用明文 HTTP 暴露登录页与 Token。

### 5.3 方案 C：frp TCP 转发（不依赖域名）

```toml
[[proxies]]
name = "androidhelp-tcp"
type = "tcp"
localIP = "127.0.0.1"
localPort = 8080
remotePort = 18080
```

- 若服务端保持 HTTP（方案 C 明文）：手机填 `ws://frp.example.com:18080/` 且要打开明文 ws 开关，**仅建议内网或临时调试**；公网明文会暴露密码与 Token。
- 更好的做法：在 `config.json` 配置 `tlsCertFile` / `tlsKeyFile`（PEM，证书需包含访问域名），并把 `listenAddr` 改为 `0.0.0.0:8443`，然后 frpc TCP 转发本机 8443 → 公网 8443；手机与控制台都走 `wss://` / `https://`（`wss://frp.example.com:8443/`）。自签证书需在浏览器端手动信任（手机 OkHttp 不信任自签，建议用正规证书）。

### 5.4 frp / 反代兼容注意事项

- **WebSocket**：`/`（设备接入）与 `/api/console/ws` 走标准 HTTP/1.1 Upgrade；上面三种方案 frp 均透传 Upgrade，无需额外配置。应用层已有心跳（控制台 25s ping；设备 20s ping + 服务端 15s WS Ping），不要在反代上设过短的 idle timeout（建议 ≥ 300s 或不设）。
- **大文件上传/下载不被超时打断**：服务端 `http.Server` **未设置 ReadTimeout / WriteTimeout**（只有 `ReadHeaderTimeout=15s`、`IdleTimeout=120s`），上传/下载/WS 长连接不会因服务端超时中断；同时建议在 nginx 等反代上对 `/api/devices/` 放宽 `client_max_body_size`、`proxy_read_timeout`、`proxy_send_timeout`、`proxy_request_buffering off`（如果使用反代）。
- 服务端不假设能拿到公网 IP、真实客户端 IP 或由自己终结 TLS；`trustProxy` 默认关闭。

### 5.5 公网部署安全提示（请务必阅读）

1. **必须使用强密码**（≥ 12 位随机混合，不使用常见密码）；登录限速只是缓解暴力破解，不是强认证。
2. **公网必须走 HTTPS**：优先 frp 的 HTTPS 类型或 nginx/Caddy 反代终结 TLS，或启用本服务内置 TLS；**不要**把明文 HTTP 直接暴露到公网（密码、会话 cookie、设备 Token、投屏与文件内容都是明文）。
3. **设备 Token 等同手机控制权**：不要发到公开群聊、截图外传或提交到代码仓库；怀疑泄露立即在「设置」页重新生成。
4. **frps 的 dashboard / webServer 管理口不要暴露到公网**（或改为仅本机监听 + 强鉴权）；`auth.token` 使用强随机值；不需要的 proxy 不要开放。
5. 不要把 `data/` 目录（`androidhelp.db` 含密码哈希、会话、设备 Token、操作日志）放到网站目录或共享目录；定期离线备份即可（备份文件同样敏感）。
6. 控制台默认 64 个并发连接、单次上传上限由 `maxUploadMB` 控制（默认 4096 MB）；如暴露公网可适当调小。
7. 首次初始化前不要把服务端直接暴露公网且长时间不初始化（初始化码只打印在本机窗口里，但仍然建议尽快完成初始化）。
8. 建议限制访问来源（frp 插件 / 防火墙白名单 / 反代 IP 白名单）；发现异常及时修改密码（改密码会使其它会话失效）并重新生成设备 Token。

---

## 6. 配置与数据目录

### 6.1 `config.json` 字段

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `listenAddr` | string | `"0.0.0.0:8080"` | HTTP(S) 监听地址；改为 `127.0.0.1:8080` 只允许本机 frpc/反代访问 |
| `dataDir` | string | `""` | 数据目录；留空自动（exe 同目录 `data/` → 不可写回退 `%LOCALAPPDATA%\AndroidHelpServer`）；相对路径相对 exe 目录 |
| `sessionTtlDays` | int | `7` | 控制台登录会话有效期（天，1~30）；也可在控制台设置页修改（以数据库保存值为准） |
| `autoOpenBrowser` | bool | `true` | 启动后自动打开默认浏览器；`-no-browser` 可临时禁用 |
| `tlsCertFile` / `tlsKeyFile` | string | `""` | 都填写则启用内置 HTTPS（PEM 证书/私钥）；不填为 HTTP |
| `trustProxy` | bool | `false` | 是否信任 `X-Forwarded-For` / `X-Forwarded-Proto` / `X-Forwarded-Host`（仅在反向代理后面时打开） |
| `heartbeatIntervalSec` | int | `20` | `hello.ack.heartbeatIntervalMs` 下发的建议心跳间隔（5~120 秒） |
| `maxUploadMB` | int | `4096` | 单次上传（文件/APK）最大大小（MB），1~65536 |

首次运行会以当前默认值生成 `config.json`（文件权限 0600）。示例见 `config.example.json`。

### 6.2 数据目录内容

- `androidhelp.db`（SQLite，WAL 模式，同目录可能有 `-wal`/`-shm` 文件）：
  - `kv`：管理员密码 bcrypt 哈希、初始化时间、设备接入 Token、会话时长设置；
  - `sessions`：控制台会话（id 为 32 字节随机数的 base64url、过期时间、来源 IP、最近活跃）；
  - `devices`：设备历史记录（最近一次 hello 的设备信息 JSON、远端地址、连接时间、最后在线时间）；
  - `op_logs`：操作日志（时间、操作、设备 id/名称、结果、详情），保留 180 天（每 6 小时清理一次，启动时也清理）；最多 1000 条查询。
- 数据库使用纯 Go 驱动 `modernc.org/sqlite`；`database/sql` 单连接串行访问 + `busy_timeout(5000)`，写入并发安全。

### 6.3 操作日志记录范围

登录成功/失败（含来源 IP）、初始化成功/失败、退出登录、修改密码、修改会话时长、重新生成设备 Token、设备上线/离线、终端打开/关闭/退出、投屏开始/停止/配置变化/结束、文件上传/下载（开始、成功、失败、取消）、新建文件夹/重命名/删除、打开终端/关闭终端、应用启动/强停/卸载/启停、APK 安装（开始、成功、失败）、远程按键（仅 sleep/wakeup/power）。

---

## 7. mock 设备脚本（无真机联调）

`tools/mock_device.py` 是按 `docs/PROTOCOL.md` 实现的最小模拟被控端（Python 3.9+，依赖 `websockets >= 13`）：

```bash
pip install "websockets>=13"
python tools/mock_device.py --url ws://127.0.0.1:8080/ --token <控制台「设置」页里的设备接入 Token> --name "Mock Pixel 8"
```

- 支持参数：`--url`、`--token`、`--name`、`--model`、`--manufacturer`、`--brand`、`--android`、`--sdk`、`--privilege root|shizuku|none`、`--screen-fps`、`--status-interval`、`--chunk-delay`、`--no-screen`（模拟未授权投屏）、`--send-ping`（设备侧主动 ping 测服务端 pong）。
- 已实现行为：`hello` 握手、回应 `ping`、`device.info.get`、`device.status.get` 与周期 `device.status` 上报；终端（`terminal.open` 后输出 `mock-sh# ` 提示符，输入原样回显，Ctrl+C 回显 `^C`，`exit` 结束会话并发送 `terminal.exit`；`terminal.resize`/`terminal.close`）；投屏（`screen.start` 后发送伪造的 SPS/PPS 与 H.264 帧，`screen.keyframe`、`screen.stop` → `screen.stopped`）；输入（`input.touch/tap/swipe/text/key`，`input.text` 校验 ASCII）；文件（内存假文件系统：`/sdcard`、`/sdcard/Download`、`a.txt`、`big.bin`(2MiB)、`中文名称.txt` 等；`file.list/stat/mkdir/rename/delete/download/upload` 全流程，含分块、进度、取消、sha256 校验、断点续传 `.ahpart`）；应用（假列表、`app.list/launch/forceStop/uninstall/setEnabled`、`app.install.*` 流式安装成功返回 `Success`）。
- **说明**：mock 设备投屏帧的数据是随机字节（仅用于验证协议路由、订阅、控制台界面状态），浏览器 WebCodecs 真正解码时会报解码/配置错误，这是**正常现象**；真实手机客户端输出的是 Android MediaCodec 编码的 H.264 码流。
- 退出码：`3` 表示鉴权失败（HTTP 401/403，Token 不对）；连接断开后会每 2 秒自动重连。

---

## 8. `docs/PROTOCOL.md` 消息 → 服务端处理逻辑 / 代码位置 对照表

为便于核对，下面按 `docs/PROTOCOL.md` 逐条列出协议消息/帧在服务端的处理与代码位置（文件均在 `internal/` 下）。

### 8.1 传输与鉴权 / 信封 / 二进制帧

| 协议项 | 服务端处理 | 代码位置 |
|---|---|---|
| 设备 WebSocket 端点 `/`（带 `Upgrade: websocket`）+ `Authorization: Bearer <token>`（401/403 在升级阶段返回） | 读取请求头 Token → 常量时间比较 → 不匹配返回 HTTP 401 JSON `E_AUTH_FAILED` → 匹配则升级 WebSocket；无 Upgrade 头的 `GET /` 返回控制台首页 | `api/transfer_handlers.go: handleDeviceWS`、`api/server.go: handleDeviceWSOrConsole`（路由 `GET /{$}`；`/ws` 为兼容别名）、`auth/auth.go: CheckDeviceToken` |
| 文本帧上限 2 MiB / 二进制帧上限 1 MiB（含 12 字节头） | 超限文本/二进制帧丢弃并记日志不断线；WebSocket `SetReadLimit(2MiB)` | `hub/device_conn.go: readLoop`、`hub/device_conn.go: handleText/handleBinary` |
| 信封 `version/id/type/reqId/ts/ok/payload/error` | 结构体 + 请求/响应/事件/hello.ack 构造器；响应按 `reqId` 配对 | `proto/proto.go` |
| 二进制帧 12 字节大端头 `>BBHII`（type/flags/reserved/channelId/payloadLen） | 编解码/校验长度；常量定义 0x01/0x02/0x10/0x11/0x20/0x21/0x22、flags bit0 | `proto/proto.go: Frame/DecodeFrame/Encode/EncodeOffsetFrame` |
| 错误码全集 `E_*` | 常量定义 + 设备错误 → HTTP 状态码映射（400/403/404/429/502/503/504） | `proto/proto.go` 常量、`hub/hub.go: errFromProto`、`api/server.go` |

### 8.2 握手与心跳

| 消息 | 方向/形态 | 服务端处理 | 代码位置 |
|---|---|---|---|
| `hello` | C→S 请求式 | 首条消息校验；解析/校验 `DeviceInfo`；`protocolVersion`/信封 version 不支持回 `hello.ack` `ok=false E_UNSUPPORTED_VERSION` 并断开；派生 deviceId；若同 id 已有连接则清理旧会话/投屏/任务并关闭旧连接；登记在线、写库 devices、广播 `device`、记录 `device.connect` | `hub/device_conn.go: handleHello` |
| `hello.ack` | S→C 响应 | `{serverVersion, sessionId, heartbeatIntervalMs, maxFileChunkSize?}`；失败用 `NewErrorResponse` | `hub/device_conn.go: sendHelloAck` |
| `ping` | C→S 请求 | 立即回 `{type:"pong", reqId:ping.id, ok:true, payload:{ts, serverTs}}` | `hub/device_conn.go: handlePing` |
| `pong` | S→C 响应 | 控制台 handler 透传；服务端对设备发来的 ping 请求同样回 pong 响应；设备对服务端请求的响应统一按 reqId 路由 | `hub/device_conn.go: routeResponse`、`hub/device_conn.go: handleText` |
| `device.info` | C→S 事件 | 更新设备信息、写库、广播 `device`（用于权限模式变化等） | `hub/device_conn.go: handleDeviceInfo` |
| `device.info.get` | S→C 请求 | 白名单透传到设备并回传响应 | `hub/console.go: handleRequest` |

### 8.3 设备状态

| 消息 | 方向/形态 | 服务端处理 | 代码位置 |
|---|---|---|---|
| `device.status` | C→S 事件 | 保存最近状态（原始 JSON + 时间戳），向 watch 该设备的控制台推 `{event:"status", deviceId, status}` | `hub/device_conn.go: handleDeviceStatus` |
| `device.status.get` | S→C 请求 | 白名单透传；状态页超过 12 秒未更新时自动补拉 | `hub/console.go: handleRequest` |

### 8.4 终端

| 消息/帧 | 方向/形态 | 服务端处理 | 代码位置 |
|---|---|---|---|
| `terminal.open` | S→C 请求 | 透传；响应成功时在设备读循环 hook 内**同步**登记会话表 `terminals[sessionId]`（记录 cols/rows/shell/createdAt），防止紧随其后的输出丢失 | `hub/console.go: handleRequest`、`hub/events.go: onTerminalOpenedHook` |
| `0x10 TERMINAL_INPUT` | S→C 二进制帧 | 浏览器 `{op:"term.input", data(base64)}` → 解码 → 以 `channelId=sessionId` 组帧发送设备 | `hub/console.go: handleTermInput`、`proto.Frame.Encode` |
| `0x11 TERMINAL_OUTPUT` | C→S 二进制帧 | `channelId=sessionId`，payload 原样 base64 后用 `{event:"term.output"}` 推给 watch 该设备的控制台 | `hub/device_conn.go: handleBinaryTerminalOutput` |
| `terminal.resize` | S→C 请求 | 白名单透传（控制台 FitAddon 尺寸变化时发送） | `hub/console.go: handleRequest` |
| `terminal.close` | S→C 请求 | 白名单透传，记录 `terminal.close` 日志（离开设备页/关闭标签时发送） | `hub/console.go: handleRequest / logConsoleRequest` |
| `terminal.exit` | C→S 事件 | 从会话表移除 → 向 watcher 推 `{event:"term.exit", sessionId, exitCode, signal}` → 记 `terminal.exit` 日志 | `hub/events.go: handleTerminalExit` |

### 8.5 投屏

| 消息/帧 | 方向/形态 | 服务端处理 | 代码位置 |
|---|---|---|---|
| `screen.start` | S→C 请求 | 透传；响应成功时 hook 同步创建 `ScreenState`（streamId、宽高、码率、帧率、旋转），向 watcher + 订阅者推 `screen.state`（`running:true`） | `hub/events.go: onScreenStartedHook` |
| `screen.stop` | S→C 请求 | 白名单透传；结束时由 `screen.stopped` 事件统一清理/广播/记日志 | `hub/console.go: handleRequest`、`hub/events.go: handleScreenStopped` |
| `screen.keyframe` | S→C 请求 | 白名单透传；新控制台订阅正在推流的设备时，服务端也会自动发一次（1 秒节流） | `hub/console.go: handleRequest`、`hub/console.go: handleScreenSubscribe` |
| `screen.config` | C→S 事件 | 更新 ScreenState 宽高/旋转/码率/帧率；作废旧 SPS/PPS 与关键帧缓存；向 watcher + 订阅者推 `screen.config` 与 `screen.state`；记 `screen.config` 日志 | `hub/events.go: handleScreenConfig` |
| `screen.stopped` | C→S 事件 | 清空 ScreenState（保留订阅关系）；推 `screen.stopped` 与 `screen.state(running:false)`；按 reason 记录 `screen.stop` 日志（成功/异常结束） | `hub/events.go: handleScreenStopped` |
| `0x02 SCREEN_CODEC_CONFIG` | C→S 二进制帧 | `channelId=streamId`；缓存 SPS/PPS、作废旧关键帧；只转发给 `screenSubs`（内部包 kind=1） | `hub/screen.go: handleScreenCodecConfig`、`hub/hub.go: encodeConsoleConfigPacket` |
| `0x01 SCREEN_FRAME` | C→S 二进制帧 | 解析 `ptsUs + AU`；`flags bit0` 为关键帧时缓存最近关键帧；**只发给订阅了该设备投屏的控制台**（内部包 kind=2）；无订阅者时不缓存非关键帧 | `hub/screen.go: handleScreenFrame`、`hub/hub.go: encodeConsoleFramePacket` |
| 投屏订阅 / 取消订阅 | 控制台内部 | `screen.subscribe` 加入 `screenSubs`；若正在推流，立即补发缓存 SPS/PPS 与关键帧并触发 `screen.keyframe`；`screen.unsubscribe` 移除 | `hub/console.go: handleScreenSubscribe / handleScreenUnsubscribe` |

### 8.6 输入注入

| 消息 | 方向/形态 | 服务端处理 | 代码位置 |
|---|---|---|---|
| `input.touch` | S→C 请求 | 白名单透传（超时 8s） | `hub/console.go: handleRequest` |
| `input.tap` / `input.swipe` / `input.text` | S→C 请求 | 白名单透传（`E_UNSUPPORTED_TEXT` 等设备错误原样回控制台） | `hub/console.go: handleRequest` |
| `input.key` | S→C 请求 | 白名单透传；`sleep`/`wakeup`/`power` 记 `input.key` 日志 | `hub/console.go: handleRequest / logConsoleRequest` |
| `input.error` | C→S 事件 | 推 `{event:"input.error"}` 给 watcher（前端 toast，2.5 秒去重） | `hub/events.go: handleInputError` |

### 8.7 文件传输

| 消息/帧 | 方向/形态 | 服务端处理 | 代码位置 |
|---|---|---|---|
| `file.list` / `file.stat` | S→C 请求 | 白名单透传 | `hub/console.go: handleRequest` |
| `file.mkdir` / `file.rename` / `file.delete` | S→C 请求 | 白名单透传 + 记录日志（成功/失败及错误信息） | `hub/console.go: handleRequest / logConsoleRequest` |
| `file.download.start` | S→C 请求 | HTTP 下载端点发起；设备读循环 hook 同步登记 `DownloadTask`（通道缓冲 32 块）与任务视图；校验返回的 `offset` 与请求一致；写 HTTP 响应头（`Content-Length`、`Content-Disposition` 支持中文 `filename*=UTF-8''`） | `hub/transfer.go: ServeDownload` |
| `0x20 FILE_DOWNLOAD_DATA` | C→S 二进制帧 | `channelId=transferId`；解析 `offset+data`；校验 offset 严格连续；写入任务通道；HTTP 处理器逐块 `Write + Flush` 流式给浏览器；浏览器过慢（5s 无法入队）或偏移不连续则失败并异步发 `file.download.cancel` | `hub/transfer.go: handleDownloadFrame / ServeDownload / notifyDownloadCancel` |
| `file.transfer.progress` | C→S 事件 | 更新任务视图的 transferred/total 并推 `{event:"transfer"}`（下载与上传方向） | `hub/transfer.go: handleTransferEvent` |
| `file.transfer.complete` | C→S 事件 | 下载方向：finalize 下载任务（记录 size/sha256），HTTP 处理器核对已写字节数后收尾（成功/失败日志）；上传方向以 `file.upload.complete` 响应为准 | `hub/transfer.go: handleTransferEvent`、`ServeDownload` |
| `file.transfer.failed` | C→S 事件 | 下载方向：finalize 失败；上传方向：置任务失败、移出活跃表、任务视图 failed、广播 `transfer`、记 `file.upload 失败` 日志 | `hub/transfer.go: handleTransferEvent / handleTransferFailedForUpload` |
| `file.download.cancel` | S→C 请求 | 浏览器断开/超时/出错时服务端异步发送；响应忽略；任务视图标为 cancelled | `hub/transfer.go: notifyDownloadCancel / finishDownload` |
| `file.upload.start` | S→C 请求 | HTTP 上传端点发起；校验 `Content-Length` 作为 size；hook 同步登记 `UploadTask` 与任务视图（`overwrite` / `offset` / `sha256` 透传） | `hub/transfer.go: HandleUpload` |
| `0x21 FILE_UPLOAD_DATA` | S→C 二进制帧 | 流式读取浏览器请求体（每次 16KiB~512KiB 分块），组 `offset+data` 帧发送设备；任务结束/浏览器断开时立即中止 | `hub/transfer.go: HandleUpload`、`proto.EncodeOffsetFrame` |
| `file.upload.complete` | S→C 请求 | 发送并等待设备校验/落盘（超时 60s + 1s/MB，上限 600s）；成功写 JSON `{ok:true, transferId, path, size, sha256}`；设备错误映射为 HTTP 错误（`E_CHECKSUM_MISMATCH`/`E_IO` 等） | `hub/transfer.go: HandleUpload` |
| `file.upload.cancel` | S→C 请求 | 浏览器中断/取消/超时/失败时异步发送 `{transferId, deleteTemp:true}` | `hub/transfer.go: finishUpload` |

### 8.8 应用管理

| 消息/帧 | 方向/形态 | 服务端处理 | 代码位置 |
|---|---|---|---|
| `app.list` | S→C 请求 | 白名单透传（超时 40s） | `hub/console.go: handleRequest` |
| `app.uninstall` / `app.forceStop` / `app.launch` / `app.setEnabled` | S→C 请求 | 白名单透传；读取 `AppOpResult`，`success=false` 时日志记失败；记录操作日志 | `hub/console.go: handleRequest / logConsoleRequest` |
| `app.install.start` | S→C 请求 | HTTP 安装端点发起；同设备已有安装任务直接返回 `E_BUSY`；hook 登记 `InstallTask` 与任务视图（direction=install） | `hub/transfer.go: HandleInstall` |
| `0x22 APP_INSTALL_DATA` | S→C 二进制帧 | 流式读取 APK 请求体组 `offset+data` 帧发送设备 | `hub/transfer.go: HandleInstall` |
| `app.install.progress` | C→S 事件 | 更新 `InstallTask.received` 与任务视图 transferred，推 `{event:"transfer"}` | `hub/events.go: handleInstallProgress` |
| `app.install.complete` | S→C 请求 | 发送并等待（240s，客户端 pm install 上限 180s）；响应 `{installId, success, message}` → 任务视图 completed/failed、日志 `app.install 成功/失败`、JSON 返回浏览器 | `hub/transfer.go: HandleInstall` |
| `app.install.cancel` | S→C 请求 | 浏览器中断/取消/失败时异步发送；任务视图 cancelled、清理 | `hub/transfer.go: finishInstall` |

---

## 9. 已知限制与假设

1. **协议版本**：仅支持 `version = 1` / `protocolVersion = 1`；其它版本回 `hello.ack` `E_UNSUPPORTED_VERSION`。
2. **设备 id**：协议 `hello` 没有 `deviceId` 字段，服务端按「厂商+型号+设备名+内核版本」哈希派生（见 §3）。在手机端修改设备名会被视为新设备；两台信息完全相同的手机（同型号同设备名同内核）会被识别为同一台设备（后连接者替换先连接者）——如遇到，请给设备设置不同的「设备名」。
3. **离线设备的终端/投屏**：设备断开即清理并通知控制台；控制台 WebSocket 自身断线重连后，旧终端标签会提示失效、投屏需要重新订阅（新开终端即可）。
4. **投屏解码**：依赖桌面 Chrome/Edge 的 WebCodecs H.264 解码（8-bit 4:2:0 的 baseline/main/high 常见档次）。如果真机 MediaCodec 输出 10-bit 或非标准 profile 导致 `VideoDecoder` 配置失败，页面会显示解码错误提示；这属于浏览器解码能力限制，服务端只做协议层转发不做转码。
5. **mock 设备投屏帧是伪造字节**，不能真实解码；仅用于协议与界面联调。
6. **终端输出转发**：设备二进制输出帧（单帧约 16 KiB）base64 后以 JSON 文本事件推给控制台，方便实现与调试；极端高吞吐（如 `cat` 大文件）下 xterm 渲染速度是瓶颈。服务端对慢控制台有队列上限（512 条，3 秒仍无法入队则断开该控制台连接），不影响设备。
7. **文件下载**：使用浏览器原生下载（无前端进度条；可在浏览器下载管理器查看）；服务端 API 支持 `offset` 断点续传参数，前端界面暂未提供断点续传 UI。浏览器中断或服务端写失败会取消设备侧传输。
8. **文件上传/APK 安装**：必须带 `Content-Length`（浏览器 XHR 自动带）；上传/安装请求体会流式转发，不会整体读入内存；上传进度为「浏览器→服务端」字节数，数据发完后仍需等待设备校验/落盘/`pm install`（界面有单独提示）。`finishUpload`/`finishInstall` 在取消时发送 cancel 请求（删除临时文件）；浏览器直接关闭标签页时连接断开 → 请求上下文取消 → 同样触发 cancel。
9. **并发**：文件传输并发上限由设备端控制（4 个，超出返回 `E_TOO_MANY_TRANSFERS`）；APK 安装每设备同时 1 个；控制台 WebSocket 上限 64 个连接。
10. **安全存储**：管理员密码用 bcrypt（DefaultCost）哈希；设备 Token 需在设置页展示/复制，因此以明文存在本地 SQLite 的 `kv` 表中——请保护好 `data/` 目录与备份文件。会话 cookie `HttpOnly` + `SameSite=Lax`，HTTPS 请求时自动加 `Secure`。
11. **CSRF**：所有 `POST` 接口要求自定义头 `X-Requested-With: AndroidHelpConsole`（跨站表单无法设置自定义头，跨站 fetch 会触发预检且服务端不返回 CORS 允许头），并校验 `Origin` 与 Host；配合 `SameSite=Lax` cookie。
12. **Windows 控制台编码**：`console_windows.go` 启动时把控制台代码页切到 UTF-8（65001）保证中文横幅正常显示；若在非 Windows 终端重定向输出，日志为 UTF-8 文本。
13. **未在真实 Windows 上双击运行验证**（本次开发环境为 Linux 云主机）：Windows 构建产物通过 `GOOS=windows GOARCH=amd64` 交叉编译验证；Winsock 监听、`rundll32 url.dll,FileProtocolHandler` 打开浏览器、控制台 UTF-8 代码页、`-port` 占用报错等 Windows 专属路径为代码级实现，未在真实 Windows 桌面实测。`build.bat` 亦未在真实 cmd 中执行（逻辑与手动命令一致）。
14. **未与真实 Android 客户端真机联调**（无真机）：所有协议行为用按 `docs/PROTOCOL.md` 编写的 `tools/mock_device.py` 做了服务端—控制台—mock 设备的端到端验证；真机首次联调若发现协议细节出入，以 `docs/PROTOCOL.md` 与实际日志为准，可对照 §8 的代码位置快速定位。
15. **TLS 证书**：内置 HTTPS 需要自备 PEM 证书（链 + 私钥），不提供自动申请 Let's Encrypt；Windows 上若 `tlsCertFile`/`tlsKeyFile` 指向相对路径，相对于进程工作目录（建议写绝对路径）。
16. **日志清理**：操作日志保留 180 天；单库未做大小上限（每条日志为文本摘要，量级很小）。
17. 不提供多管理员、权限分级、审计签名、设备分组等功能（提示词范围为单管理员 + 单设备 Token）。

---

## 10. 验收自查表

> 状态说明：✅ = 本次已实际运行验证；🟡 = 已实现并有协议级/界面级验证但仍需真机或真实 Windows 环境确认；每一项都注明验证依据（构建机环境为 Linux 云主机 + Go 1.23.0 + Chromium 无头浏览器）。

- [x] ✅ **`go build` 一次通过；生成单个 `AndroidHelpServer.exe`，无其他运行时依赖** —— `CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w"` 成功，产物 11,048,960 字节；`go vet ./...` 无告警；Linux 本机二进制 16,030,874 字节同样构建成功。`build.bat` 内容与手动命令一致（🟡 未在真实 Windows cmd 运行）。
- [x] ✅ **双击 exe 自动打开浏览器、控制台可访问；首次必须输入窗口里的初始化码才能设密码** —— 启动横幅、初始化码生成、未初始化时 `/api/status` `initialized:false`、错误初始化码 `E_BAD_INIT_CODE`、弱密码 `E_WEAK_PASSWORD`、正确初始化成功并自动登录、重复初始化 `E_ALREADY_INITIALIZED` 全部实测；初始化后初始化码清空（再次 `GET /api/status` 为已初始化）。自动打开浏览器（`rundll32`）与 Windows UTF-8 代码页为代码实现（🟡 Windows 实机待确认）。
- [x] ✅ **未登录访问任何 API / 控制台 WebSocket 均被拒绝；登录失败多次触发限速；改密码后旧会话失效** —— 未登录 `/api/devices` → 401；未登录 WS → 401 / `InvalidStatus`；缺少 CSRF 头 → 403 `E_CSRF`；连续 5 次错误密码 → 第 5 次起 429 `E_RATE_LIMITED`（`retryAfterSeconds:60`，锁定期间正确密码也 429）；修改密码后另一会话 `/api/devices` → 401、当前会话仍 200。
- [x] ✅ **模拟设备连上后，设备列表显示在线及权限模式；断开后变离线且会话被清理** —— mock 设备（Root 模式）上线后 `/api/devices` 显示在线、`privilegeMode=root`、型号/Android 版本等；设备异常断开（SIGKILL）后控制台立即收到 `term.exit(reason=device_disconnected)`、`screen.stopped(reason=disconnected)`，设备被标记离线、`terminals` 与 `screenState` 清空、记录 `device.disconnect` 日志；重新生成 Token 后在线设备被断开并提示鉴权失败。
- [x] ✅ **终端：xterm 可交互、多标签、resize 生效、Ctrl+C 生效** —— Playwright 无头 Chromium 实测：点「+ 新建终端」→ 出现 `mock-sh` 提示符 → 键盘输入 `echo hi` 回车 → 回显；新建第二个标签并切换；`terminal.resize` 请求成功（服务端日志确认设备收到 120x40）；`terminal.close` 后收到 `terminal.exit`。Ctrl+C 由 xterm `onData` 原样发送 `\x03`（协议链路已由 mock 设备实现 `^C` 回显，浏览器到服务端的原始字节通道与普通输入一致；🟡 真机交互待确认）。
- [x] 🟡 **屏幕：WebCodecs 解码显示实时画面；鼠标点击 / 拖动、键盘、工具栏按键都能下发** —— 已实测：`screen.start` → 控制台订阅 → `screen.state(推流中 720×1600)`；SPS/PPS 配置帧（kind=1）与关键帧/普通帧（kind=2）二进制格式逐字段校验通过；第二个观察者订阅后立即收到缓存的 SPS/PPS + 关键帧（subscribers=2）；`screen.keyframe`、`screen.stop` → `screen.stopped`；工具栏/文本输入/鼠标事件处理器已接入（无 JS 异常）。**未验证项**：mock 设备的 H.264 帧是随机伪造字节，WebCodecs 真正解码出画面需要真实手机客户端的 H.264 码流，本环境无真机，因此「真实画面解码显示 + 实际注入效果」需真机联调确认。
- [x] ✅ **文件：目录浏览、下载、上传（进度、可取消、大文件内存平稳）、新建文件夹、重命名、删除** —— UI 实测：`/sdcard` 列表（含 `中文名称.txt`）、进入子目录/返回上级、上传 `ui-upload.txt` 并自动刷新、新建/删除文件夹（确认弹窗）。后端实测：HTTP 流式下载 2 MiB 与 12 MiB（`Content-Length` 正确、中文文件名 `filename*=utf-8''...`、sha256 与上传一致）；浏览器中断下载 12 MiB 后服务端取消设备传输、任务视图 `cancelled`、日志「已取消」；HTTP 上传 1 MiB / 12 MiB 流式转发并 sha256 校验成功；错误 sha256 → `E_CHECKSUM_MISMATCH`；上传接口缺 CSRF 头 → 403；目录下载 → `E_IS_DIRECTORY`；`file.mkdir/rename/delete(recursive)` 全通过。（`file.rename` 的 UI 弹窗与 `offset` 断点续传 UI 未单独自动化测试，协议已实现并测通 `rename` WS 链路。）
- [x] ✅ **应用：列表 / 搜索、启动、强停、卸载、停用 / 启用、上传 APK 安装** —— UI 实测：应用列表、搜索 `chrome` 过滤、启动应用 toast；上传 `ui-demo.apk` 安装成功并显示结果面板。后端实测：`app.list/launch/setEnabled`（列表状态随之变为已停用）、HTTP APK 流式安装返回 `{success:true, message:"Success"}`。
- [x] ✅ **状态：电量 / CPU / 内存 / 存储 / 网络实时显示，刷新正常** —— UI 实测：设备信息卡、7 张指标卡（电量 86%、CPU、内存 62.5%、存储 53.1%、网络、屏幕、运行信息）与 2 个 canvas 迷你折线图正常渲染；`device.status` 周期事件与 `device.status.get` 均通过。
- [x] ✅ **操作日志有记录；重启后设置与设备记录还在** —— 日志含登录/初始化/设备连接/终端/投屏/文件上传下载/应用安装/设置变更等 46+ 条，按 action 筛选生效；重启服务端后：已初始化状态保留、同一会话 cookie 仍有效、设备历史记录（离线）保留、日志保留、会话时长设置（10 天）保留、设备 Token 不变。
- [x] ✅ **前端无任何外链 CDN，断网环境页面仍能正常加载** —— `grep -rn "https\?://" web`（排除 vendor）结果为空；CSS/JS/xterm 全部为本地文件并经 `go:embed` 打入 exe；静态资源响应头 Content-Type 正确。
- [x] ✅ **README 包含 frpc 配置示例与公网安全提示** —— 见 §5（HTTPS / HTTP / TCP 三种方案、WebSocket 与大文件超时注意事项、公网安全提示）。
- [x] ✅ **协议实现与 `docs/PROTOCOL.md` 逐条对得上** —— 见 §8 对照表；`docs/PROTOCOL.md` 与客户端文档 `cmp` 一致（未修改）。

---

## 11. 本次实际验证记录（构建机：Linux 云主机，Go 1.23.0，Chromium headless 1169）

1. `go vet ./...` 通过；`go build`（Linux）与 `GOOS=windows GOARCH=amd64` 交叉编译通过。
2. **后端端到端测试**（真实服务端进程 + `tools/mock_device.py` + 控制台 WebSocket 客户端 + HTTP 客户端），全部断言通过：
   - 初始化流程（错误码/弱密码/成功/重复初始化）；未登录 401；CSRF 403；
   - 设备鉴权（错误 Token → HTTP 401；正确 Token 握手成功）；设备上线列表；`hello.ack`；`ping`/`pong`；`device.info.get`；`device.status.get` 与周期 `device.status`；
   - 终端 `open`（提示符输出）→ `term.input` 回显 → `resize` → `close` → `term.exit`；
   - `file.list/stat/mkdir/rename/delete(recursive)`；不存在路径 `E_NOT_FOUND`；
   - HTTP 下载 2 MiB / 12 MiB（流式、中文文件名、`Content-Length`、目录下载 `E_IS_DIRECTORY`）；浏览器中断下载 → 取消设备传输；取消后重新下载 sha256 一致；
   - HTTP 上传 1 MiB / 12 MiB（sha256 与设备侧大小一致）；带 `sha256` 校验成功；错误 sha256 → `E_CHECKSUM_MISMATCH`；缺 CSRF 头 → 403；
   - `app.list`、`app.launch`、`app.setEnabled`；HTTP APK 流式安装成功；
   - 投屏：`screen.start`、订阅、`screen.state`、二进制配置帧/关键帧格式校验、第二观察者缓存帧、`screen.keyframe`、`screen.stop` → `screen.stopped`；
   - 输入：`input.touch/tap/swipe/text/key`、非 ASCII `input.text` → `E_UNSUPPORTED_TEXT`；
   - 操作日志齐全性与 action 筛选；
   - 修改密码使其它会话失效；重新生成设备 Token 断开在线设备并使旧连接鉴权失败；离线设备请求立即 `E_DEVICE_OFFLINE`；
   - 设备异常断开：收到 `term.exit(device_disconnected)`、`screen.stopped(disconnected)`、设备标记离线且会话/投屏状态清空；
   - 登录限速：连续 5 次失败 → 429（retryAfterSeconds=60），锁定期内正确密码同样 429；
   - 重启持久化：会话 cookie、初始化状态、设备历史、日志、设置全部保留；
   - 内置 HTTPS：自签证书 `https://127.0.0.1:18443` 启动、`/api/status` 与首页返回 200，`wss://` 地址在横幅中正确生成。
   - 根路径设备接入（本次修改，测试端口 18631；默认 8080 时地址即 `ws://127.0.0.1:8080/`）：横幅与 `/api/info` 的 `deviceWsUrls` 为 `["ws://127.0.0.1:18631/"]`；普通 `GET /`（无 Upgrade）返回控制台首页 200；`GET /js/app.js` 返回 200；`GET /api/nope` 返回 404；`GET /ws` 无 Token 返回 401；WebSocket 升级 `/` 错误 Token 返回 401、正确 Token 升级成功；`/ws` 兼容别名升级成功；`tools/mock_device.py --url ws://127.0.0.1:18631/` 完整握手后设备在线（`online=true`）。
3. **浏览器 UI 测试**（Playwright headless Chromium，1440×920，真实服务端 + mock 设备），23 项断言全部通过，`pageerror` 为 0：
   初始化/登录页 → 空设备提示 → 设备上线显示 → 终端新建/回显/多标签 → 投屏开始/状态参数/快捷键/文本/停止 → 文件浏览/进目录/上级/上传/新建文件夹/删除确认 → 应用列表/搜索/启动/上传 APK 安装 → 状态信息卡/指标卡/折线图 → 设置查看 Token/修改会话时长 → 操作日志 → 欢迎页与刷新后保持登录。
   （说明：浏览器控制台出现的 1 条 401 网络日志是未登录时探测 `/api/me` 的预期结果，不是脚本异常。）
4. **未在真实 Windows 桌面与真实 Android 真机上运行**（见 §9 第 13、14 条）；这两项是后续联调重点。

---

## 12. 常见问题

- **手机连不上服务端？** 确认手机和电脑在同一网络；电脑防火墙放行 `AndroidHelpServer.exe` 或端口；手机端连接 `ws://` 时确认「设置 → 连接行为 → 允许明文 ws」为开启状态（默认开启）；公网走 frp 时确认 frp 隧道在线、域名解析与 TLS 正常；`wss://` 必须用正规证书（OkHttp 不信任自签）。
- **打开页面提示「需要手机端重新授权投屏」**：Android 14+ 每次「授权投屏」只能用于一次投屏会话，停止/出错/断线后需要到手机 App「权限」页重新点「授权投屏」。
- **投屏黑屏但显示推流中**：手机息屏时系统不会产生新帧，点「唤醒」；LIVE 页面提示等待画面时可点「请求关键帧」；确认手机端输出的是 8-bit H.264。
- **网页终端显示乱码**：xterm.js 按 UTF-8 字节流解析，设备 shell 输出的非 UTF-8 文本（如部分 toybox 命令的二进制输出）可能显示异常；可设置 `LANG`/`LC_ALL`。
- **控制台被锁定登录**：等待锁定时间结束（首次 60 秒，之后逐次翻倍最多 15 分钟）；重启服务端不会清除锁定（限速状态在内存中，重启进程会清零；这是已知行为）。
- **忘记管理员密码**：停止服务端，删除 `data/androidhelp.db`（会同时清空设备历史、日志、设备 Token）后重启，重新显示初始化码；或使用 sqlite 工具删除 `kv` 表中的 `admin_password_hash` 行后重启。
- **想重置设备 Token**：控制台「设置」页 → 重新生成（会让所有在线设备断开，需要更新每台手机的 Token）。