package com.androidhelp.util

import java.security.MessageDigest
import java.util.Locale

/** 字节数组转小写十六进制字符串。 */
fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) sb.append(String.format(Locale.US, "%02x", b))
    return sb.toString()
}

/** 计算字节数组的 SHA-256（小写十六进制）。 */
fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

/** 单引号 shell 转义：' -> '\''，整体包裹在单引号中。 */
fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/** 人类可读的字节数（仅用于 UI 日志）。 */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = bytes.toDouble() / 1024.0
    var i = 0
    while (v >= 1024 && i < units.size - 1) {
        v /= 1024.0
        i++
    }
    return String.format(Locale.US, "%.1f %s", v, units[i])
}

/** 把八进制权限（如 644）转成 rwxr-xr-x 形式，失败返回原串。 */
fun modeToRwx(mode: String): String {
    val n = mode.toIntOrNull(8) ?: return mode
    val chars = CharArray(9)
    val bits = intArrayOf(0x100, 0x80, 0x40, 0x20, 0x10, 0x08, 0x04, 0x02, 0x01)
    val letters = "rwxrwxrwx"
    for (i in 0..8) chars[i] = if (n and bits[i] != 0) letters[i] else '-'
    return String(chars)
}