package com.androidhelp.data

/** App 设置项（全部持久化在 DataStore Preferences 中）。 */
data class AppSettings(
    /** 服务器地址：完整 ws/wss URL，或 host:port（自动补全 wss:// 与根路径 /） */
    val serverUrl: String = "",
    /** 鉴权 Token，连接时放入 Authorization: Bearer 请求头（不会拼接到 URL） */
    val token: String = "",
    /** 设备名，默认取 Build.MODEL */
    val deviceName: String = "",
    val autoReconnect: Boolean = true,
    /** 是否允许明文 ws://（默认允许；关闭后仅允许加密的 wss://） */
    val allowInsecureWs: Boolean = true,
    val bootStart: Boolean = false,
    /** 投屏分辨率缩放：original | 1080p | 720p */
    val screenScale: String = "720p",
    /** 投屏码率（kbps） */
    val screenBitRateKbps: Int = 4000,
    /** 投屏帧率（fps） */
    val screenFrameRate: Int = 30,
    /** 设备状态周期上报间隔（秒） */
    val statusIntervalSec: Int = 5,
    /** 日志级别：DEBUG | INFO | WARN | ERROR */
    val logLevel: String = "INFO",
    /** 首次启动的「授予全部权限」引导是否已展示（跳过或开始授权后置 true，不再重复弹出） */
    val firstLaunchPermissionPromptShown: Boolean = false,
    /** 首次启动的「配置服务器」对话框是否已展示（保存或跳过后置 true，不再重复弹出） */
    val firstLaunchServerSetupShown: Boolean = false,
) {
    val isConfigured: Boolean get() = serverUrl.isNotBlank()

    companion object {
        const val SCALE_ORIGINAL = "original"
        const val SCALE_1080P = "1080p"
        const val SCALE_720P = "720p"
        val SCREEN_SCALES = listOf(SCALE_ORIGINAL, SCALE_1080P, SCALE_720P)

        const val MIN_BITRATE_KBPS = 500
        const val MAX_BITRATE_KBPS = 20_000
        const val MIN_FPS = 5
        const val MAX_FPS = 60
        const val MIN_STATUS_INTERVAL_SEC = 1
        const val MAX_STATUS_INTERVAL_SEC = 60
    }
}