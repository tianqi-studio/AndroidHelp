package com.androidhelp.protocol

import kotlinx.serialization.Serializable

// ============================================================================
// 握手 / 心跳 / 设备
// ============================================================================

/** hello 事件 / device.info 事件 的 payload（两者结构相同）。 */
@Serializable
data class DeviceInfoPayload(
    val deviceName: String,
    val model: String,
    val manufacturer: String,
    val brand: String,
    val androidVersion: String,
    val sdkInt: Int,
    val appVersion: String,
    val appVersionCode: Long,
    /** root | shizuku | none */
    val privilegeMode: String,
    /** 人类可读的提权描述，例如 “Root（uid=0）” */
    val privilegeSummary: String,
    val screen: ScreenSizePayload,
    val kernelVersion: String,
    val protocolVersion: Int = Protocol.VERSION,
    val capabilities: List<String> = DEFAULT_CAPABILITIES,
    val locale: String? = null,
) {
    companion object {
        val DEFAULT_CAPABILITIES = listOf("terminal", "screen", "input", "files", "apps", "device")
    }
}

@Serializable
data class ScreenSizePayload(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val rotation: Int,
)

@Serializable
data class HelloAckPayload(
    val serverVersion: String? = null,
    val sessionId: String? = null,
    val heartbeatIntervalMs: Int? = null,
    val maxFileChunkSize: Int? = null,
)

@Serializable
data class PingPayload(val ts: Long? = null)

@Serializable
data class PongPayload(val ts: Long? = null, val serverTs: Long? = null)

/** 设备状态（周期上报事件 + device.status.get 响应）。 */
@Serializable
data class DeviceStatusPayload(
    val timestamp: Long,
    val battery: BatteryInfo,
    val cpu: CpuInfo,
    val memory: MemoryInfo,
    val storage: StorageInfo,
    val network: NetworkInfo,
    val screen: ScreenStatusInfo,
    val uptimeSeconds: Long,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val privilegeMode: String,
)

@Serializable
data class BatteryInfo(
    val percent: Int,
    val charging: Boolean,
    /** ac | usb | wireless | dock | none */
    val plugged: String,
    val temperatureC: Double? = null,
    val voltageMv: Int? = null,
    /** unknown | good | overheat | dead | over_voltage | cold | failure */
    val health: String = "unknown",
)

@Serializable
data class CpuInfo(
    /** 首次采样没有基准时为 null，之后为两次采样的 /proc/stat 差分结果 */
    val usagePercent: Double? = null,
    val cores: Int,
    val load1: Double? = null,
    val load5: Double? = null,
    val load15: Double? = null,
)

@Serializable
data class MemoryInfo(
    val totalBytes: Long,
    val availableBytes: Long,
    val usedBytes: Long,
    val usagePercent: Double,
)

@Serializable
data class StorageInfo(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val usagePercent: Double,
)

@Serializable
data class NetworkInfo(
    val connected: Boolean,
    /** wifi | cellular | ethernet | vpn | other | none */
    val type: String,
    val ipv4: List<String> = emptyList(),
    val ipv6: List<String> = emptyList(),
)

@Serializable
data class ScreenStatusInfo(
    val on: Boolean,
    val locked: Boolean,
    val rotation: Int,
    val width: Int,
    val height: Int,
)

// ============================================================================
// 终端
// ============================================================================

@Serializable
data class TerminalOpenPayload(
    val cols: Int = 80,
    val rows: Int = 24,
    /** sh（默认） | bash */
    val shell: String? = null,
)

@Serializable
data class TerminalOpenedPayload(
    val sessionId: Int,
    val cols: Int,
    val rows: Int,
    /** 实际使用的 shell 绝对路径，例如 /system/bin/sh */
    val shell: String,
    val privilegeMode: String,
)

@Serializable
data class TerminalResizePayload(
    val sessionId: Int,
    val cols: Int,
    val rows: Int,
)

@Serializable
data class TerminalClosePayload(val sessionId: Int)

