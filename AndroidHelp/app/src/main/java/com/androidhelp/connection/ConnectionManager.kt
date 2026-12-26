package com.androidhelp.connection

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import com.androidhelp.BuildConfig
import com.androidhelp.data.SettingsRepository
import com.androidhelp.log.LogRepository
import com.androidhelp.protocol.BinaryFrame
import com.androidhelp.protocol.DeviceInfoPayload
import com.androidhelp.protocol.DeviceStatusPayload
import com.androidhelp.protocol.Envelope
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.HelloAckPayload
import com.androidhelp.protocol.JsonCodec
import com.androidhelp.protocol.MessageIds
import com.androidhelp.protocol.Msg
import com.androidhelp.protocol.PingPayload
import com.androidhelp.protocol.PongPayload
import com.androidhelp.protocol.Protocol
import com.androidhelp.protocol.ProtocolException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.random.Random

/**
 * 连接管理器：OkHttp WebSocket 客户端、握手、心跳、指数退避重连、网络恢复立即重连、
 * 请求分发（交给 [RequestRouter]）与二进制帧分发（通过 [binaryFrameHandler] 交给业务模块）。
 *
 * - 只作为 WebSocket 客户端出站连接，不监听任何端口；
 * - Token 只放在 Authorization 请求头中，绝不拼进 URL；
 * - 同一时刻只允许一条活跃连接（重复 connect 会被忽略并记日志）。
 */
class ConnectionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val log: LogRepository,
    private val settingsRepository: SettingsRepository,
    private val router: RequestRouter,
    private val deviceInfoProvider: DeviceInfoProvider,
    private val statusProvider: suspend () -> DeviceStatusPayload,
) : Transport {

    private val appContext = context.applicationContext
    private val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)   // WebSocket 长连接不设读超时
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(Protocol.DEFAULT_HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS) // WS 协议层 ping 兜底
        .retryOnConnectionFailure(true)
        .build()

    private val connectLock = Mutex()
    private val stateLock = Any()

    @Volatile
    private var desiredConnected = false

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var currentUrl: String = ""

    /** 连接代数：每次发起新连接/断开时自增，旧 socket 的迟到回调凭此丢弃 */
    @Volatile
    private var generation = 0

    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var statusJob: Job? = null
    private var pendingPong: CompletableDeferred<Unit>? = null
    private var backoffAttempt = 0
    private var lastDisconnectReason: String? = null

    @Volatile
    private var serverHeartbeatIntervalMs: Long = Protocol.DEFAULT_HEARTBEAT_INTERVAL_MS

    /** 二进制帧处理器（由 AppGraph 注入，按 type 分发给 terminal / file / app 等模块） */
    @Volatile
    var binaryFrameHandler: ((BinaryFrame) -> Unit)? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            log.d(TAG, "系统网络回调：网络可用")
            onNetworkAvailable()
        }
    }

    init {
        try {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        } catch (e: Exception) {
            log.w(TAG, "注册网络监听失败：${e.message}")
        }
    }

    override val connected: Boolean get() = _state.value is ConnectionState.Connected

    // ------------------------------------------------------------------
    // 对外控制
    // ------------------------------------------------------------------

    /** 用户点击「连接」：重置退避并立即连接。 */
    fun connect() {
        desiredConnected = true
        reconnectJob?.cancel()
        backoffAttempt = 0
        scope.launch { connectNow(resetBackoff = true) }
    }

    /** 用户点击「断开」：停止自动重连并关闭当前 WebSocket。 */
    fun disconnect() {
        desiredConnected = false
        reconnectJob?.cancel()
        reconnectJob = null
        val old: WebSocket?
        synchronized(stateLock) {
            generation++
            old = webSocket
            webSocket = null
            cancelBackgroundJobsLocked()
        }
        runCatching { old?.close(1000, "client disconnect") }
        _state.value = ConnectionState.Disconnected
        log.i(TAG, "已断开连接")
    }

    /** 通知栏/UI 的「重连」：无论之前是否主动断开，都重新发起连接。 */
    fun reconnect() {
        desiredConnected = true
        reconnectJob?.cancel()
        backoffAttempt = 0
        val old: WebSocket?
        synchronized(stateLock) {
            generation++
            old = webSocket
            webSocket = null
            cancelBackgroundJobsLocked()
        }
        runCatching { old?.cancel() }
        _state.value = ConnectionState.Disconnected
        scope.launch { connectNow(resetBackoff = true) }
    }

    /** 权限模式/设备信息变化时，若已连接则补发一条 device.info 事件。 */
    fun sendDeviceInfoIfConnected(deviceName: String) {
        if (!connected) return
        val payload = deviceInfoProvider.buildDeviceInfoPayload(deviceName)
        sendEvent(Msg.DEVICE_INFO, JsonCodec.encodePayload(payload))
    }

    /** 服务销毁时调用：释放 WebSocket、取消任务、注销网络监听。 */
    fun shutdown() {
        desiredConnected = false
        reconnectJob?.cancel()
        reconnectJob = null
        val old: WebSocket?
        synchronized(stateLock) {
            generation++
            old = webSocket
            webSocket = null
            cancelBackgroundJobsLocked()
        }
        runCatching { old?.cancel() }
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        _state.value = ConnectionState.Disconnected
        log.i(TAG, "连接管理器已关闭")
    }

    // ------------------------------------------------------------------
    // 连接流程
    // ------------------------------------------------------------------

    private suspend fun connectNow(resetBackoff: Boolean) {
        if (!connectLock.tryLock()) {
            log.d(TAG, "已有连接流程在进行中，忽略重复连接请求")
            return
        }
        try {
            val st = _state.value
            if (st is ConnectionState.Connected || st is ConnectionState.Connecting) {
                log.d(TAG, "当前状态为 ${st.title}，忽略重复连接请求")
                return
            }
            val settings = settingsRepository.settings.first()
            val rawUrl = settings.serverUrl.trim()
            if (rawUrl.isEmpty()) {
                failPermanent("", "请先在「设置」中填写服务器地址")
                return
            }
            val endpoint = try {
                ServerEndpoint.normalize(rawUrl, settings.allowInsecureWs)
            } catch (e: EndpointException) {
                failPermanent(rawUrl, e.message ?: "服务器地址无效")
                return
            }
            val url = endpoint.wsUrl
            currentUrl = url
            if (resetBackoff) backoffAttempt = 0
            serverHeartbeatIntervalMs = Protocol.DEFAULT_HEARTBEAT_INTERVAL_MS
            _state.value = ConnectionState.Connecting(url)

            val gen: Int
            val socket: WebSocket
            synchronized(stateLock) {
                generation++
                gen = generation
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", "AndroidHelp/${BuildConfig.VERSION_NAME}")
                if (settings.token.isNotEmpty()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                val request = reqBuilder.build()
                socket = client.newWebSocket(request, Listener(gen, url))
                webSocket = socket
            }
            log.i(TAG, "正在连接 $url（${if (settings.token.isNotEmpty()) "已携带 Bearer Token" else "无 Token"}）")
        } catch (e: Exception) {
            log.e(TAG, "发起连接异常：${e.javaClass.simpleName}: ${e.message}")
            scheduleReconnectAfterFailure("发起连接异常：${e.message}")
        } finally {
            connectLock.unlock()
        }
    }

    private inner class Listener(private val gen: Int, private val url: String) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (gen != generation) {
                runCatching { webSocket.close(1000, null) }
                return
            }
            scope.launch {
                backoffAttempt = 0
                _state.value = ConnectionState.Connected(url, System.currentTimeMillis())
                log.i(TAG, "WebSocket 已连接：$url（HTTP ${response.code}）")
                // 握手：第一条业务消息 hello（服务端用 hello.ack 响应）
                val settings = runCatching { settingsRepository.settings.first() }.getOrNull()
                val info: DeviceInfoPayload = deviceInfoProvider.buildDeviceInfoPayload(settings?.deviceName ?: "")
                val sent = sendEnvelope(
                    Envelope(
                        id = MessageIds.next("hello"),
                        type = Msg.HELLO,
                        ts = System.currentTimeMillis(),
                        payload = JsonCodec.encodePayload(info),
                    )
                )
                if (!sent) log.w(TAG, "hello 发送失败（连接可能已关闭）")
                startHeartbeat(gen)
                startStatusReporting(gen)
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen != generation) return
            handleTextMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (gen != generation) return
            val raw = bytes.toByteArray()
            if (raw.size > Protocol.MAX_BINARY_FRAME_BYTES) {
                log.w(TAG, "忽略超过上限的二进制帧（${raw.size} 字节）")
                return
            }
            val frame = BinaryFrame.decode(raw)
            if (frame == null) {
                log.w(TAG, "收到畸形二进制帧（${raw.size} 字节），已忽略")
                return
            }
            binaryFrameHandler?.invoke(frame)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (gen != generation) return
            log.i(TAG, "服务端请求关闭连接：code=$code reason=$reason")
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (gen != generation) return
            log.i(TAG, "连接已关闭：code=$code reason=$reason")
            handleDisconnect(webSocket, gen, "连接已关闭（code=$code）")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (gen != generation) return
            val httpCode = response?.code
            if (httpCode == 401 || httpCode == 403) {
                val msg = "鉴权失败（HTTP $httpCode），请检查 Token 是否正确"
                log.e(TAG, msg)
                desiredConnected = false
                synchronized(stateLock) {
                    if (generation == gen) {
                        generation++
                        this@ConnectionManager.webSocket = null
                        cancelBackgroundJobsLocked()
                    }
                }
                _state.value = ConnectionState.Failed(url, msg, permanent = true, authFailure = true)
                return
            }
            val reason = when {
                httpCode != null -> "HTTP $httpCode${response.message.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""}"
                t is java.net.UnknownHostException -> "无法解析主机名：${t.message ?: url}"
                t is java.net.ConnectException -> "无法连接到服务器：${t.message ?: "连接被拒绝"}"
                t is java.net.SocketTimeoutException -> "连接超时"
                t is javax.net.ssl.SSLException -> "TLS/SSL 握手失败：${t.message ?: "证书不受信任"}"
                else -> t.message ?: t.javaClass.simpleName
            }
            log.w(TAG, "连接失败或中断：$reason")
            handleDisconnect(webSocket, gen, reason)
        }
    }

    private fun cancelBackgroundJobsLocked() {
        heartbeatJob?.cancel(); heartbeatJob = null
        statusJob?.cancel(); statusJob = null
        pendingPong?.cancel(); pendingPong = null
    }

    private fun handleTextMessage(text: String) {
        if (text.length > Protocol.MAX_TEXT_FRAME_BYTES) {
            log.w(TAG, "忽略超过上限的文本帧（${text.length} 字符）")
            return
        }
        val env: Envelope = try {
            JsonCodec.decodeEnvelope(text)
        } catch (e: ProtocolException) {
            log.w(TAG, "收到无法解析的文本帧：${e.message}")
            return
        }
        if (env.version > Protocol.VERSION) {
            log.w(TAG, "收到更高协议版本的消息（version=${env.version}，本端 ${Protocol.VERSION}），按兼容方式处理")
        }
        when {
            env.type == Msg.PONG -> handlePong(env)
            env.type == Msg.HELLO_ACK -> handleHelloAck(env)
            env.type == Msg.PING -> {
                // 服务端主动 ping：回一条 pong，并带回请求 id
                sendEnvelope(
                    Envelope(
                        id = MessageIds.next("pong"),
                        type = Msg.PONG,
                        reqId = env.id,
                        ts = System.currentTimeMillis(),
                        ok = true,
                        payload = JsonCodec.encodePayload(PongPayload(ts = System.currentTimeMillis())),
                    )
                )
            }
            env.reqId == null && env.ok == null -> {
                // 服务端 -> 客户端 的请求
                log.d(TAG, "收到请求：${env.type}（id=${env.id}）")
                scope.launch {
                    val result = router.dispatch(env)
                    val resp = result.response
                    if (resp.ok == false) {
                        log.w(TAG, "请求 ${env.type} 返回错误：${resp.error?.code} ${resp.error?.message}")
                    } else {
                        log.d(TAG, "请求 ${env.type} 已响应")
                    }
                    // 先把响应文本帧交给 OkHttp 发送队列（同步入队，保证顺序），再执行“响应后动作”
                    val sent = sendEnvelope(resp)
                    if (sent) {
                        runCatching { result.afterResponse?.invoke() }
                            .onFailure { log.e(TAG, "请求 ${env.type} 的响应后动作异常：${it.message}") }
                    } else {
                        log.w(TAG, "请求 ${env.type} 的响应发送失败（连接已断开）")
                    }
                }
            }
            else -> log.d(TAG, "收到未配对的消息：type=${env.type} reqId=${env.reqId} ok=${env.ok}")
        }
    }

    private fun handleHelloAck(env: Envelope) {
        if (env.ok == false) {
            val code = env.error?.code ?: ErrorCode.INTERNAL
            val message = env.error?.message ?: "服务端拒绝握手"
            log.e(TAG, "握手被拒绝：$code $message")
            desiredConnected = false
            val old: WebSocket?
            synchronized(stateLock) {
                generation++
                old = webSocket
                webSocket = null
                cancelBackgroundJobsLocked()
            }
            runCatching { old?.close(1000, "handshake rejected") }
            _state.value = ConnectionState.Failed(
                currentUrl,
                "握手被拒绝：$code $message",
                permanent = true,
                authFailure = code == ErrorCode.AUTH_FAILED,
            )
            return
        }
        val ack: HelloAckPayload? = runCatching { JsonCodec.decodePayload<HelloAckPayload>(env.payload) }.getOrNull()
        if (ack?.heartbeatIntervalMs != null) {
            val interval = ack.heartbeatIntervalMs.toLong()
            if (interval in 5_000L..120_000L) {
                serverHeartbeatIntervalMs = interval
            }
        }
        log.i(TAG, "握手成功：server=${ack?.serverVersion ?: "unknown"}，heartbeat=${serverHeartbeatIntervalMs}ms")
    }

    private fun handlePong(env: Envelope) {
        pendingPong?.complete(Unit)
        log.d(TAG, "收到 pong（reqId=${env.reqId}）")
    }

    private fun startHeartbeat(gen: Int) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && gen == generation) {
                delay(serverHeartbeatIntervalMs.coerceIn(5_000L, 120_000L))
                if (gen != generation) break
                val deferred = CompletableDeferred<Unit>()
                pendingPong = deferred
                val sent = sendEnvelope(
                    Envelope(
                        id = MessageIds.next("ping"),
                        type = Msg.PING,
                        ts = System.currentTimeMillis(),
                        payload = JsonCodec.encodePayload(PingPayload(ts = System.currentTimeMillis())),
                    )
                )
                if (!sent) continue
                val pong = withTimeoutOrNull(Protocol.HEARTBEAT_TIMEOUT_MS) { deferred.await() }
                if (pong == null && gen == generation) {
                    log.w(TAG, "心跳超时（${Protocol.HEARTBEAT_TIMEOUT_MS}ms 未收到 pong），判定断线并重连")
                    val socket = webSocket
                    runCatching { socket?.cancel() }
                    handleDisconnect(socket, gen, "心跳超时")
                    break
                }
            }
        }
    }

    private fun startStatusReporting(gen: Int) {
        statusJob?.cancel()
        statusJob = scope.launch {
            while (isActive && gen == generation) {
                val intervalSec = runCatching { settingsRepository.settings.first().statusIntervalSec }
                    .getOrDefault(5).coerceIn(1, 60)
                delay(intervalSec * 1000L)
                if (gen != generation || _state.value !is ConnectionState.Connected) break
                runCatching { statusProvider() }
                    .onSuccess { status ->
                        sendEvent(Msg.DEVICE_STATUS, JsonCodec.encodePayload(status))
                    }
                    .onFailure { log.w(TAG, "采集设备状态失败：${it.message}") }
            }
        }
    }

    private fun onNetworkAvailable() {
        scope.launch {
            if (!desiredConnected) return@launch
            val st = _state.value
            if (st is ConnectionState.Connected || st is ConnectionState.Connecting) return@launch
            if (st is ConnectionState.Failed && st.permanent) return@launch
            log.i(TAG, "网络恢复，立即重连")
            reconnectJob?.cancel()
            backoffAttempt = 0
            connectNow(resetBackoff = true)
        }
    }

    private fun failPermanent(url: String, reason: String) {
        desiredConnected = false
        _state.value = ConnectionState.Failed(url, reason, permanent = true)
        log.e(TAG, "连接失败：$reason")
    }

    /** socket 断开/异常后的统一处理：计算退避时间并安排重连。 */
    private fun handleDisconnect(socket: WebSocket?, gen: Int, reason: String) {
        val shouldReconnect: Boolean
        synchronized(stateLock) {
            if (gen != generation) return
            if (socket != null && webSocket != null && webSocket !== socket) return
            generation++
            webSocket = null
            cancelBackgroundJobsLocked()
            lastDisconnectReason = reason
            shouldReconnect = desiredConnected
        }
        if (!shouldReconnect) {
            if (_state.value !is ConnectionState.Failed) {
                _state.value = ConnectionState.Disconnected
            }
            return
        }
        scheduleReconnectAfterFailure(reason)
    }

    private fun scheduleReconnectAfterFailure(reason: String) {
        if (!desiredConnected) return
        scope.launch {
            val settings = runCatching { settingsRepository.settings.first() }.getOrNull()
            if (settings != null && !settings.autoReconnect) {
                _state.value = ConnectionState.Failed(
                    currentUrl,
                    "连接已断开：$reason（自动重连已关闭）",
                    permanent = true,
                )
                log.w(TAG, "自动重连已关闭，不再重试")
                return@launch
            }
            backoffAttempt += 1
            val attempt = backoffAttempt
            // 1s, 2s, 4s, 8s, 16s, 30s（上限），±10% 抖动避免惊群
            val exp = min(30_000L, 1_000L shl min(attempt - 1, 5))
            val jitter = (exp * 0.1 * Random.nextDouble()).toLong()
            val delayMs = exp - jitter
            _state.value = ConnectionState.Reconnecting(currentUrl, attempt, delayMs, reason)
            log.i(TAG, "将在 ${delayMs}ms 后进行第 $attempt 次重连（原因：$reason）")
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(delayMs)
                if (desiredConnected) connectNow(resetBackoff = false)
            }
        }
    }

    // ------------------------------------------------------------------
    // Transport 实现
    // ------------------------------------------------------------------

    private fun sendEnvelope(envelope: Envelope): Boolean {
        val socket = webSocket ?: return false
        if (_state.value !is ConnectionState.Connected) return false
        return try {
            socket.send(JsonCodec.encodeEnvelope(envelope))
        } catch (e: Exception) {
            log.w(TAG, "发送文本消息失败：${e.message}")
            false
        }
    }

    override fun sendText(envelope: Envelope): Boolean = sendEnvelope(envelope)

    override fun sendEvent(type: String, payload: JsonElement?): Boolean =
        sendEnvelope(
            Envelope(
                id = MessageIds.next(),
                type = type,
                ts = System.currentTimeMillis(),
                payload = payload,
            )
        )

    override fun sendBinary(type: Int, flags: Int, channelId: Int, payload: ByteArray): Boolean {
        val socket = webSocket ?: return false
        if (_state.value !is ConnectionState.Connected) return false
        return try {
            val bytes = BinaryFrame(type = type, flags = flags, channelId = channelId, payload = payload).encode()
            socket.send(bytes.toByteString())
        } catch (e: Exception) {
            log.w(TAG, "发送二进制帧失败：${e.message}")
            false
        }
    }

    companion object {
        private const val TAG = "Connection"
    }
}