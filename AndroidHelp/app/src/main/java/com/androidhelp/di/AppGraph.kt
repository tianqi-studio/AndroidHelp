package com.androidhelp.di

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import com.androidhelp.apps.AppManager
import com.androidhelp.connection.ConnectionManager
import com.androidhelp.connection.ConnectionState
import com.androidhelp.connection.DeviceInfoProvider
import com.androidhelp.connection.RequestRouter
import com.androidhelp.data.AppSettings
import com.androidhelp.data.SettingsRepository
import com.androidhelp.device.DeviceStatusCollector
import com.androidhelp.files.FileManager
import com.androidhelp.files.FileTransferManager
import com.androidhelp.input.InputInjector
import com.androidhelp.log.LogLevel
import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.HelperDeployer
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.protocol.AppInstallCancelPayload
import com.androidhelp.protocol.AppInstallCompletePayload
import com.androidhelp.protocol.AppInstallStartPayload
import com.androidhelp.protocol.AppLaunchPayload
import com.androidhelp.protocol.AppListPayload
import com.androidhelp.protocol.AppPackagePayload
import com.androidhelp.protocol.AppSetEnabledPayload
import com.androidhelp.protocol.AppUninstallPayload
import com.androidhelp.protocol.BinaryFrame
import com.androidhelp.protocol.BinaryType
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.FileDeletePayload
import com.androidhelp.protocol.FileDownloadCancelPayload
import com.androidhelp.protocol.FileDownloadStartPayload
import com.androidhelp.protocol.FileListPayload
import com.androidhelp.protocol.FileMkdirPayload
import com.androidhelp.protocol.FileRenamePayload
import com.androidhelp.protocol.FileStatPayload
import com.androidhelp.protocol.FileUploadCancelPayload
import com.androidhelp.protocol.FileUploadCompletePayload
import com.androidhelp.protocol.FileUploadStartPayload
import com.androidhelp.protocol.InputResultPayload
import com.androidhelp.protocol.JsonCodec
import com.androidhelp.protocol.KeyPayload
import com.androidhelp.protocol.Msg
import com.androidhelp.protocol.PongPayload
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.protocol.ScreenKeyframePayload
import com.androidhelp.protocol.ScreenStartPayload
import com.androidhelp.protocol.ScreenStopPayload
import com.androidhelp.protocol.SwipePayload
import com.androidhelp.protocol.TapPayload
import com.androidhelp.protocol.TerminalClosePayload
import com.androidhelp.protocol.TerminalExitPayload
import com.androidhelp.protocol.TerminalOpenPayload
import com.androidhelp.protocol.TerminalOpenedPayload
import com.androidhelp.protocol.TerminalResizePayload
import com.androidhelp.protocol.TextPayload
import com.androidhelp.protocol.TouchAckPayload
import com.androidhelp.protocol.TouchPayload
import com.androidhelp.privilege.ShellResult
import com.androidhelp.screen.ScreenSessionManager
import com.androidhelp.terminal.TerminalManager
import com.androidhelp.ui.ProjectionConsentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 手动依赖注入容器（不引入 Hilt）：按依赖顺序创建所有单例并完成事件接线。
 * 整个 App 只有一个进程，Activity / Service 都通过 (application as AndroidHelpApp).graph 访问。
 */