@Serializable
data class TerminalExitPayload(
    val sessionId: Int,
    val exitCode: Int,
    val signal: Int = 0,
)

// ============================================================================
// 投屏
// ============================================================================

@Serializable
data class ScreenStartPayload(
    /** original | 1080p | 720p；null 时使用 App 设置里的投屏参数 */
    val scale: String? = null,
    /** 目标码率 bps；null 时使用 App 设置 */
    val bitRate: Int? = null,
    /** 目标帧率 fps；null 时使用 App 设置 */
    val frameRate: Int? = null,
)

@Serializable
data class ScreenStartedPayload(
    val streamId: Int,
    val width: Int,
    val height: Int,
    val bitRate: Int,
    val frameRate: Int,
    val codec: String = "h264",
    val rotation: Int = 0,
)

@Serializable
data class ScreenStopPayload(val streamId: Int? = null)

@Serializable
data class ScreenKeyframePayload(val streamId: Int? = null)

/** 旋转 / 分辨率变化事件（客户端在重建 VirtualDisplay 后发送）。 */
@Serializable
data class ScreenConfigPayload(
    val streamId: Int,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val bitRate: Int,
    val frameRate: Int,
)

/** 投屏结束事件；reason: requested（控制端请求）| user（系统/用户停止）| error */
@Serializable
data class ScreenStoppedPayload(
    val streamId: Int,
    val reason: String,
    val message: String? = null,
)

// ============================================================================
// 输入注入
// ============================================================================

@Serializable
data class TouchPayload(
    /** down | move | up */
    val action: String,
    /** 0~1 归一化坐标（相对当前屏幕宽/高） */
    val x: Double,
    val y: Double,
)

@Serializable
data class TouchAckPayload(val queued: Boolean = true)

@Serializable
data class TapPayload(
    val x: Double,
    val y: Double,
    /** 0 表示普通点击；>0 表示长按（单位毫秒） */
    val durationMs: Int = 0,
)

@Serializable
data class SwipePayload(
    val x1: Double,
    val y1: Double,
    val x2: Double,
    val y2: Double,
    val durationMs: Int = 300,
)

@Serializable
data class TextPayload(val text: String)

@Serializable
data class KeyPayload(
    /** back | home | recents | power | volume_up | volume_down | mute | wakeup | sleep | enter | menu，或数字 keycode */
    val key: String,
)

@Serializable
data class InputResultPayload(
    val key: String? = null,
    val output: String? = null,
)

/** 触控流（input.touch）异步入队后，若底层命令执行失败通过此事件回报。 */
@Serializable
data class InputErrorPayload(
    val action: String,
    val code: String,
    val message: String,
)

// ============================================================================
// 文件
// ============================================================================

@Serializable
data class FileListPayload(val path: String)

@Serializable
data class FileEntry(
    val name: String,
    val path: String,
    /** file | dir | link | other */
    val type: String,
    val size: Long = 0,
    val mtimeMs: Long = 0,
    /** 八进制权限字符串，例如 644 / 755 */
    val mode: String = "",
)

@Serializable
data class FileListResult(
    val path: String,
    val entries: List<FileEntry>,
)

@Serializable
data class FileStatPayload(val path: String)

@Serializable
data class FileStatResult(
    val path: String,
    val type: String,
    val size: Long,
    val mtimeMs: Long,
    val mode: String,
    val readable: Boolean,
    val writable: Boolean,
    val executable: Boolean,
)

@Serializable
data class FileMkdirPayload(
    val path: String,
    /** true：等价于 mkdir -p；false：父目录不存在时报错 E_NOT_FOUND */
    val parents: Boolean = true,
)

@Serializable
data class FileMkdirResult(val path: String)

@Serializable
data class FileRenamePayload(
    val src: String,
    val dst: String,
)

@Serializable
data class FileRenameResult(
    val src: String,
    val dst: String,
)

@Serializable
data class FileDeletePayload(
    val path: String,
    /** false：仅删除文件或空目录；true：递归删除目录及其内容 */
    val recursive: Boolean = false,
)

