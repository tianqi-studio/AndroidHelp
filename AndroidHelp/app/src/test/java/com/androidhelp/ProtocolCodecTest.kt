package com.androidhelp

import com.androidhelp.log.LogLevel
import com.androidhelp.log.LogRepository
import com.androidhelp.protocol.Envelope
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.ErrorInfo
import com.androidhelp.protocol.FileListPayload
import com.androidhelp.protocol.JsonCodec
import com.androidhelp.protocol.Msg
import com.androidhelp.protocol.Protocol
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.protocol.TerminalOpenPayload
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProtocolCodecTest {

    @Test
    fun envelopeRoundTrip() {
        val env = Envelope(
            version = Protocol.VERSION,
            id = "c-1",
            type = Msg.TERMINAL_OPEN,
            ts = 123456789L,
            payload = JsonCodec.encodePayload(TerminalOpenPayload(cols = 120, rows = 40, shell = "sh")),
        )
        val text = JsonCodec.encodeEnvelope(env)
        val decoded = JsonCodec.decodeEnvelope(text)
        assertEquals(Protocol.VERSION, decoded.version)
        assertEquals("c-1", decoded.id)
        assertEquals(Msg.TERMINAL_OPEN, decoded.type)
        assertNull(decoded.reqId)
        assertNull(decoded.ok)
        val payload = JsonCodec.decodePayload<TerminalOpenPayload>(decoded.payload)
        assertEquals(120, payload.cols)
        assertEquals(40, payload.rows)
        assertEquals("sh", payload.shell)
    }

    @Test
    fun errorResponseRoundTrip() {
        val env = Envelope(
            id = "s-1",
            type = Msg.FILE_LIST,
            reqId = "c-9",
            ok = false,
            error = ErrorInfo(ErrorCode.NOT_FOUND, "路径不存在"),
        )
        val decoded = JsonCodec.decodeEnvelope(JsonCodec.encodeEnvelope(env))
        assertEquals(false, decoded.ok)
        assertEquals("c-9", decoded.reqId)
        assertEquals(ErrorCode.NOT_FOUND, decoded.error?.code)
        assertEquals("路径不存在", decoded.error?.message)
    }

    @Test
    fun unknownFieldsAreIgnoredAndMissingPayloadUsesDefaults() {
        val json = """{"version":1,"id":"x","type":"terminal.open","payload":{},"futureField":"abc"}"""
        val env = JsonCodec.decodeEnvelope(json)
        val payload = JsonCodec.decodePayload<TerminalOpenPayload>(env.payload)
        assertEquals(80, payload.cols)
        assertEquals(24, payload.rows)
        assertNull(payload.shell)
        // payload 整个缺失时，对全默认字段的消息按 {} 处理
        val noPayload = JsonCodec.decodeEnvelope("""{"version":1,"id":"y","type":"terminal.open"}""")
        assertEquals(80, JsonCodec.decodePayload<TerminalOpenPayload>(noPayload.payload).cols)
    }

    @Test
    fun missingRequiredField_throwsProtocolExceptionWithBadRequest() {
        try {
            JsonCodec.decodePayload<FileListPayload>(null)
            fail("缺少必填字段应抛 ProtocolException")
        } catch (e: ProtocolException) {
            assertEquals(ErrorCode.BAD_REQUEST, e.code)
        }
    }

    @Test
    fun invalidJson_throwsProtocolException() {
        try {
            JsonCodec.decodeEnvelope("not a json")
            fail("非法 JSON 应抛 ProtocolException")
        } catch (e: ProtocolException) {
            assertEquals(ErrorCode.BAD_REQUEST, e.code)
        }
    }

    @Test
    fun encodeDefaultsFalse_omitsDefaultFields() {
        val element = JsonCodec.encodePayload(TerminalOpenPayload())
        // 全部字段均为默认值 → 编码为 {}
        assertTrue(element.toString() == "{}")
        val withCols = JsonCodec.encodePayload(TerminalOpenPayload(cols = 100))
        assertTrue(withCols.toString().contains("\"cols\":100"))
    }
}

class LogRepositoryTest {

    @Test
    fun respectsMinLevelAndClear() {
        val repo = LogRepository(maxEntries = 5)
        repo.minLevel = LogLevel.INFO
        repo.d("T", "debug-dropped")
        repo.i("T", "info-kept")
        repo.w("T", "warn-kept")
        assertEquals(2, repo.logs.value.size)
        assertEquals("info-kept", repo.logs.value[0].message)
        repo.minLevel = LogLevel.DEBUG
        repo.d("T", "debug-kept")
        assertEquals(3, repo.logs.value.size)
        repo.clear()
        assertTrue(repo.logs.value.isEmpty())
    }

    @Test
    fun ringBufferKeepsLatestEntries() {
        val repo = LogRepository(maxEntries = 5)
        repo.minLevel = LogLevel.DEBUG
        for (i in 1..12) repo.i("T", "msg-$i")
        assertEquals(5, repo.logs.value.size)
        assertEquals("msg-8", repo.logs.value.first().message)
        assertEquals("msg-12", repo.logs.value.last().message)
        assertNotNull(repo.exportText(repo.logs.value).let { if (it.contains("msg-12")) it else null })
    }

    @Test
    fun fromNameIsCaseInsensitiveWithFallback() {
        assertEquals(LogLevel.DEBUG, LogLevel.fromName("debug"))
        assertEquals(LogLevel.WARN, LogLevel.fromName("WARN"))
        assertEquals(LogLevel.INFO, LogLevel.fromName("bogus"))
        assertEquals(LogLevel.INFO, LogLevel.fromName(null))
    }

    @Test
    fun jsonPrimitiveSanity() {
        // 确认 kotlinx.serialization 的 jsonPrimitive 可用（编译期/运行期冒烟）
        val element = JsonCodec.encodePayload(mapOf("v" to 1)) as kotlinx.serialization.json.JsonObject
        assertEquals("1", element["v"]?.jsonPrimitive?.content)
    }
}