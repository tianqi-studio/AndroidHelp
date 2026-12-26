# AndroidHelp（Android 客户端 / 被控端）

AndroidHelp 是一个**远程设备管理工具的 Android 被控端**：手机在用户授权 **root 或 Shizuku** 后，App 主动出站连接用户自己的服务器（地址可在 App 内设置），接收并执行远程下发的能力：

- 交互式终端（真 PTY：多会话、`vim`/`top`、Ctrl+C、窗口大小同步）
- 实时投屏（MediaProjection + MediaCodec H.264 硬编码）与反向操控（触控/文本/按键/休眠唤醒）
- 双向文件传输（列目录、下载、上传、续传、校验、重命名、删除、新建目录）
- 设备状态周期上报 / 按需查询
- 应用管理（列表、APK 流式安装、卸载、强行停止、启动、停用/启用）
- 远程按键与锁屏/唤醒
- 前台服务常驻 + 断线自动重连 + 开机自启

App 本地界面（Jetpack Compose，简体中文）只负责：首次配置、权限引导与状态检测、连接状态、日志查看、设置与 PTY 调试页。**不监听任何端口，不接受入站连接**；唯一对外网络行为是作为 WebSocket 客户端连接服务器（`wss://`，可选允许 `ws://`）。

> 服务端不在本仓库范围内（由用户以后自己编写）。仓库内附 `tools/mock_server.py` 最小模拟服务端用于联调。
> 通信协议见 [`docs/PROTOCOL.md`](docs/PROTOCOL.md)。

---

## 1. 交付物与目录结构

```
AndroidHelp/
├── settings.gradle.kts               根项目设置（单 module :app）
├── build.gradle.kts                  根构建脚本（只声明插件）
├── gradle.properties
├── gradle/
│   ├── libs.versions.toml            依赖版本目录（Version Catalog）
│   └── wrapper/                      Gradle wrapper（9.6.0）
├── gradlew / gradlew.bat
├── app/
│   ├── build.gradle.kts              app 模块构建脚本（AGP 9.5.3，内置 Kotlin）
│   ├── proguard-rules.pro            release 混淆规则（protocol / Shizuku / OkHttp）
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── cpp/
│       │   │   ├── CMakeLists.txt
│       │   │   └── pty_helper.c      NDK PTY helper（openpty + fork + 控制帧协议）
│       │   ├── java/com/androidhelp/
│       │   │   ├── AndroidHelpApp.kt
│       │   │   ├── di/AppGraph.kt            手动依赖注入 + 协议处理器注册 + 事件接线
│       │   │   ├── protocol/                 协议模型（信封/Payload/二进制帧/错误码/常量）
│       │   │   ├── privilege/                提权层（Root / Shizuku / Helper 部署 / 统一抽象）
│       │   │   ├── connection/               WebSocket 连接、握手、心跳、重连、路由、设备信息
│       │   │   ├── terminal/                 PTY 会话与终端管理器（多会话、背压）
│       │   │   ├── screen/                   投屏引擎、投屏前台服务、投屏会话协调
│       │   │   ├── input/                    输入注入（常驻 shell 队列、按键映射）
│       │   │   ├── files/                    文件管理、流式下载/上传（续传/校验/取消）
│       │   │   ├── apps/                     应用列表与 APK 流式安装、应用操作
│       │   │   ├── device/                   设备状态采集
│       │   │   ├── service/                  连接前台服务、通知、开机自启接收器
│       │   │   ├── data/                     DataStore 设置（AppSettings / SettingsRepository）
│       │   │   ├── log/                      进程内日志仓库（环形缓冲 + StateFlow）
│       │   │   ├── util/                     工具函数
│       │   │   └── ui/                       MainActivity、MainViewModel、主题、5 个 Compose 页面
│       │   └── res/                          图标、主题、字符串
│       └── test/java/com/androidhelp/        JVM 单元测试（协议/地址/二进制帧/日志）
├── docs/PROTOCOL.md                  完整协议文档
├── tools/mock_server.py              Python 最小模拟服务端（联调用）
└── README.md
```

---

## 2. 环境要求与版本

本次实际构建环境：**Linux x86_64 + JDK 17 + Android SDK 命令行工具（无 Android Studio）**。

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17（Temurin 17.0.21 实测） | AGP 9.5 要求 JDK 17 |
| Gradle | 9.6.0（wrapper 自动下载） | AGP 9.5 最低要求 9.6.0 |
| Android Gradle Plugin | 9.5.3 | 启用 AGP 9 内置 Kotlin 与新版 DSL（无 `kotlin-android` 插件） |
| Kotlin（KGP / Compose / Serialization 插件） | 2.4.21 | 与 kotlinx.serialization 1.13.0 的 metadata 匹配 |
| compileSdk | API 37.2（`compileSdk { version = release(37) { minorApiLevel = 2 } }`） | 当前最新稳定平台 |
| targetSdk | 37 | |
| minSdk | 26（Android 8.0） | |
| Build-Tools | 37.0.0 | |
| NDK | 30.0.16248370（r30） | 仅编译 PTY helper 用 |
| CMake | 3.31.6 | 仅编译 PTY helper 用 |
| Android Studio | 需支持 AGP 9.5 的版本（或直接用命令行构建） | NDK 需在 SDK Manager 中安装上述版本 |

