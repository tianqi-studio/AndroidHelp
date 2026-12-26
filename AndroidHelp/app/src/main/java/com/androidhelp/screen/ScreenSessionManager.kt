package com.androidhelp.screen

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.androidhelp.connection.Transport
import com.androidhelp.data.AppSettings
import com.androidhelp.data.SettingsRepository
import com.androidhelp.log.LogRepository
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.JsonCodec
import com.androidhelp.protocol.Msg
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.protocol.ScreenConfigPayload
import com.androidhelp.protocol.ScreenStartPayload
import com.androidhelp.protocol.ScreenStartedPayload
import com.androidhelp.protocol.ScreenStoppedPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

/**
 * 投屏会话协调器：连接协议层（screen.start/stop/keyframe 请求、二进制帧）、
 * 界面授权令牌（MediaProjection resultCode + Intent）与 [ScreenCaptureService]。
 *
 * 状态机：Idle →（用户授权）PermissionReady →（控制端 screen.start）Starting → Running
 *        →（停止/系统停止/错误/断线）Idle / Error。
 *
 * 自动弹窗：收到 screen.start 时若还没有可用令牌，会调用 [launchProjectionConsent] 在手机端拉起
 * 系统投屏确认窗口（MediaProjection consent），用户点「允许」后自动继续本次投屏；点「拒绝」/超时则返回
 * E_SCREEN_PERMISSION_REQUIRED。用户也可以提前在「权限」页点「授权投屏」预授权一次。
 */
class ScreenSessionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val log: LogRepository,
    private val settingsRepository: SettingsRepository,
    private val transportProvider: () -> Transport,
    private val launchProjectionConsent: suspend () -> Boolean = { false },
) {
    private val appContext = context.applicationContext

    data class ProjectionToken(val resultCode: Int, val data: Intent)
    data class StartRequest(val token: ProjectionToken, val params: ScreenCaptureParams, val streamId: Int)

    sealed interface UiState {
        data object Idle : UiState
        data object PermissionReady : UiState
        data object Starting : UiState
        data class Running(
            val streamId: Int,
            val width: Int,
            val height: Int,
            val bitRate: Int,
            val frameRate: Int,
        ) : UiState

        data class Error(val message: String) : UiState
    }

    private val _uiState = MutableStateFlow<UiState>(UiState.Idle)
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    private val streamIds = AtomicInteger(1)

    @Volatile private var pendingToken: ProjectionToken? = null
    @Volatile private var pendingStart: StartRequest? = null

    /** screen.start 触发自动弹窗时，等待用户确认系统投屏授权的结果（token / null=拒绝） */
    @Volatile private var awaitingPermission: CompletableDeferred<ProjectionToken?>? = null
    @Volatile private var engine: ScreenCaptureEngine? = null
    @Volatile private var startDeferred: CompletableDeferred<ScreenStartedPayload>? = null
    @Volatile private var currentStreamId: Int = 0
    @Volatile private var lastFrameDropLogAt: Long = 0L
    @Volatile private var droppedFrames: Long = 0L

    private fun setState(state: UiState) {
        _uiState.value = state
        _activeCount.value = if (state is UiState.Starting || state is UiState.Running) 1 else 0
    }

    // ------------------------------------------------------------------
    // 授权令牌（由 MainActivity 的 MediaProjection 授权回调调用）
    // ------------------------------------------------------------------

    /**
     * 用户完成系统投屏授权弹窗后调用（提前点「授权投屏」或自动弹窗都会走这里）：
     * 若当前有 screen.start 请求正在等待授权，则直接把令牌交给它继续启动投屏；否则暂存为预授权令牌。
     */
    fun onPermissionGranted(resultCode: Int, data: Intent?) {
        val awaiting = awaitingPermission
        if (resultCode == Activity.RESULT_OK && data != null) {
            val token = ProjectionToken(resultCode, data)
            if (awaiting != null && !awaiting.isCompleted) {
                awaiting.complete(token)
                log.i(TAG, "已获得投屏授权令牌（用于本次控制端投屏请求；Android 14+ 每次授权只可用于一次投屏会话）")
            } else {
                pendingToken = token
                val st = _uiState.value
                if (st is UiState.Idle || st is UiState.Error || st is UiState.PermissionReady) {
                    setState(UiState.PermissionReady)
                }
                log.i(TAG, "已获得投屏授权令牌（Android 14+：每次授权只可用于一次投屏会话）")
            }
        } else {
            log.w(TAG, "用户取消了投屏授权")
            if (awaiting != null && !awaiting.isCompleted) awaiting.complete(null)
        }
    }

    // ------------------------------------------------------------------
    // 协议层入口
    // ------------------------------------------------------------------

    /** 处理 screen.start 请求，挂起直到投屏管线就绪或失败。 */
    suspend fun start(request: ScreenStartPayload): ScreenStartedPayload {
        if (engine != null || pendingStart != null || awaitingPermission != null) {
            throw ProtocolException(ErrorCode.SCREEN_ALREADY_RUNNING, "投屏会话已在进行中")
        }
        val settings = settingsRepository.settings.first()
        val scale = (request.scale ?: settings.screenScale).trim().lowercase()
        if (scale !in AppSettings.SCREEN_SCALES) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "不支持的 scale：$scale（可选 original / 1080p / 720p）")
        }
        val bitRate = (request.bitRate ?: (settings.screenBitRateKbps * 1000)).coerceIn(100_000, 50_000_000)
        val frameRate = (request.frameRate ?: settings.screenFrameRate).coerceIn(5, 60)
        val params = ScreenCaptureParams(scale, bitRate, frameRate)

        // 优先使用已有令牌（权限页预授权）；没有令牌时自动弹出系统投屏确认窗口，等用户点「允许」后继续
        val token = pendingToken ?: awaitProjectionConsent()

        val sid = streamIds.getAndIncrement()
        val deferred = CompletableDeferred<ScreenStartedPayload>()
        pendingToken = null // 令牌一次性交给本次会话，无论成败都不再复用
        pendingStart = StartRequest(token, params, sid)
        startDeferred = deferred
        currentStreamId = sid
        setState(UiState.Starting)
        log.i(TAG, "准备启动投屏：streamId=$sid scale=$scale bitRate=$bitRate frameRate=$frameRate")

        try {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_START),
            )
            return withTimeout(START_TIMEOUT_MS) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            val pe = ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, "启动投屏超时（${START_TIMEOUT_MS / 1000} 秒）")
            abortPendingStart(pe)
            throw pe
        } catch (e: ProtocolException) {
            throw e
        } catch (e: Exception) {
            val pe = ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, e.message ?: "启动投屏失败")
            abortPendingStart(pe)
            throw pe
        } finally {
            if (startDeferred === deferred) startDeferred = null
        }
    }

    /**
     * 控制端发来 screen.start 但手机端尚无可用投屏令牌时：拉起手机端的系统投屏确认窗口并挂起等待结果。
     * 用户点「允许」→ 返回一次性令牌；点「拒绝」/ 取消 / 超时 / 无法弹窗 → 抛 E_SCREEN_PERMISSION_REQUIRED。
     */
    private suspend fun awaitProjectionConsent(): ProjectionToken {
        val deferred = CompletableDeferred<ProjectionToken?>()
        awaitingPermission = deferred
        log.i(TAG, "收到控制端投屏请求（screen.start），当前没有可用投屏授权：正在手机端弹出系统投屏确认窗口，等待用户点击「允许」…")
        try {
            val launched = try {
                launchProjectionConsent()
            } catch (e: Exception) {
                log.w(TAG, "拉起投屏确认窗口异常：${e.message}")
                false
            }
            if (!launched) {
                throw ProtocolException(
                    ErrorCode.SCREEN_PERMISSION_REQUIRED,
                    "无法自动弹出投屏确认窗口：请打开 AndroidHelp App，在「权限」页点击「授权投屏」后重试",
                )
            }
            val token = withTimeout(PERMISSION_WAIT_TIMEOUT_MS) { deferred.await() }
                ?: throw ProtocolException(ErrorCode.SCREEN_PERMISSION_REQUIRED, "用户拒绝了投屏授权（已取消系统确认窗口）")
            log.i(TAG, "用户已在手机上允许投屏授权，继续启动投屏")
            return token
        } catch (e: TimeoutCancellationException) {
            throw ProtocolException(
                ErrorCode.SCREEN_PERMISSION_REQUIRED,
                "等待手机端确认投屏授权超时（${PERMISSION_WAIT_TIMEOUT_MS / 1000} 秒），请在手机上点击「允许」后重试",
            )
        } finally {
            if (awaitingPermission === deferred) awaitingPermission = null
        }
    }

    /** 处理 screen.stop 请求。 */
    suspend fun stop(requestedStreamId: Int?): Boolean {
        val sid = currentStreamId
        if (requestedStreamId != null && requestedStreamId != sid) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "streamId 不匹配：当前会话为 $sid")
        }
        val eng = engine
        if (eng == null) {
            if (pendingStart != null) {
                val pe = ProtocolException(ErrorCode.CANCELLED, "投屏尚未启动完成，已取消")
                abortPendingStart(pe)
                throw pe
            }
            val awaiting = awaitingPermission
            if (awaiting != null) {
                val pe = ProtocolException(ErrorCode.CANCELLED, "等待用户确认投屏授权期间被控制端取消")
                awaitingPermission = null
                if (!awaiting.isCompleted) awaiting.completeExceptionally(pe)
                throw pe
            }
            throw ProtocolException(ErrorCode.SCREEN_NOT_RUNNING, "当前没有正在进行的投屏会话")
        }
        engine = null
        withContext(Dispatchers.IO) { runCatching { eng.stop() } }
        finishSession(sid, "requested", null)
        return true
    }

    /** 处理 screen.keyframe 请求。 */
    fun requestKeyframe(requestedStreamId: Int?) {
        val eng = engine ?: throw ProtocolException(ErrorCode.SCREEN_NOT_RUNNING, "当前没有正在进行的投屏会话")
        if (requestedStreamId != null && requestedStreamId != currentStreamId) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "streamId 不匹配：当前会话为 $currentStreamId")
        }
        eng.requestKeyFrame()
    }

    // ------------------------------------------------------------------
    // 服务回调（同进程直接调用）
    // ------------------------------------------------------------------

    /** 由 ScreenCaptureService 在 startForeground 成功后（IO 线程）调用。 */
    fun onServiceReadyToStart() {
        val req = pendingStart
        if (req == null) {
            log.w(TAG, "投屏服务收到启动指令但没有待处理的启动请求，停止服务")
            stopScreenService()
            return
        }
        pendingStart = null
        val eng = ScreenCaptureEngine(appContext, log, req.streamId, req.params, engineListener)
        try {
            val result = eng.start(req.token.resultCode, req.token.data)
            engine = eng
            setState(UiState.Running(result.streamId, result.width, result.height, result.bitRate, result.frameRate))
            startDeferred?.complete(result)
            log.i(
                TAG,
                "投屏已启动：streamId=${result.streamId} ${result.width}x${result.height}@${result.frameRate}fps ${result.bitRate / 1000}kbps",
            )
        } catch (e: Exception) {
            runCatching { eng.stop() }
            val pe = if (e is ProtocolException) e else ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, e.message ?: "启动投屏失败")
            log.e(TAG, "启动投屏失败：${pe.code} ${pe.message}")
            setState(UiState.Error(pe.message ?: "启动投屏失败"))
            startDeferred?.completeExceptionally(pe)
            stopScreenService()
        }
    }

    fun onForegroundStartFailed(reason: String) {
        val pe = ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, reason)
        log.e(TAG, reason)
        pendingStart = null
        setState(UiState.Error(reason))
        startDeferred?.completeExceptionally(pe)
    }

    /** 通知栏「停止投屏」按钮。 */
    fun stopByNotification() {
        val eng = engine
        engine = null
        if (eng != null) runCatching { eng.stop() }
        finishSession(currentStreamId, "user", "用户从通知栏停止了投屏")
    }

    /** WebSocket 连接断开时调用：停止投屏、取消等待中的授权弹窗并作废一次性授权令牌。 */
    fun stopByDisconnect() {
        val eng = engine
        val pending = pendingStart
        val awaiting = awaitingPermission
        if (eng == null && pending == null && awaiting == null) return
        engine = null
        pendingStart = null
        awaitingPermission = null
        if (eng != null) runCatching { eng.stop() }
        if (awaiting != null && !awaiting.isCompleted) {
            awaiting.completeExceptionally(ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, "连接已断开，已取消等待投屏授权"))
        }
        if (eng == null && pending == null) {
            log.i(TAG, "连接断开，已取消等待中的投屏授权确认")
            return
        }
        val sid = currentStreamId
        val def = startDeferred
        startDeferred = null
        pendingToken = null
        if (def != null && !def.isCompleted) {
            def.completeExceptionally(ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, "连接已断开，投屏会话已结束"))
        }
        setState(UiState.Idle)
        log.i(TAG, "连接断开，已停止投屏会话 #$sid（Android 14+ 需用户重新授权后才能再次投屏）")
        stopScreenService()
    }

    /** ScreenCaptureService.onDestroy 回调；若会话仍活跃说明服务被系统/异常终止。 */
    fun onServiceDestroyed() {
        val eng = engine
        val pending = pendingStart
        if (eng == null && pending == null) return
        engine = null
        pendingStart = null
        val sid = currentStreamId
        scope.launch(Dispatchers.IO) {
            if (eng != null) runCatching { eng.stop() }
            finishSession(sid, "error", "投屏服务被系统或异常终止")
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun abortPendingStart(error: ProtocolException) {
        pendingStart = null
        val def = startDeferred
        startDeferred = null
        if (def != null && !def.isCompleted) def.completeExceptionally(error)
        setState(UiState.Error(error.message ?: "启动投屏失败"))
        stopScreenService()
    }

    private fun finishSession(sid: Int, reason: String, message: String?, errorCode: String? = null) {
        pendingToken = null // 一次性令牌已被消费（或作废），需要用户重新授权
        pendingStart = null
        val def = startDeferred
        startDeferred = null
        if (def != null && !def.isCompleted) {
            def.completeExceptionally(ProtocolException(errorCode ?: ErrorCode.CANCELLED, message ?: "投屏会话已结束"))
        }
        setState(if (reason == "error") UiState.Error(message ?: "投屏异常结束") else UiState.Idle)
        val transport = transportProvider()
        if (transport.connected) {
            transport.sendEvent(
                Msg.SCREEN_STOPPED,
                JsonCodec.encodePayload(ScreenStoppedPayload(streamId = sid, reason = reason, message = message)),
            )
        }
        log.i(TAG, "投屏会话 #$sid 已结束（reason=$reason${message?.let { "，$it" } ?: ""}）")
        stopScreenService()
    }

    private fun stopScreenService() {
        runCatching { appContext.stopService(Intent(appContext, ScreenCaptureService::class.java)) }
    }

    private val engineListener = object : ScreenCaptureEngine.Listener {
        override fun onFrame(type: Int, flags: Int, payload: ByteArray) {
            val ok = transportProvider().sendBinary(type, flags, currentStreamId, payload)
            if (!ok) {
                droppedFrames++
                val now = System.currentTimeMillis()
                if (now - lastFrameDropLogAt > 3000L) {
                    lastFrameDropLogAt = now
                    log.w(TAG, "投屏帧发送失败（未连接或发送队列拥塞），已丢弃 $droppedFrames 帧")
                }
            }
        }

        override fun onConfigChanged(width: Int, height: Int, rotation: Int, bitRate: Int, frameRate: Int) {
            val sid = currentStreamId
            setState(UiState.Running(sid, width, height, bitRate, frameRate))
            transportProvider().sendEvent(
                Msg.SCREEN_CONFIG,
                JsonCodec.encodePayload(
                    ScreenConfigPayload(
                        streamId = sid,
                        width = width,
                        height = height,
                        rotation = rotation,
                        bitRate = bitRate,
                        frameRate = frameRate,
                    )
                ),
            )
            log.i(TAG, "已通知对端新的投屏尺寸：${width}x${height} rotation=$rotation")
        }

        override fun onStoppedBySystem(message: String?) {
            engine = null
            finishSession(currentStreamId, "user", message ?: "系统或用户停止了屏幕共享")
        }

        override fun onError(code: String, message: String) {
            engine = null
            finishSession(currentStreamId, "error", message, code)
        }
    }

    companion object {
        private const val TAG = "ScreenSession"
        private const val START_TIMEOUT_MS = 15_000L

        /** screen.start 自动弹出系统投屏确认窗口后，等待用户点「允许/拒绝」的最长时间 */
        private const val PERMISSION_WAIT_TIMEOUT_MS = 60_000L
    }
}