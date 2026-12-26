# 📱 AndroidHelp

AndroidHelp 是一套 **Android 远程协助方案**：手机端（被控端）主动出站连接你自己的服务器，在浏览器 Web 控制台里远程查看与操控手机。

本仓库包含两个子项目：

| 目录 | 说明 |
| --- | --- |
| [`AndroidHelp/`](AndroidHelp/) | Android 被控端（Kotlin + Jetpack Compose，最低 Android 8.0 / API 26） |
| [`AndroidHelpServer/`](AndroidHelpServer/) | Windows 服务端（Go 单文件 exe，内嵌 Web 控制台与 SQLite） |

> 协议规范见 [`AndroidHelp/docs/PROTOCOL.md`](AndroidHelp/docs/PROTOCOL.md)（与 [`AndroidHelpServer/docs/PROTOCOL.md`](AndroidHelpServer/docs/PROTOCOL.md) 内容一致）。

## ✨ 功能特性

### Android 客户端（被控端）

- 提权：优先 Root（`su`），无 Root 时回退 Shizuku；首次启动弹出「授予全部权限」引导（可跳过），依次请求通知权限 → 电池优化白名单 → Root → 投屏授权；引导结束后若未配置服务器，弹出「配置服务器」对话框输入服务器地址与设备 Token（可跳过）；「权限」页 Root 状态卡底部提供「请求 Root 权限」按钮，可随时触发授权弹窗。
- 交互式终端：真 PTY（NDK `libpty_helper.so`，arm64-v8a / armeabi-v7a / x86_64），多会话、窗口大小同步。
- 实时投屏与操控：MediaProjection + MediaCodec H.264 硬编码，支持触控 / 文本 / 按键注入与休眠唤醒；控制端每次发起 `screen.start` 且无可用令牌时，手机自动弹出系统投屏确认窗口（Root/Shizuku 下用 `am start` 拉起），点「允许」即开始投屏。
- 双向文件传输：列目录、下载、上传、续传、校验、重命名、删除、新建目录。
- 应用管理：列表、APK 流式安装、卸载、强行停止、启动、停用 / 启用。
- 设备状态周期上报、远程按键、前台服务常驻 + 断线自动重连 + 开机自启。
- 默认允许明文 `ws://`（设置页可关闭，仅允许 `wss://`）；默认 WebSocket 路径为根路径 `/`。不监听任何端口，唯一对外网络行为是作为 WebSocket 客户端出站连接服务器。

### Windows 服务端

- Go 单文件 exe，`go:embed` 内嵌 Web 控制台，零运行时依赖；无 CDN 外链，断网可用。
- 控制台：设备列表、终端（xterm.js）、实时投屏与操控、文件传输、应用管理、设备状态、远程按键。
- 鉴权：单管理员密码 + cookie 会话（首次启动打印一次性初始化码），设备 Token（`Authorization: Bearer <token>`）。
- SQLite 持久化（纯 Go 驱动，免 cgo），frp / 反向代理友好。

## 📦 发布资产

GitHub Releases（`v1.1.0`）提供：

| 资产 | 说明 |
| --- | --- |
| `AndroidHelp-v1.1.0-release.apk` | Android 客户端 release 包（R8 混淆 + 资源收缩，已用发布密钥签名，versionName 1.1.0） |
| `AndroidHelp-debug.apk` | Android 客户端 debug 包（与 release 包签名不同，二者不能覆盖安装） |
| `AndroidHelpServer.exe` | Windows 服务端 v1.1.0（x64），双击即可运行 |
| `AndroidHelp-src.zip` | Android 客户端源码快照（不含签名密钥与本机文件） |
| `AndroidHelpServer-src.zip` | Windows 服务端源码快照 |

## 🔨 构建

### Android 客户端

环境：JDK 17、Android SDK（platform `android-37.2`、build-tools `37.0.0`、NDK `30.0.16248370`、CMake `3.31.6`）、Gradle 9.6.0（wrapper 自动下载）、AGP 9.5.3。

```bash
cd AndroidHelp
./gradlew :app:assembleDebug                 # Debug 包（含 3 个 ABI 的 libpty_helper.so）
./gradlew :app:testDebugUnitTest             # 27 个 JVM 单元测试
./gradlew :app:assembleRelease               # Release 包（R8 混淆 + 资源收缩）
```

发布签名：把 `release.keystore` 与 `keystore.properties`（模板见 `keystore.properties.example`）放到 `AndroidHelp/` 工程根目录后执行 `./gradlew :app:assembleRelease`，`app/build.gradle.kts` 会自动读取并签名。**签名文件已被 `.gitignore` 忽略，切勿提交或公开。**

### Windows 服务端

环境：Go 1.23+（Windows / Linux / macOS 均可交叉编译）。

```bat
cd AndroidHelpServer
build.bat
```

或 `go build -o AndroidHelpServer.exe .`。详细说明见 [`AndroidHelpServer/README.md`](AndroidHelpServer/README.md)。

## 📖 文档

- [`AndroidHelp/README.md`](AndroidHelp/README.md)：客户端目录结构、构建、首次使用、mock 联调、限制与验收
- [`AndroidHelpServer/README.md`](AndroidHelpServer/README.md)：服务端快速开始、Web 控制台、frp 配置、配置项与数据目录
- [`AndroidHelp/docs/PROTOCOL.md`](AndroidHelp/docs/PROTOCOL.md)：设备 ↔ 服务端 WebSocket 协议（version 1）

## 🔒 安全说明

- 仓库与发布资产**不包含**任何签名密钥（`*.keystore` / `keystore.properties`）、服务端运行数据（`data/`、`*.db`）、`config.json` 及设备 Token；`.gitignore` 已忽略这些文件。
- 服务端默认监听 HTTP `8080`，设备 WebSocket 默认连接地址为 `ws://127.0.0.1:8080/`（根路径 `/`）；公网部署请通过 frp / 反向代理或 HTTPS 隧道，并阅读 `AndroidHelpServer/README.md` 第 5.5 节的安全提示。
- 客户端与 release APK 校验值见对应 Release 说明。

## 📝 已知限制

- 客户端 UI 与系统授权链路（首次授权引导、请求 Root 权限弹窗）尚未在真机上实测。
- 服务端后端 e2e、Playwright UI、限速、重启持久化、HTTPS 均已在构建机验证；尚未在真实 Windows 桌面双击验证。
- Android 14+ 每次投屏授权只能用于一次投屏会话：控制端发起 `screen.start` 时手机会自动弹出系统投屏确认窗口，需用户点一次「允许」。