class AppGraph(private val app: Application) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val log = LogRepository()
    val settingsRepository = SettingsRepository(app)

    /** 最近一次读取到的设置快照（供通知、协议处理器等非挂起场景使用） */
    @Volatile
    var cachedSettings: AppSettings = AppSettings()
        private set

    private val helperDeployer = HelperDeployer(app, log)
    val privilegeManager = PrivilegeManager(app, log, appScope)
    val deviceInfoProvider = DeviceInfoProvider(app, privilegeManager)
    private val statusCollector = DeviceStatusCollector(app, log, privilegeManager, deviceInfoProvider)
    val router = RequestRouter(log)
    val connectionManager = ConnectionManager(
        context = app,
        scope = appScope,
        log = log,
        settingsRepository = settingsRepository,
        router = router,
        deviceInfoProvider = deviceInfoProvider,
        statusProvider = { statusCollector.collect() },
    )
    val terminalManager = TerminalManager(appScope, log, privilegeManager, helperDeployer)
    val inputInjector = InputInjector(appScope, log, privilegeManager, deviceInfoProvider)
    val screenSessionManager = ScreenSessionManager(app, appScope, log, settingsRepository, { connectionManager }) {
        requestProjectionConsentDialog()
    }
    val fileManager = FileManager(privilegeManager, log)
    val fileTransferManager = FileTransferManager(
        scope = appScope,
        log = log,
        privilegeManager = privilegeManager,
        fileManager = fileManager,
        transportProvider = { connectionManager },
    )
    val appManager = AppManager(app, appScope, log, privilegeManager)

    /** 调试页（本地 PTY）输出缓冲：最近 64KB 文本 */
    @Volatile
    var debugOutputListener: ((String) -> Unit)? = null

    init {
        wire()
        registerHandlers()
        // 设置快照 + 日志级别跟随设置
        appScope.launch {
            settingsRepository.settings.collect { s ->
                cachedSettings = s
                log.minLevel = LogLevel.fromName(s.logLevel)
            }
        }
        // 启动时自动检测提权方式
        privilegeManager.requestDetect(PrivilegeManager.REASON_START)
    }

    private fun currentDeviceName(): String = cachedSettings.deviceName

    /**
     * 弹出系统投屏确认窗口（ScreenSessionManager 收到 screen.start 且手机端没有授权令牌时调用）。
     * 优先通过 Root/Shizuku 执行 `am start`（不受 Android 10+ 后台启动 Activity 限制，App 在后台/锁屏也能弹出）；
     * 无提权或 am start 失败时退回普通 startActivity（需要 App 正处于前台/可见）。
     * @return 是否已成功发起启动请求
     */
    private suspend fun requestProjectionConsentDialog(): Boolean {
        val component = ComponentName(app, ProjectionConsentActivity::class.java)
        val intent = Intent().setComponent(component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val backend = privilegeManager.backend
        if (backend != null) {
            val r = withContext(Dispatchers.IO) {
                runCatching { backend.exec("am start -n ${component.flattenToShortString()}", 8_000L) }
            }
            val res = r.getOrNull()
            if (res != null && res.success) {
                log.i(TAG, "已通过 ${backend.mode.displayName} 弹出系统投屏确认窗口")
                return true
            }
            log.w(TAG, "通过 ${backend.mode.displayName} 弹出投屏确认窗口失败：${res?.errorSummary ?: r.exceptionOrNull()?.message ?: "未知错误"}，尝试普通方式")
        }
        return runCatching {
            app.startActivity(intent)
            log.i(TAG, "已通过 startActivity 弹出系统投屏确认窗口")
            true
        }.getOrElse {
            log.w(TAG, "无法弹出系统投屏确认窗口：${it.message ?: it.javaClass.simpleName}")
            false
        }
    }

    // ------------------------------------------------------------------
    // 事件接线
    // ------------------------------------------------------------------

    private fun wire() {
        // 终端输出 → 二进制帧 TERMINAL_OUTPUT；退出 → terminal.exit 事件
        terminalManager.remoteSink = object : TerminalManager.RemoteSink {
            override fun onOutput(sessionId: Int, data: ByteArray): Boolean =
                connectionManager.sendBinary(BinaryType.TERMINAL_OUTPUT, 0, sessionId, data)

            override fun onExit(sessionId: Int, exitCode: Int, signal: Int) {
                connectionManager.sendEvent(
                    Msg.TERMINAL_EXIT,
                    JsonCodec.encodePayload(TerminalExitPayload(sessionId = sessionId, exitCode = exitCode, signal = signal)),
                )
            }
        }
        // 输入注入异步失败 → input.error 事件
        inputInjector.onAsyncError = { payload ->
            connectionManager.sendEvent(Msg.INPUT_ERROR, JsonCodec.encodePayload(payload))
        }
        // APK 安装进度 → app.install.progress 事件
        appManager.progressSender = { type, payload -> connectionManager.sendEvent(type, payload) }

        // 服务端二进制帧分发
        connectionManager.binaryFrameHandler = { frame -> handleBinaryFrame(frame) }

        // 连接断开：停止投屏、关闭终端会话、中止传输与安装、重置输入注入器
        appScope.launch {
            connectionManager.state.map { it is ConnectionState.Connected }.distinctUntilChanged().drop(1).collect { connected ->
                if (!connected) onConnectionLost()
            }
        }

        // 提权模式变化：重置输入注入器/终端会话，并重发 device.info
        appScope.launch {
            privilegeManager.state.map { it.mode }.distinctUntilChanged().collect { mode ->
                log.i(TAG, "当前提权模式：${mode.displayName}")
                helperDeployer.invalidate()
                terminalManager.closeAll("提权模式变更为 ${mode.displayName}")
                inputInjector.reset("提权模式变更为 ${mode.displayName}")
                connectionManager.sendDeviceInfoIfConnected(currentDeviceName())
            }
        }
    }

    private fun onConnectionLost() {
        log.i(TAG, "连接已断开，正在清理活跃会话与传输任务")
        terminalManager.closeAll("连接断开")
        screenSessionManager.stopByDisconnect()
        fileTransferManager.cancelAll("连接断开")
        appManager.cancelActiveInstall("连接断开")
        inputInjector.reset("连接断开")
    }

    private fun handleBinaryFrame(frame: BinaryFrame) {
        when (frame.type) {
            BinaryType.TERMINAL_INPUT -> terminalManager.sendInput(frame.channelId, frame.payload)
            BinaryType.FILE_UPLOAD_DATA -> fileTransferManager.onUploadChunk(frame)
            BinaryType.APP_INSTALL_DATA -> appManager.onInstallChunk(frame)
            else -> log.d(TAG, "忽略未处理的二进制帧类型：${BinaryType.name(frame.type)}")
        }
    }

    // ------------------------------------------------------------------
    // 协议处理器注册（与 docs/PROTOCOL.md 一一对应）
    // ------------------------------------------------------------------

    private fun registerHandlers() {
        // ---- 设备信息 / 状态 / 心跳 ----
        router.register(Msg.DEVICE_INFO_GET) {
            JsonCodec.encodePayload(deviceInfoProvider.buildDeviceInfoPayload(currentDeviceName()))
        }
        router.register(Msg.DEVICE_STATUS_GET) {
            JsonCodec.encodePayload(statusCollector.collect())
        }
        router.register(Msg.PING) {
            JsonCodec.encodePayload(PongPayload(ts = System.currentTimeMillis()))
        }

        // ---- 终端 ----
        router.register(Msg.TERMINAL_OPEN) { env ->
            val req = JsonCodec.decodePayload<TerminalOpenPayload>(env.payload)
            val session = terminalManager.open(req.cols, req.rows, req.shell)
            JsonCodec.encodePayload(
                TerminalOpenedPayload(
                    sessionId = session.sessionId,
                    cols = session.cols,
                    rows = session.rows,
                    shell = session.shell,
                    privilegeMode = session.privilegeMode.wire,
                )
            )
        }
        router.register(Msg.TERMINAL_RESIZE) { env ->
            val req = JsonCodec.decodePayload<TerminalResizePayload>(env.payload)
            if (!terminalManager.resize(req.sessionId, req.cols, req.rows)) {
                throw ProtocolException(ErrorCode.SESSION_NOT_FOUND, "终端会话不存在：${req.sessionId}")
            }
            null
        }
        router.register(Msg.TERMINAL_CLOSE) { env ->
            val req = JsonCodec.decodePayload<TerminalClosePayload>(env.payload)
            if (!terminalManager.close(req.sessionId)) {
                throw ProtocolException(ErrorCode.SESSION_NOT_FOUND, "终端会话不存在：${req.sessionId}")
            }
            null
        }

        // ---- 投屏 ----
        router.register(Msg.SCREEN_START) { env ->
            val req = JsonCodec.decodePayload<ScreenStartPayload>(env.payload)
            JsonCodec.encodePayload(screenSessionManager.start(req))
        }
        router.register(Msg.SCREEN_STOP) { env ->
            val req = JsonCodec.decodePayload<ScreenStopPayload>(env.payload)
            screenSessionManager.stop(req.streamId)
            null
        }
        router.register(Msg.SCREEN_KEYFRAME) { env ->
            val req = JsonCodec.decodePayload<ScreenKeyframePayload>(env.payload)
            screenSessionManager.requestKeyframe(req.streamId)
            null
        }

        // ---- 输入注入 ----
        router.register(Msg.INPUT_TOUCH) { env ->
            val req = JsonCodec.decodePayload<TouchPayload>(env.payload)
            inputInjector.enqueueTouch(req.action, req.x, req.y)
            JsonCodec.encodePayload(TouchAckPayload(queued = true))
        }
        router.register(Msg.INPUT_TAP) { env ->
            val req = JsonCodec.decodePayload<TapPayload>(env.payload)
            val r = inputInjector.tap(req.x, req.y, req.durationMs)
            ensureShellOk(r, "点击")
            JsonCodec.encodePayload(InputResultPayload(output = r.stdout.trim().takeIf { it.isNotEmpty() }))
        }
        router.register(Msg.INPUT_SWIPE) { env ->
            val req = JsonCodec.decodePayload<SwipePayload>(env.payload)
            val r = inputInjector.swipe(req.x1, req.y1, req.x2, req.y2, req.durationMs)
            ensureShellOk(r, "滑动")
            JsonCodec.encodePayload(InputResultPayload(output = r.stdout.trim().takeIf { it.isNotEmpty() }))
        }
        router.register(Msg.INPUT_TEXT) { env ->
            val req = JsonCodec.decodePayload<TextPayload>(env.payload)
            val r = inputInjector.text(req.text)
            ensureShellOk(r, "文本输入")
            JsonCodec.encodePayload(InputResultPayload(output = r.stdout.trim().takeIf { it.isNotEmpty() }))
        }
        router.register(Msg.INPUT_KEY) { env ->
            val req = JsonCodec.decodePayload<KeyPayload>(env.payload)
            val r = inputInjector.key(req.key)
            ensureShellOk(r, "按键")
            JsonCodec.encodePayload(InputResultPayload(key = req.key))
        }

        // ---- 文件 ----
        router.register(Msg.FILE_LIST) { env ->
            JsonCodec.encodePayload(fileManager.list(JsonCodec.decodePayload<FileListPayload>(env.payload)))
        }
        router.register(Msg.FILE_STAT) { env ->
            JsonCodec.encodePayload(fileManager.stat(JsonCodec.decodePayload<FileStatPayload>(env.payload)))
        }
        router.register(Msg.FILE_MKDIR) { env ->
            JsonCodec.encodePayload(fileManager.mkdir(JsonCodec.decodePayload<FileMkdirPayload>(env.payload)))
        }
        router.register(Msg.FILE_RENAME) { env ->
            JsonCodec.encodePayload(fileManager.rename(JsonCodec.decodePayload<FileRenamePayload>(env.payload)))
        }
        router.register(Msg.FILE_DELETE) { env ->
            JsonCodec.encodePayload(fileManager.delete(JsonCodec.decodePayload<FileDeletePayload>(env.payload)))
        }
        router.registerOutcome(Msg.FILE_DOWNLOAD_START) { env ->
            fileTransferManager.startDownload(JsonCodec.decodePayload<FileDownloadStartPayload>(env.payload))
        }
        router.register(Msg.FILE_DOWNLOAD_CANCEL) { env ->
            val req = JsonCodec.decodePayload<FileDownloadCancelPayload>(env.payload)
            fileTransferManager.cancelDownload(req)
            null
        }
        router.registerOutcome(Msg.FILE_UPLOAD_START) { env ->
            fileTransferManager.startUpload(JsonCodec.decodePayload<FileUploadStartPayload>(env.payload))
        }
        router.register(Msg.FILE_UPLOAD_COMPLETE) { env ->
            JsonCodec.encodePayload(fileTransferManager.completeUpload(JsonCodec.decodePayload<FileUploadCompletePayload>(env.payload)))
        }
        router.register(Msg.FILE_UPLOAD_CANCEL) { env ->
            fileTransferManager.cancelUpload(JsonCodec.decodePayload<FileUploadCancelPayload>(env.payload))
            null
        }

        // ---- 应用管理 ----
        router.register(Msg.APP_LIST) { env ->
            JsonCodec.encodePayload(appManager.list(JsonCodec.decodePayload<AppListPayload>(env.payload)))
        }
        router.registerOutcome(Msg.APP_INSTALL_START) { env ->
            appManager.startInstall(JsonCodec.decodePayload<AppInstallStartPayload>(env.payload))
        }
        router.register(Msg.APP_INSTALL_COMPLETE) { env ->
            JsonCodec.encodePayload(appManager.completeInstall(JsonCodec.decodePayload<AppInstallCompletePayload>(env.payload)))
        }
        router.register(Msg.APP_INSTALL_CANCEL) { env ->
            appManager.cancelInstall(JsonCodec.decodePayload<AppInstallCancelPayload>(env.payload))
            null
        }
        router.register(Msg.APP_UNINSTALL) { env ->
            JsonCodec.encodePayload(appManager.uninstall(JsonCodec.decodePayload<AppUninstallPayload>(env.payload)))
        }
        router.register(Msg.APP_FORCE_STOP) { env ->
            JsonCodec.encodePayload(appManager.forceStop(JsonCodec.decodePayload<AppPackagePayload>(env.payload)))
        }
        router.register(Msg.APP_LAUNCH) { env ->
            JsonCodec.encodePayload(appManager.launch(JsonCodec.decodePayload<AppLaunchPayload>(env.payload)))
        }
        router.register(Msg.APP_SET_ENABLED) { env ->
            JsonCodec.encodePayload(appManager.setEnabled(JsonCodec.decodePayload<AppSetEnabledPayload>(env.payload)))
        }
    }

    private fun ensureShellOk(r: ShellResult, action: String) {
        if (r.success) return
        val detail = r.combined.trim().ifEmpty { if (r.timedOut) "命令执行超时" else "exit=${r.exitCode}" }
        throw ProtocolException(ErrorCode.INPUT_FAILED, "${action}失败：$detail")
    }

    // ------------------------------------------------------------------
    // 供 UI 调试页使用：本地 PTY 会话
    // ------------------------------------------------------------------

    private var debugSessionId: Int = -1

    suspend fun openDebugSession(cols: Int = 80, rows: Int = 24): Int {
        val session = terminalManager.open(cols, rows, null, local = true)
        debugSessionId = session.sessionId
        return session.sessionId
    }

    fun sendDebugInput(text: String) {
        if (debugSessionId > 0) terminalManager.sendInput(debugSessionId, text.toByteArray(Charsets.UTF_8))
    }

    fun resizeDebugSession(cols: Int, rows: Int) {
        if (debugSessionId > 0) runCatching { terminalManager.resize(debugSessionId, cols, rows) }
    }

    fun closeDebugSession() {
        if (debugSessionId > 0) {
            terminalManager.close(debugSessionId)
            debugSessionId = -1
        }
    }

    companion object {
        private const val TAG = "AppGraph"
    }
}