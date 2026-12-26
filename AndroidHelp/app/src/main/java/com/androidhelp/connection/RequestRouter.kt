package com.androidhelp.connection

import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeException
import com.androidhelp.protocol.Envelope
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.JsonCodec
import com.androidhelp.protocol.MessageIds
import com.androidhelp.protocol.Protocol
import com.androidhelp.protocol.ProtocolException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap

/** 处理器返回值：payload 为响应数据；afterResponse 在响应文本帧入队之后同步执行（用于保证“先响应、后发二进制数据”的顺序）。 */
class HandlerOutcome(
    val payload: JsonElement? = null,
    val afterResponse: (() -> Unit)? = null,
)

data class DispatchResult(
    val response: Envelope,
    val afterResponse: (() -> Unit)? = null,
)

/**
 * 服务端 -> 客户端 请求路由器。
 * 每个消息类型注册一个 suspend 处理器，返回值编码为响应 payload；
 * 处理器抛出 [ProtocolException] / [PrivilegeException] 时转换为 ok=false 的错误响应。
 */
class RequestRouter(private val log: LogRepository) {

    private val handlers = ConcurrentHashMap<String, suspend (Envelope) -> HandlerOutcome>()

    /** 注册普通处理器：返回值直接作为响应 payload。 */
    fun register(type: String, handler: suspend (Envelope) -> JsonElement?) {
        handlers[type] = { env -> HandlerOutcome(payload = handler(env)) }
    }

    /** 注册带“响应后动作”的处理器（如文件传输：先发响应，再开始发二进制数据块）。 */
    fun registerOutcome(type: String, handler: suspend (Envelope) -> HandlerOutcome) {
        handlers[type] = handler
    }

    fun hasHandler(type: String): Boolean = handlers.containsKey(type)

    suspend fun dispatch(request: Envelope): DispatchResult {
        val handler = handlers[request.type]
            ?: return DispatchResult(errorResponse(request, ErrorCode.UNKNOWN_TYPE, "未知的消息类型：${request.type}"))
        return try {
            val outcome = handler(request)
            val response = Envelope(
                version = Protocol.VERSION,
                id = MessageIds.next("s"),
                type = request.type,
                reqId = request.id,
                ts = System.currentTimeMillis(),
                ok = true,
                payload = outcome.payload,
            )
            DispatchResult(response, outcome.afterResponse)
        } catch (e: ProtocolException) {
            DispatchResult(errorResponse(request, e.code, e.message ?: "请求失败", e.details))
        } catch (e: PrivilegeException) {
            DispatchResult(errorResponse(request, e.code, e.message ?: "提权失败"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.e(TAG, "处理 ${request.type} 时发生未捕获异常：${e.javaClass.simpleName}: ${e.message}")
            DispatchResult(errorResponse(request, ErrorCode.INTERNAL, e.message ?: e.javaClass.simpleName))
        }
    }

    fun errorResponse(request: Envelope, code: String, message: String, details: String? = null): Envelope =
        Envelope(
            version = Protocol.VERSION,
            id = MessageIds.next("s"),
            type = request.type,
            reqId = request.id,
            ts = System.currentTimeMillis(),
            ok = false,
            payload = null,
            error = com.androidhelp.protocol.ErrorInfo(code = code, message = message, details = details),
        )

    companion object {
        private const val TAG = "Router"

        @Suppress("unused")
        val EMPTY = JsonObject(emptyMap())
    }
}