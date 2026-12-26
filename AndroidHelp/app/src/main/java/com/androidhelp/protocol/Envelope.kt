package com.androidhelp.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * 统一消息信封（文本帧 JSON）。
 *
 * 约定：
 *  - 请求：type = 业务类型，id = 发送方生成的唯一 id，payload = 请求参数；
 *  - 响应：type 与对应请求相同，reqId = 请求的 id，ok = true/false，
 *          ok=true 时 payload 为结果（可能省略），ok=false 时 error 必填；
 *  - 事件：type = 事件类型，id = 发送方生成的唯一 id，无 reqId、无 ok。
 */
@Serializable
data class Envelope(
    val version: Int = Protocol.VERSION,
    val id: String,
    val type: String,
    val reqId: String? = null,
    val ts: Long? = null,
    val ok: Boolean? = null,
    val payload: JsonElement? = null,
    val error: ErrorInfo? = null,
)

@Serializable
data class ErrorInfo(
    val code: String,
    val message: String,
    val details: String? = null,
)

/** 业务异常：抛出后由 RequestRouter 转成 ok=false 的错误响应。 */
class ProtocolException(
    val code: String,
    message: String,
    val details: String? = null,
) : Exception(message)