主要依赖（全部来自 google() / mavenCentral()，见 `gradle/libs.versions.toml`）：

- `androidx.compose:compose-bom:2026.12.00`（Material 3 1.5.0、Compose 1.13.1、material-icons-core 1.7.8）
- `androidx.core:core-ktx:1.19.1`、`androidx.activity:activity-compose:1.13.1`、`androidx.lifecycle:*:2.11.1`、`androidx.datastore:datastore-preferences:1.3.0`
- `org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0`、`kotlinx-coroutines-android:1.11.0`
- `com.squareup.okhttp3:okhttp:5.5.1`
- `dev.rikka.shizuku:api:13.1.5`、`dev.rikka.shizuku:provider:13.1.5`
- 测试：`junit:junit:4.13.2`

> 版本均为 2026-12-26 在 Google Maven / Maven Central 上核对到的最新稳定版（AGP 9.5.3、Kotlin 2.4.21、Compose BOM 2026.12.00、OkHttp 5.5.1、Shizuku 13.1.5 等）。

---

## 3. 构建

前提：已设置 `JAVA_HOME` 指向 JDK 17，`ANDROID_HOME`（或 `local.properties` 中的 `sdk.dir`）指向已安装 `platforms;android-37.2`、`build-tools;37.0.0`、`ndk;30.0.16248370`、`cmake;3.31.6` 的 Android SDK（用 Android Studio 打开工程时按提示安装即可）。

```bash
# Debug 包（含 3 个 ABI 的 libpty_helper.so）
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk

# 单元测试（JVM，纯协议/地址/帧/日志逻辑，无需设备）
./gradlew testDebugUnitTest

# Release 包（开启 R8 混淆与资源压缩，默认未签名）
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release-unsigned.apk
```

说明：
- Gradle wrapper 首次运行会自动下载 Gradle 9.6.0；
- `app/src/main/cpp/CMakeLists.txt` 通过 AGP 的 `externalNativeBuild` 自动构建，CMake 的 `add_executable` 产物会被 AGP 打包为 `lib/<abi>/libpty_helper.so`（PIE 可执行文件，`PT_INTERP=/system/bin/linker64`）；
- 默认 `abiFilters` 为 `arm64-v8a`、`armeabi-v7a`、`x86_64`（真机 + 模拟器）；只需真机可删掉 `x86_64` 减小包体。

**本次在构建机上的实际验证结果**：`./gradlew assembleDebug` 成功（AGP 9.5.3 / Gradle 9.6.0 / JDK 17 / NDK r30 / CMake 3.31.6，3 个 ABI 的 `libpty_helper.so` 均已打入 APK，debug APK 约 15.6MB）；`./gradlew assembleRelease` 成功（R8 混淆/收缩通过，未签名包约 1.9MB，需自行配置签名后安装）；`./gradlew lintDebug` 通过（0 errors / 12 warnings，均为 InlinedApi、依赖有新版本、`allowBackup` 弃用提示等非阻断项）；`./gradlew testDebugUnitTest` 25 个用例全部通过；`tools/mock_server.py` 用脚本化 WebSocket 客户端自测通过（鉴权 401/404、hello、ping/pong、终端输入输出、file.list、下载、上传、完成事件）。**本环境没有 Android 真机/模拟器，设备端行为未做真机运行验证**（见第 8 节验收表与第 7 节说明）。

---

## 4. 首次使用步骤

1. **安装并打开 App**（必须手动打开一次，之后「开机自启」才会收到开机广播）。
   - **首次打开会弹出「授予全部权限」引导弹窗（可选择「跳过」）**：弹窗列出 Root/Shizuku、通知权限、电池优化白名单、投屏授权四项；点「授予全部权限」后自动切到「权限」页，并依次触发 通知权限 → 电池优化白名单 → Root 权限（`su` 授权弹窗）→ 投屏授权（Android 14+ 注意每次投屏需重新授权）；某一步拒绝/跳过不影响后续步骤，结束后提示「授权引导已完成」。点「跳过」（或点弹窗外部/返回键）则直接关闭，稍后可在「权限」页逐项手动授权。无论跳过还是完成，该引导只出现一次（DataStore 键 `first_launch_perm_prompt_shown`）。
   - **接着弹出「配置服务器」对话框（可选择「跳过」）**：权限引导结束（授权完成，或点「跳过」）后，若还没配置服务器地址，会弹出对话框让你填写「服务器地址」和「设备 Token」（预填当前值；地址必填，例如 `ws://xg-2.frp.one:30342/`；Token 可留空）。点「保存」后写入设置并提示「服务器配置已保存」；点「跳过」（或点弹窗外部/返回键）不保存、稍后可在「设置」页填写。保存或跳过后该提示只出现一次（DataStore 键 `first_launch_server_setup_shown`）；旧版本升级且服务器地址为空的用户首次打开也会补弹一次。
