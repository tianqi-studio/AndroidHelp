package com.androidhelp.protocol

import java.util.concurrent.atomic.AtomicLong

/** 生成全局唯一的消息 id（进程内单调递增，便于日志追踪）。 */
object MessageIds {
    private val seq = AtomicLong(0)

    fun next(prefix: String = "ah"): String =
        "$prefix-${System.currentTimeMillis().toString(36)}-${seq.incrementAndGet().toString(36)}"
}