package com.androidhelp.log

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel(val label: String, val priority: Int) {
    DEBUG("DEBUG", 0),
    INFO("INFO", 1),
    WARN("WARN", 2),
    ERROR("ERROR", 3);

    companion object {
        fun fromName(name: String?): LogLevel =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: INFO
    }
}

data class LogEntry(
    val id: Long,
    val timeMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String,
)

/**
 * 进程内日志仓库：环形缓冲 + StateFlow，供「日志」页与联调排查使用。
 * 纯 Kotlin 实现（不依赖 Android API），可在 JVM 单元测试中直接使用。
 */
class LogRepository(private val maxEntries: Int = 2000) {
    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(maxEntries)
    private val seq = AtomicLong(0)

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    /** 低于该级别的日志不再记录（由设置页「日志级别」控制）。 */
    @Volatile
    var minLevel: LogLevel = LogLevel.INFO

    fun d(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)
    fun i(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun w(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun e(tag: String, message: String) = log(LogLevel.ERROR, tag, message)

    fun log(level: LogLevel, tag: String, message: String) {
        if (level.priority < minLevel.priority) return
        val entry = LogEntry(
            id = seq.incrementAndGet(),
            timeMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message,
        )
        synchronized(lock) {
            if (buffer.size >= maxEntries) buffer.removeFirst()
            buffer.addLast(entry)
            _logs.value = buffer.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    /** 把当前缓冲导出为可复制的纯文本。 */
    fun exportText(entries: List<LogEntry>): String =
        entries.joinToString("\n") { "${formatTime(it.timeMs)} [${it.level.label}] ${it.tag}: ${it.message}" }

    companion object {
        fun formatTime(timeMs: Long): String {
            val sdf = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
            return sdf.format(java.util.Date(timeMs))
        }
    }
}