package com.androidhelp.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** 协议 JSON 编解码入口（统一配置，避免各处 new Json）。 */
object JsonCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
        isLenient = true
    }

    fun encodeEnvelope(envelope: Envelope): String = json.encodeToString(envelope)

    /** 解析失败抛出 [ProtocolException]（E_BAD_REQUEST），调用方决定记录日志或忽略。 */
    fun decodeEnvelope(text: String): Envelope {
        return try {
            json.decodeFromString(Envelope.serializer(), text)
        } catch (e: SerializationException) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "消息不是合法的协议 JSON：${e.message}")
        } catch (e: IllegalArgumentException) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "消息不是合法的协议 JSON：${e.message}")
        }
    }

    inline fun <reified T> encodePayload(value: T): JsonElement = json.encodeToJsonElement(value)

    inline fun <reified T> decodePayload(element: JsonElement?): T {
        val el = element ?: JsonObject(emptyMap())
        return try {
            json.decodeFromJsonElement(el)
        } catch (e: SerializationException) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "payload 字段缺失或类型错误：${e.message}")
        } catch (e: IllegalArgumentException) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "payload 字段缺失或类型错误：${e.message}")
        }
    }
}