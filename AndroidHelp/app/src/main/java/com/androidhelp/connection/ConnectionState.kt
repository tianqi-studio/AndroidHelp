package com.androidhelp.connection

/** 连接状态机（UI 与通知栏共同消费）。 */
sealed interface ConnectionState {
    /** 未连接（用户未连接或主动断开） */
    data object Disconnected : ConnectionState

    /** 正在建立 WebSocket 连接 */
    data class Connecting(val url: String) : ConnectionState

    /** 已连接（WebSocket 已打开并已发送 hello） */
    data class Connected(val url: String, val since: Long) : ConnectionState

    /** 断线后等待指数退避重连 */
    data class Reconnecting(
        val url: String,
        val attempt: Int,
        val delayMs: Long,
        val reason: String? = null,
    ) : ConnectionState

    /** 连接失败；permanent=true 表示不会自动重试（鉴权失败、配置错误、用户关闭自动重连等） */
    data class Failed(
        val url: String,
        val reason: String,
        val permanent: Boolean = false,
        val authFailure: Boolean = false,
    ) : ConnectionState

    val isConnected: Boolean get() = this is Connected

    val title: String
        get() = when (this) {
            Disconnected -> "未连接"
            is Connecting -> "正在连接…"
            is Connected -> "已连接"
            is Reconnecting -> "正在重连（第 $attempt 次）…"
            is Failed -> "连接失败"
        }

    val detail: String
        get() = when (this) {
            Disconnected -> "尚未连接到服务器"
            is Connecting -> url
            is Connected -> url
            is Reconnecting -> buildString {
                append(url)
                append(" · ").append(delayMs / 1000.0).append(" 秒后重试")
                if (!reason.isNullOrBlank()) append(" · ").append(reason)
            }
            is Failed -> buildString {
                append(reason)
                if (url.isNotBlank()) append(" · ").append(url)
            }
        }
}