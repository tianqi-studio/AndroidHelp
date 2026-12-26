package com.androidhelp.connection

import com.androidhelp.protocol.Envelope
import kotlinx.serialization.json.JsonElement

/**
 * 业务模块向服务端发送消息的统一出口（由 ConnectionManager 实现）。
 * 断开状态下所有 send 方法都返回 false，不抛异常。
 */
interface Transport {
    val connected: Boolean

    fun sendText(envelope: Envelope): Boolean

    /** 发送一条事件（无 reqId、无 ok）。 */
    fun sendEvent(type: String, payload: JsonElement? = null): Boolean

    /** 发送一条二进制帧。 */
    fun sendBinary(type: Int, flags: Int = 0, channelId: Int, payload: ByteArray): Boolean
}