package com.androidhelp

import com.androidhelp.protocol.BinaryFlags
import com.androidhelp.protocol.BinaryFrame
import com.androidhelp.protocol.BinaryType
import com.androidhelp.protocol.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BinaryFrameTest {

    @Test
    fun encodeUsesBigEndian12ByteHeader() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val frame = BinaryFrame(BinaryType.TERMINAL_OUTPUT, flags = 0, channelId = 0x01020304, payload = payload)
        val bytes = frame.encode()
        assertEquals(Protocol.BINARY_HEADER_SIZE + payload.size, bytes.size)
        assertEquals(BinaryType.TERMINAL_OUTPUT.toByte(), bytes[0])
        assertEquals(0.toByte(), bytes[1])
        assertEquals(0.toByte(), bytes[2])
        assertEquals(0.toByte(), bytes[3])
        // channelId 大端： 01 02 03 04
        assertEquals(0x01.toByte(), bytes[4])
        assertEquals(0x02.toByte(), bytes[5])
        assertEquals(0x03.toByte(), bytes[6])
        assertEquals(0x04.toByte(), bytes[7])
        // length 大端： 00 00 00 05
        assertEquals(5.toByte(), bytes[11])
        assertArrayEquals(payload, bytes.copyOfRange(12, 17))
    }

    @Test
    fun roundTrip() {
        val payload = ByteArray(70000) { (it % 251).toByte() }
        val frame = BinaryFrame(BinaryType.SCREEN_FRAME, BinaryFlags.KEYFRAME, 7, payload)
        val decoded = BinaryFrame.decode(frame.encode())
        assertNotNull(decoded)
        assertEquals(BinaryType.SCREEN_FRAME, decoded!!.type)
        assertEquals(BinaryFlags.KEYFRAME, decoded.flags)
        assertEquals(7, decoded.channelId)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun decodeRejectsMalformedFrames() {
        assertNull(BinaryFrame.decode(ByteArray(11)))
        // 声明长度大于实际数据
        val header = ByteArray(12)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        bb.put(1, BinaryType.TERMINAL_INPUT.toByte())
        bb.putInt(8, 100)
        assertNull(BinaryFrame.decode(header))
        // 声明长度超过上限
        val huge = ByteArray(12)
        val bb2 = ByteBuffer.wrap(huge).order(ByteOrder.BIG_ENDIAN)
        bb2.put(0, BinaryType.FILE_DOWNLOAD_DATA.toByte())
        bb2.putInt(8, Protocol.MAX_BINARY_FRAME_BYTES + 1)
        assertNull(BinaryFrame.decode(huge))
    }

    @Test
    fun offsetPayloadHelpers() {
        val data = "hello".toByteArray()
        val payload = BinaryFrame.withOffset(1234567890123L, data)
        assertEquals(8 + data.size, payload.size)
        assertEquals(1234567890123L, BinaryFrame.offsetOf(payload))
        assertArrayEquals(data, BinaryFrame.dataOf(payload))
        assertEquals(-1L, BinaryFrame.offsetOf(ByteArray(3)))
        assertEquals(0, BinaryFrame.dataOf(ByteArray(8)).size)
    }
}