2. **提权（root 优先，Shizuku 兜底，自动检测）** —— 打开 App 即自动检测，回到前台或点击「重新检测」也会重新检测：
   - **Root**：设备已 root（如 Magisk / KernelSU），首次检测时在 root 管理器弹窗中允许本应用；检测方式为 `su -c id` 返回 `uid=0`。成功则使用 Root 后端。
   - **主动请求 Root**：「权限」页「Root 状态」卡片**底部**有「请求 Root 权限」按钮：点击后执行 `su -c id` 再次触发 root 管理器（Magisk / KernelSU 等）的授权弹窗（最长等待 15 秒），请求期间按钮显示「正在请求 Root 权限…」，结束后自动重新检测并在卡片内提示「已获得 Root 权限（uid=0）」或「未获得 Root 权限：设备未 root、无 su 或已拒绝授权」。
   - **Shizuku**（无 root 时）：
     1. 从 [Shizuku 官网](https://shizuku.rikka.app/zh-hans/download/) 安装 Shizuku App；
     2. 启动 Shizuku 服务：Android 11+ 在系统「开发者选项 → 无线调试」中配对并启动（**手机每次重启后都需要重新启动 Shizuku**）；Android 8~10 需通过电脑 adb 启动；
     3. 回到本 App「权限」页，当状态为「未授权」时点「请求授权」，在 Shizuku 弹窗中允许；
     4. 授权成功后检测通过，使用 Shizuku 后端（shell 身份，uid=2000）。
   - 两者都没有：首页与「权限」页显示「未授权」，远程功能统一返回 `E_NO_PRIVILEGE`，本地界面正常可用不崩溃。
3. **权限引导页逐项完成**：
   - 通知权限（Android 13+ 需运行时授权，用于常驻通知与「断开/重连/停止投屏」按钮）；
   - 电池优化白名单（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，降低后台被杀概率）；
   - 开机自启开关（在开关打开且已配置服务器时生效；厂商自启动管理请到系统设置里手动允许）；
   - **投屏授权**：无需提前手动授权——控制端发起投屏（`screen.start`）时，App 会通过 Root/Shizuku 的 `am start`（无提权时退回普通 `startActivity`）自动拉起透明 Activity 并弹出系统投屏确认窗口，用户点「允许」后当前 `screen.start` 请求自动继续并开始投屏；点「拒绝」/取消/60 秒超时返回 `E_SCREEN_PERMISSION_REQUIRED`。也可以在「权限」页提前点「授权投屏」预授权一次（下次 `screen.start` 直接消费该令牌）。注意 **Android 14+ 每次授权只能用于一次投屏会话**，投屏停止/断线/出错后，下次 `screen.start` 会重新弹窗确认。
4. **设置页**填写：
   - 服务器地址：如 `wss://your.server:8443/`（根路径 `/`），或只填 `your.server:8443`（自动补全为 `wss://your.server:8443/`）。局域网联调 mock 或 frp TCP 穿透时填 `ws://<电脑IP或节点>:<端口>/`（「允许明文 ws」默认已开启，无需再手动打开；也可在「设置 → 连接行为」里关闭以仅允许 `wss://`）；
   - Token：连接时放入请求头 `Authorization: Bearer <token>`，不拼接到 URL；密文显示，可点「显示」查看；
   - 设备名、自动重连、开机自启、投屏参数（原画/1080p/720p、码率、帧率）、状态上报间隔（1~60s，默认 5s）、日志级别；
   - 点「保存连接配置」（修改后需重新连接生效）。
5. **首页点「连接」**：启动 `specialUse` 类型前台服务并建立 WebSocket；通知栏显示连接状态与「断开/重连」按钮；断线会按 1s→2s→…→30s 退避自动重连，网络恢复立即重连，鉴权失败（HTTP 401/403）不会死循环重试并在界面提示。
6. **调试页（可选）**：不经过服务器，直接用提权身份打开本地 80x24 PTY 会话，在输入框输入 `id`、`tty`、`stty size`、`top`、`vim` 等可验证 PTY 是否可用（输出区可长按复制）。

---

## 5. mock 服务端用法（本地联调）

`tools/mock_server.py` 是一个可交互的最小模拟服务端（Python 3.9+，依赖 `websockets >= 13`）：

```bash
pip install "websockets>=13"
python3 tools/mock_server.py --host 0.0.0.0 --port 8765 --path / --token 123456
# 不传 --token 则不校验鉴权
```

- 手机与电脑同一局域网：手机「设置」里填 `ws://<电脑IP>:8765/`、Token 填 `123456`（「允许明文 ws」默认已开启）→ 首页点「连接」；
- 服务端启动后终端进入 `mock>` 控制台（即“控制端”），输入 `help` 查看全部命令，常用：

| 命令 | 作用 |
|---|---|
| `info` / `status` | 发送 `device.info.get` / `device.status.get` |
| `ping` | 主动 ping 客户端并打印 RTT |
| `term-open [cols rows]`、`term-input <文本>`、`term-ctrlc`、`term-resize <c> <r>`、`term-close` | 终端：控制台会实时打印手机 PTY 的输出回显（如 `term-input id`、`term-input top`） |
| `screen-start [scale] [bitrate] [fps]`、`keyframe`、`screen-stop` | 投屏（打印 SPS/PPS、关键帧计数；无令牌时手机会自动弹出系统投屏确认窗口，点「允许」即可） |
| `tap <x> <y> [ms]`、`swipe <x1> <y1> <x2> <y2> [ms]`、`touch <down\|move\|up> <x> <y>`、`text <ascii>`、`key <name>` | 输入注入（坐标 0~1 归一化） |
| `ls <path>`、`stat <path>`、`mkdir <path>`、`rm <path> [recursive]`、`mv <src> <dst>` | 文件管理 |
| `download <remotePath> [localPath]`、`upload <localPath> <remotePath>` | 文件下载 / 上传（0x20 / 0x21 二进制数据块） |
| `apps [no-system]` | 应用列表 |
| `quit` | 退出 |

- 鉴权失败（错误/缺失 Token）会在 WebSocket 升级阶段返回 `HTTP 401`，路径不匹配返回 `HTTP 404`；
- mock 会打印 `hello` 设备信息、`device.status` 摘要、`terminal.exit`、`screen.stopped`、`screen.config`、`file.transfer.*`、`app.install.progress`、`input.error` 等事件。

---

## 6. 架构与关键实现说明

| 模块 | 说明 |
|---|---|
| 提权层 `privilege/` | 统一接口 `PrivilegeBackend`（`exec` / `newProcess`）；`PrivilegeManager` 按 **root → Shizuku** 自动检测并维护 `PrivilegeState`（root 是否可用、Shizuku 六态：未安装/未运行/未授权/已授权/不兼容/未知），监听 Shizuku Binder 生死与授权回调；业务代码只通过 `requireBackend()` 取后端，**没有任何地方直接 `Runtime.exec("su ...")`**。 |
| PTY `cpp/pty_helper.c` + `terminal/` | NDK C helper 使用 `openpty(3)` + `fork()` + `setsid()` + `TIOCSCTTY` 建立真 PTY，`exec` `/system/bin/sh`（或 bash）。helper 与 App 之间是 stdin/stdout 上的二进制成帧协议（INPUT/RESIZE/CLOSE、OUTPUT/EXIT，大端）；`resize` 用 `ioctl(TIOCSWINSZ)`；子进程退出时回收并上报 `exitCode/signal`。Kotlin 侧 `TerminalManager` 支持多会话，每会话输出队列上限 4MiB，超出丢弃最新输出并告警。helper 由 `HelperDeployer` 从 APK 的 `lib/<abi>/libpty_helper.so` 读出，经提权 shell `cat >` 写入 `/data/local/tmp/androidhelp/libpty_helper.so`（`chmod 700` + 原子 `mv`），再以 root 或 Shizuku 身份执行。 |
| 连接 `connection/` | OkHttp WebSocket；`ServerEndpoint` 规范化地址与校验 ws/wss；握手 `hello`/`hello.ack`；应用层 `ping`/`pong` 心跳（20s 间隔、10s 超时）+ OkHttp 协议层 ping 兜底；退避重连（1/2/4/8/16/30s ±10% 抖动）+ `ConnectivityManager.NetworkCallback` 网络恢复立即重连；401/403 与 `hello.ack ok=false` 不自动重连；`RequestRouter` 分发服务端请求并统一错误响应；`binaryFrameHandler` 分发二进制帧。 |
| 投屏 `screen/` | `ScreenCaptureService`（`mediaProjection` 类型前台服务，`onStartCommand` 第一时间 `startForeground`）→ `ScreenCaptureEngine`：`getMediaProjection` → `registerCallback`（必须在 `createVirtualDisplay` 之前）→ `MediaCodec`（H.264 Surface 输入、VBR、2 秒关键帧间隔）→ `createVirtualDisplay(... AUTO_MIRROR, encoderSurface)`（每个令牌只调用一次）→ 异步回调取码流，发送 `SCREEN_CODEC_CONFIG`（SPS/PPS）与 `SCREEN_FRAME`（`ptsUs` + Annex-B，关键帧 `flags=0x01`）。旋转/尺寸变化通过 `DisplayManager.DisplayListener` 感知，**不重建 VirtualDisplay**：释放旧编码器后 `VirtualDisplay.resize()` + `setSurface(新 Surface)`，并发送 `screen.config`。停止/错误/系统停止都会彻底释放 Codec/Surface/VirtualDisplay/MediaProjection 并结束前台服务；断线时自动停止投屏并作废一次性令牌。 |
| 输入 `input/` | 常驻提权 `sh` 进程 + 有序命令队列：每条命令追加 `echo __AH_DONE_<seq>:$?` 标记读取退出码；Android 11+ 用 `input motionevent DOWN|MOVE|UP` 并对队尾未执行的 MOVE 合并去重；Android 8~10 降级为 UP 时合并成一条 `input swipe`。坐标 0~1 归一化 → 按当前屏幕真实分辨率换算像素。`tap/swipe/text/key` 同步等待执行结果再响应；`touch` 入队即响应、失败走 `input.error` 事件。 |
| 文件 `files/` | `FileManager` 通过提权 shell 实现 list/stat/mkdir/rename/delete（`stat -c` 输出制表符分隔记录，路径先规范化 + 单引号转义）；`FileTransferManager` 下载用 `tail -c +<offset+1>` 流式读，上传用常驻 `cat > <tmp>` / `cat >> <tmp>` 流式写（临时文件 `<path>.ahpart`），全程不整块进内存。上传的 `start → 二进制块 → complete` 通过 `afterResponse` 回调保证“先发响应文本帧，再发二进制数据”。 |
| 应用 `apps/` | 列表走 `PackageManager`（Manifest 已声明 `QUERY_ALL_PACKAGES`）；APK 安装流式写入 `/data/local/tmp/androidhelp/install-<id>.apk`，校验大小与 sha256 后 `pm install -r --user 0 <apk>`，无论成败清理临时文件；卸载/强停/启动/停用启用走 `pm/am/monkey`，返回 `success + 原始输出`。 |
| 前端 `ui/` | 单 Activity + 底部导航 5 页（首页 / 权限 / 设置 / 日志 / 调试），Material 3，深浅色跟随系统；`MainViewModel`（`AndroidViewModel`）暴露各 `StateFlow`，无 Hilt 手动依赖注入；设置用 DataStore Preferences 持久化。 |
| 后台 `service/` | `ConnectionService` 为 `specialUse` 前台服务（避开 Android 15 对 `dataSync` 的 6 小时累计限制），Manifest 中声明 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`；通知实时显示连接状态/服务器地址，带「断开/重连」动作；`BootReceiver` 在 `BOOT_COMPLETED` 且开关开启、已配置服务器时启动服务连接。 |

---

## 7. 已知限制与假设

### 7.1 平台 / 第三方限制（如实说明）

1. **Shizuku `newProcess` 已被官方改为私有**：Shizuku API 13.1.5 中 `Shizuku.newProcess(String[], String[], String)` 是 `private` 方法，且官方 README 的 13.1.1 更新日志写明“Prepare to remove `Shizuku#newProcess`, developers have to use `UserService` instead”。本实现为了以 shell/root 身份启动原生 PTY helper 与常驻 shell，通过反射调用该私有方法（`ShizukuBackend`）。若未来 Shizuku 版本彻底移除该方法，检测阶段会把 Shizuku 状态标为「不兼容」并在权限页提示原因，此时请使用 Root 后端；长期方案是迁移到官方推荐的 `UserService`（AIDL 双向服务，工作量大，本次未实现）。
2. **Shizuku 为 shell 身份（uid=2000）**：不是 root，无法访问 `/data/data` 等受限目录（返回 `E_PERMISSION_DENIED`），也不能做需要 root 的操作；这是 Shizuku 本身的权限边界。
3. **输入注入性能受 `input` 命令机制限制**：Android 的 `input` 每次调用都会启动一个 `app_process`（实测经验约 100~400ms，视机型而定），因此控制端逐条发 `input.touch` 的 MOVE 事件无法达到 60fps 的丝滑拖动。本实现通过“常驻 shell 顺序执行 + 队尾 MOVE 合并”避免越拖越卡；**需要平滑滑动/惯性滑动请直接使用 `input.swipe`**（单条 `input swipe` 命令内部由系统平滑插值）。Android 8~10 没有 `input motionevent`，`input.touch` 会降级为：down 记起点、move 记最新点、up 时用一条 `input swipe x1 y1 x2 y2 <按住ms>` 完成整段手势（不再逐事件注入）。
4. **`input text` 仅支持 ASCII 可见字符（0x20~0x7E）**：Android 的 `input text` 基于虚拟键盘字符映射表，中文/emoji/换行无法可靠注入；客户端对非 ASCII 文本明确返回 `E_UNSUPPORTED_TEXT` 并说明原因（不会静默输入错误内容）。需要中文输入时需借助输入法/剪贴板方案（本客户端不实现）。
5. **锁屏与息屏**：不绕过锁屏密码；安全锁屏（PIN/图案/密码）无法解锁；息屏时无法录屏（VirtualDisplay 无新帧，控制端应先 `input.key wakeup` 亮屏）；部分系统在锁屏/息屏时可能限制 `input` 注入。
6. **投屏授权（Android 14+）**：一个 MediaProjection 令牌只能用于一次 `createVirtualDisplay()`（一次投屏会话）。会话停止、编码出错、连接断开后令牌作废，下次 `screen.start` 会再次自动弹出系统确认窗口，由手机用户重新点「允许」（或在「权限」页提前点「授权投屏」）；这是平台安全限制，客户端没有绕过也不应绕过。自动弹窗通过 `ProjectionConsentActivity`（透明 Activity）调用系统 `createScreenCaptureIntent()` 实现；App 在后台时优先用 Root/Shizuku 的 `am start` 拉起（绕过 Android 10+ 后台启动 Activity 限制），无提权时退回 `startActivity`，此时若系统拦截后台启动，需要用户手动打开 App 点「授权投屏」或重试。
7. **投屏分辨率**：`1080p`/`720p` 本实现定义为**短边上限**（不放大）；会按编码器 `widthAlignment/heightAlignment` 与支持范围对齐/夹取，若编码器不支持目标尺寸会逐步缩小；个别机型编码器初始化失败会返回 `E_ENCODER_ERROR`（错误信息带原因）。
8. **文件**：
   - 文件列表依赖 `stat -c` 的制表符分隔输出，**文件名包含换行符（\n）时无法正确解析**（极端边角情况；文件名含制表符时列表可解析，但若同时是断链符号链接等特殊情况可能异常）；
   - 上传临时文件为 `<目标路径>.ahpart`（与目标同目录，需要该目录写权限）；`offset>0` 续传时无法计算整文件 sha256，因此会跳过 sha256 校验（日志有提示）；
   - 断点续传的 `offset` 需要控制端自己记住（本协议不提供服务端侧传输记录）；
   - APK 安装不支持续传（失败需重新 `app.install.start`）；`app.install.complete` 的 `packageName` 目前为 `null`（不解析 `pm install` 输出）；
   - 删除操作拒绝删除根目录 `/`。
9. **保活**：前台服务常驻 + 电池优化白名单 + 开机自启能提高存活率，但**厂商省电/后台管理策略无法 100% 保活**；Android 13+ 未授予通知权限时前台服务通知不可见；安装后必须先手动打开一次 App，系统才会向它发送 `BOOT_COMPLETED`；部分厂商需要在系统「自启动管理」中手动允许（本应用不硬编码厂商设置页，只提供跳转应用详情设置）。
10. **`pm install` 与 `monkey` 输出格式**因 Android 版本/ROM 可能略有差异，客户端按 `Success`/`Failure`、`Events injected: 1` 等关键字判定成功，并把原始输出通过 `message/output` 字段回传。
11. **明文 ws 开关**：默认开启（允许 `ws://`，方便 frp TCP 节点 / 局域网 mock 直接连接，Token 会明文传输）；可在「设置 → 连接行为」关闭「允许明文 ws」以仅允许加密的 `wss://`。Manifest 中 `usesCleartextTraffic=true` 让 `ws://` 可用，`ServerEndpoint` 负责根据该开关强制校验是否允许明文 ws。

### 7.2 本实现记录的假设（提示词要求“不确定处按最稳妥方案实现，并在 README 记录假设”）

| 假设 | 取值 |
|---|---|
| 默认 WebSocket 路径 | `/`（根路径；用户只填 `host:port` 或路径为空 / `/` 时，不再自动补全 `/ws`） |
| `host:port` 无协议时的默认协议 | 始终 `wss://`（即使开启了「允许明文 ws」也不自动变 `ws://`，避免误连明文；需要 ws 请显式写 `ws://`） |
| 「允许明文 ws」默认值 | 开启（`allowInsecureWs = true`）；关闭后 `ServerEndpoint` 拒绝 `ws://` |
| 心跳间隔 / 超时 | 默认 20s / 10s；`hello.ack.heartbeatIntervalMs` 仅在 5s~120s 内采纳 |
| 重连退避 | 1s、2s、4s、8s、16s、30s 封顶，±10% 抖动；鉴权失败（401/403）与 `hello.ack ok=false` 不自动重试，`autoReconnect=false` 时不重试 |
| 默认投屏参数 | 缩放 `720p`、码率 4000 kbps、帧率 30 fps（可在设置里改，请求参数可覆盖） |
| 状态上报间隔 | 默认 5 秒（1~60 秒可配），周期上报事件为 `device.status` |
| 二进制帧字节序 | 全部大端；帧头固定 12 字节：type(1)+flags(1)+reserved(2)+channelId(4)+payloadLen(4) |
| 文件分块 | 默认 256 KiB，允许 16 KiB~512 KiB；并发上限 4；APK 安装并发 1，建议块 256 KiB |
| 响应命名 | 响应 `type` 与请求相同，用 `reqId` 配对（不再另造 `*.result` 类型） |
| `input.touch` 响应语义 | 入队即响应 `{queued:true}`，异步失败通过 `input.error` 事件回报；`tap/swipe/text/key` 则执行完成后响应 |
| 终端输出背压 | 单会话待发队列上限 4 MiB，超出丢弃最新输出并每 2 秒最多告警一条 WARN 日志 |
| 权限模式变化 / 连接断开时的会话处理 | 关闭全部终端会话（发 `terminal.exit`）、停止投屏（断开时不发事件）、中止文件传输与 APK 安装、重置输入注入 shell |
| Hello 设备名 | 设置里为空时用 `Build.MODEL` |
| 日志级别含义 | 低于所选级别的日志不记录；日志页筛选为“≥ 所选级别” |
| APK 安装包临时目录 | `/data/local/tmp/androidhelp/`（helper 与安装临时文件共用；shell 身份可写、App 通过提权 shell 访问） |
| APK 安装方式 | 把控制端上传的 APK 流式写入 `/data/local/tmp/androidhelp/install-<id>.apk`（固定内存、边收边写），校验大小与 sha256 后执行 `pm install -r --user 0 <apk>`，最后清理临时文件；未采用 `pm install -S` 管道方式（便于校验与失败清理，且对所有 Android 版本行为一致） |
| 权限：`QUERY_ALL_PACKAGES` | 为满足 `app.list` 列出全部应用，在 Manifest 中声明（侧载工具应用，不上架 Google Play 商店） |

---

## 8. 验收自查表

> 状态说明：✅ = 已实现且本次通过编译/单元测试验证；🟡 = 已实现并通过编译，但**需要真机/模拟器运行验证**（本次构建环境没有 Android 设备，无法实际执行 root / Shizuku / MediaProjection / 输入注入等设备端行为）；已如实标注，不假装验证过。

- [x] 🟡 工程结构完整，Gradle 配置齐全，无未声明的依赖或缺失文件 —— ✅ 构建层面已由 `./gradlew assembleDebug` 实际通过验证；设备运行层面见下。
- [x] 🟡 root 存在时走 root；无 root 但有可用 Shizuku 时走 Shizuku；都没有时 UI 明确提示且不崩溃 —— 逻辑在 `PrivilegeManager.detect()`；需真机验证（可先用 Android 模拟器的 root 镜像或 Shizuku 实测）。
- [x] 🟡 填入服务器地址 + Token 后能连上 mock server，断网能自动重连 —— 连接/心跳/重连逻辑已实现；`ServerEndpoint`、协议编解码有单元测试；mock 脚本已用脚本化客户端自测；端到端需在真机/同一局域网实测。
- [x] 🟡 终端：多会话可用，`top` / `vim` 可操作，Ctrl+C 生效，`stty size` 与 resize 一致 —— PTY helper（`openpty`/`fork`/`TIOCSCTTY`/`TIOCSWINSZ`）+ 多会话 + 成帧协议已实现并成功交叉编译为 3 个 ABI 的 PIE 可执行文件；需真机验证。
- [x] 🟡 投屏：授权后持续输出 H.264 帧，旋转屏幕自适应，停止后资源释放 —— 采集/编码/旋转重建/释放逻辑已实现；需真机验证（尤其 Android 14+ 单次令牌约束与旋转 resize+setSurface 路径）。
- [x] 🟡 操控：点击、长按、拖动、文本、系统按键可用，坐标换算正确 —— 已实现（含坐标归一化换算、MOVE 合并、Android 8~10 降级）；需真机验证实际注入效果与延迟。
- [x] 🟡 文件：列目录、上传、下载、重命名、删除、新建目录可用，大文件内存平稳 —— 流式实现（`tail`/`cat` 管道 + 固定大小缓冲）；需真机验证，建议用大文件观察内存。
- [x] 🟡 设备状态 / 应用管理 / 远程按键各指令有响应、有错误回报 —— 已实现并注册全部处理器；需真机验证。
- [x] 🟡 前台服务常驻、开机自启逻辑存在、通知栏状态正确 —— 已实现（`specialUse` FGS + `mediaProjection` FGS + BOOT_COMPLETED）；需真机验证通知与自启。
- [x] ✅ `docs/PROTOCOL.md` 字段齐全，且与代码实际实现一致 —— 已逐条对照 `protocol/`、`AppGraph` 处理器与文档。
- [x] ✅ `README.md` 包含构建步骤、使用步骤、已知限制、假设与验收表。

**已自动化验证的项**：
- `./gradlew assembleDebug` 成功（Kotlin 编译、资源/Manifest 合并、DEX、CMake 三 ABI 编译、APK 打包，产物 `app/build/outputs/apk/debug/app-debug.apk`）；
- `./gradlew assembleRelease` 成功（R8 minify + 资源收缩，产物 `app/build/outputs/apk/release/app-release-unsigned.apk`，未签名）；
- `./gradlew lintDebug` 通过：0 errors、12 warnings（`InlinedApi` 为 `ServiceCompat` 兼容用法、`BatteryLife` 为保活白名单申请提示、`DataExtractionRules`/`UseKtx`/`NewerVersionAvailable` 等非阻断项）；
- `./gradlew testDebugUnitTest`：`ServerEndpointTest`(11)、`BinaryFrameTest`(4)、`ProtocolCodecTest`(6)、`LogRepositoryTest`(4) 共 25 个用例全部通过；
- `tools/mock_server.py` 语法与行为自测（401/404 鉴权、`hello`/`hello.ack`、`ping`/`pong`、`device.*.get`、`terminal.open` + 0x10/0x11 终端往返、`file.list`、`download` 0x20 落盘、`upload` 0x21 分块与完成校验）。

**尚未在真机验证的项**（拿到手机后按上表 🟡 项逐条实测；如遇问题，先看 App「日志」页与 `adb logcat -s AndroidHelp` 相关日志）：

1. Root 检测与 `su` 授权弹窗；Shizuku 安装/启动/授权/反射 `newProcess` 是否在各版本正常工作；
2. PTY helper 部署到 `/data/local/tmp/androidhelp/` 并被 root / shell 域执行的 SELinux 兼容性；
3. MediaProjection 在 Android 14+ 上的前台服务时序、`VirtualDisplay.resize + setSurface` 旋转路径、停止后资源释放；
4. 输入注入（`input motionevent` 在 Android 11+ 设备可用性、拖动体验）；
5. 文件系统命令（`stat -L`、`tail -c +N`、`rm -rf` 等 toybox 行为）在不同 Android 版本上的兼容性；
6. 通知栏按钮、电池优化白名单、开机自启、厂商后台限制。

---

## 9. 参考与核对来源（核对日期 2026-12-26）

- Android 14+ 媒体投影限制（`mediaProjection` 前台服务、先 `startForeground` 再 `getMediaProjection`、一次令牌只能 `createVirtualDisplay` 一次）：<https://developer.android.google.cn/media/grow/media-projection?hl=zh-cn>
- Android 15 对 `dataSync`/`mediaProcessing` 前台服务 24 小时累计 6 小时超时限制（因此长连接服务选用 `specialUse`）：<https://developer.android.google.cn/about/versions/15/behavior-changes-15?hl=zh-cn>
- Shizuku 无线调试启动（Android 11+，每次重启后需重新启动）：<https://shizuku.rikka.app/zh-hans/guide/setup/>
- Shizuku API / 13.1.5 更新日志（`newProcess` 改为 private 并计划移除、推荐 UserService）：<https://github.com/RikkaApps/Shizuku-API>
- Android Gradle Plugin 9.x 兼容性与内置 Kotlin（AGP 9.5 最高 API 37、最低 Gradle 9.6.0、JDK 17；内置 Kotlin 需移除 `kotlin-android` 插件；AGP 9.0–9.5 默认 KGP 2.2.10，声明 ≥2.2.10 的 Kotlin 插件时自动对齐）：<https://developer.android.google.cn/build/migrate-to-built-in-kotlin>、<https://developer.android.google.cn/build/releases/agp-9-0-0-release-notes>
- 扩展 `compileSdk` 块（`minorApiLevel`）：<https://developer.android.google.cn/build/configure-build>（Android Developers「配置 build」页）
- 依赖版本号核对：Google Maven `maven-metadata.xml`（AGP 9.5.3、Compose BOM 2026.12.00、core-ktx 1.19.1、lifecycle 2.11.1、activity-compose 1.13.1、datastore 1.3.0）；Maven Central `maven-metadata.xml`（Kotlin 2.4.21、kotlinx-serialization-json 1.13.0、coroutines 1.11.0、OkHttp 5.5.1、Shizuku 13.1.5）；Android SDK Repository `repository2-3.xml`（platform android-37.2、build-tools 37.0.0、ndk 30.0.16248370、cmake 3.31.6、cmdline-tools 24.0）。