@Serializable
data class FileDeleteResult(
    val path: String,
    val deleted: Int = 1,
)

@Serializable
data class FileDownloadStartPayload(
    val path: String,
    /** 断点续传起始偏移；0 或省略表示从头下载 */
    val offset: Long = 0,
    /** 每个二进制数据块的最大字节数，服务端可省略 */
    val chunkSize: Int? = null,
)

@Serializable
data class FileDownloadStartResult(
    val transferId: Int,
    val path: String,
    val size: Long,
    val offset: Long,
    val chunkSize: Int,
)

@Serializable
data class FileDownloadCancelPayload(val transferId: Int)

@Serializable
data class FileUploadStartPayload(
    val path: String,
    val size: Long,
    /** 断点续传：已有临时文件的字节数；省略或 0 表示从头开始 */
    val offset: Long = 0,
    /** 目标已存在时是否覆盖；false 时返回 E_ALREADY_EXISTS */
    val overwrite: Boolean = true,
    /** 整个文件的 SHA-256（小写十六进制）；提供时在 complete 阶段校验 */
    val sha256: String? = null,
    val chunkSize: Int? = null,
)

@Serializable
data class FileUploadStartResult(
    val transferId: Int,
    val path: String,
    val offset: Long,
    val chunkSize: Int,
    /** 临时文件路径（形如 <path>.ahpart），断线重连后可用同一路径 + offset 续传 */
    val tempPath: String,
)

@Serializable
data class FileUploadCompletePayload(
    val transferId: Int,
    val sha256: String? = null,
)

@Serializable
data class FileUploadResult(
    val path: String,
    val size: Long,
    /** 仅当本次上传从 offset=0 开始时计算；续传时为 null */
    val sha256: String? = null,
)

@Serializable
data class FileUploadCancelPayload(
    val transferId: Int,
    val deleteTemp: Boolean = true,
)

@Serializable
data class TransferProgressPayload(
    val transferId: Int,
    /** download | upload */
    val direction: String,
    val path: String,
    val transferred: Long,
    val total: Long,
    val percent: Double,
)

@Serializable
data class TransferCompletePayload(
    val transferId: Int,
    val direction: String,
    val path: String,
    val size: Long,
    val sha256: String? = null,
)

@Serializable
data class TransferFailedPayload(
    val transferId: Int,
    val direction: String,
    val path: String,
    val code: String,
    val message: String,
)

// ============================================================================
// 应用管理
// ============================================================================

@Serializable
data class AppListPayload(val includeSystem: Boolean = true)

@Serializable
data class AppInfo(
    val packageName: String,
    val label: String,
    val versionName: String? = null,
    val versionCode: Long = 0,
    val isSystem: Boolean = false,
    val enabled: Boolean = true,
)

@Serializable
data class AppListResult(val apps: List<AppInfo>)

@Serializable
data class AppInstallStartPayload(
    val fileName: String? = null,
    val size: Long,
    val sha256: String? = null,
)

@Serializable
data class AppInstallStartResult(
    val installId: Int,
    val chunkSize: Int,
)

@Serializable
data class AppInstallCompletePayload(val installId: Int)

@Serializable
data class AppInstallResult(
    val installId: Int,
    val success: Boolean = true,
    val packageName: String? = null,
    val message: String? = null,
)

@Serializable
data class AppInstallCancelPayload(val installId: Int)

@Serializable
data class AppInstallProgressPayload(
    val installId: Int,
    val received: Long,
    val total: Long,
)

@Serializable
data class AppUninstallPayload(
    val packageName: String,
    val keepData: Boolean = false,
)

@Serializable
data class AppPackagePayload(val packageName: String)

@Serializable
data class AppLaunchPayload(
    val packageName: String,
    val activity: String? = null,
)

@Serializable
data class AppSetEnabledPayload(
    val packageName: String,
    val enabled: Boolean,
)

@Serializable
data class AppOpResult(
    val success: Boolean,
    val output: String? = null,
    val message: String? = null,
)