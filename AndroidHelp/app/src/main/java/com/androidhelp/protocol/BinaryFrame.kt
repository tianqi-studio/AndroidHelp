package com.androidhelp.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 二进制帧编解码。
 *
 * 帧布局（大端序，共 12 字节帧头 + payload）：
 *  +--------+--------+----------+-------------+--------------+-----------------+
 *  | type   | flags  | reserved | channelId   | payloadLen   | payload         |
 *  | uint8  | uint8  | uint16   | uint32      | uint32       | payloadLen 字节  |
 *  +--------+--------+----------+-------------+--------------+-----------------+
 *
 * channelId 语义随 type 而定：
 *  - 终端：terminal sessionId
 *  - 文件：transferId
 *  - 投屏：streamId
 *  - APK 安装：installId
 *
 * payload 布局：
 *  - SCREEN_CODEC_CONFIG：csd-0 原始字节（Annex-B，含 SPS/PPS 起始码）
 *  - SCREEN_FRAME：int64 ptsUs（大端） + H.264 Annex-B 访问单元
 *  - TERMINAL_INPUT / TERMINAL_OUTPUT：终端原始字节（不做任何转义）
 *  - FILE_DOWNLOAD_DATA / FILE_UPLOAD_DATA / APP_INSTALL_DATA：int64 offset（大端） + 数据字节
 */
data class BinaryFrame(
    val type: Int,
    val flags: Int = 0,
    val channelId: Int,
    val payload: ByteArray,
) {
    fun encode(): ByteArray {
        val out = ByteArray(Protocol.BINARY_HEADER_SIZE + payload.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.put(type.toByte())
        bb.put(flags.toByte())
        bb.putShort(0)
        bb.putInt(channelId)
        bb.putInt(payload.size)
        bb.put(payload)
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BinaryFrame) return false
        return type == other.type && flags == other.flags &&
            channelId == other.channelId && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type
        result = 31 * result + flags
        result = 31 * result + channelId
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        /** 解码失败返回 null（畸形帧不应让连接崩溃）。 */
        fun decode(bytes: ByteArray): BinaryFrame? {
            if (bytes.size < Protocol.BINARY_HEADER_SIZE) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val type = bb.get().toInt() and 0xFF
            val flags = bb.get().toInt() and 0xFF
            bb.short // reserved
            val channelId = bb.int
            val length = bb.int
            if (length < 0 || length > Protocol.MAX_BINARY_FRAME_BYTES) return null
            if (bytes.size - Protocol.BINARY_HEADER_SIZE < length) return null
            val payload = ByteArray(length)
            bb.get(payload)
            return BinaryFrame(type, flags, channelId, payload)
        }

        /** 把 offset 编码进文件/APK 数据块的 payload 头部。 */
        fun withOffset(offset: Long, data: ByteArray, from: Int = 0, length: Int = data.size - from): ByteArray {
            val out = ByteArray(8 + length)
            ByteBuffer.wrap(out, 0, 8).order(ByteOrder.BIG_ENDIAN).putLong(offset)
            System.arraycopy(data, from, out, 8, length)
            return out
        }

        /** 读取数据块 payload 的 offset（前 8 字节），畸形返回 -1。 */
        fun offsetOf(payload: ByteArray): Long {
            if (payload.size < 8) return -1
            return ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN).long
        }

        /** 读取数据块 payload 中 offset 之后的数据部分。 */
        fun dataOf(payload: ByteArray): ByteArray =
            if (payload.size <= 8) ByteArray(0) else payload.copyOfRange(8, payload.size)
    }
}