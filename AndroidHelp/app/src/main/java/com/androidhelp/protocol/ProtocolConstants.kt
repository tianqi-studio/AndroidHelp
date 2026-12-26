package com.androidhelp.protocol

/**
 * 全协议共享的常量与枚举（魔法字符串集中在这里，业务代码禁止散落）。
 * 与 docs/PROTOCOL.md 一一对应，修改时必须同步更新文档。
 */
object Protocol {
    /** 协议版本号，握手时通过 hello.version / hello.payload.protocolVersion 携带 */
    const val VERSION = 1

    /** 用户只填 host:port（或路径为空 / 仅 "/"）时使用的默认路径：根路径 "/" */
    const val DEFAULT_WS_PATH = "/"

    /** 客户端应用层心跳间隔（毫秒） */
    const val DEFAULT_HEARTBEAT_INTERVAL_MS = 20_000L

    /** 发出 ping 后等待 pong 的超时（毫秒），超时判定断线 */
    const val HEARTBEAT_TIMEOUT_MS = 10_000L

    /** 单条文本帧上限（字节），超过直接丢弃并记日志 */
    const val MAX_TEXT_FRAME_BYTES = 2 * 1024 * 1024

    /** 单条二进制帧上限（字节），包括 12 字节帧头 */
    const val MAX_BINARY_FRAME_BYTES = 1024 * 1024

    /** 文件分块默认大小（字节） */
    const val DEFAULT_FILE_CHUNK_SIZE = 256 * 1024
    const val MIN_FILE_CHUNK_SIZE = 16 * 1024
    const val MAX_FILE_CHUNK_SIZE = 512 * 1024

    /** 同时进行的文件传输上限（下载 + 上传） */
    const val MAX_CONCURRENT_FILE_TRANSFERS = 4

    /** 二进制帧固定头长度：type(1) + flags(1) + reserved(2) + channelId(4) + length(4) */
    const val BINARY_HEADER_SIZE = 12
}

/** 二进制帧类型：首字节 type 的取值。全部为客户端视角的收发方向。 */
object BinaryType {
    const val SCREEN_FRAME = 0x01          // 客户端 -> 服务端：H.264 视频帧
    const val SCREEN_CODEC_CONFIG = 0x02   // 客户端 -> 服务端：SPS/PPS（csd-0）
    const val TERMINAL_INPUT = 0x10        // 服务端 -> 客户端：终端输入原始字节
    const val TERMINAL_OUTPUT = 0x11       // 客户端 -> 服务端：终端输出原始字节
    const val FILE_DOWNLOAD_DATA = 0x20    // 客户端 -> 服务端：下载数据块
    const val FILE_UPLOAD_DATA = 0x21      // 服务端 -> 客户端：上传数据块
    const val APP_INSTALL_DATA = 0x22      // 服务端 -> 客户端：APK 安装包数据块

    fun name(type: Int): String = when (type) {
        SCREEN_FRAME -> "SCREEN_FRAME"
        SCREEN_CODEC_CONFIG -> "SCREEN_CODEC_CONFIG"
        TERMINAL_INPUT -> "TERMINAL_INPUT"
        TERMINAL_OUTPUT -> "TERMINAL_OUTPUT"
        FILE_DOWNLOAD_DATA -> "FILE_DOWNLOAD_DATA"
        FILE_UPLOAD_DATA -> "FILE_UPLOAD_DATA"
        APP_INSTALL_DATA -> "APP_INSTALL_DATA"
        else -> "UNKNOWN(0x${type.toString(16)})"
    }
}

/** 二进制帧 flags 字段的位定义 */
object BinaryFlags {
    /** SCREEN_FRAME：该帧为关键帧（IDR） */
    const val KEYFRAME = 0x01
}

/** 错误码：响应的 error.code 或事件的 code 字段取值 */
object ErrorCode {
    // 通用
    const val BAD_REQUEST = "E_BAD_REQUEST"
    const val UNKNOWN_TYPE = "E_UNKNOWN_TYPE"
    const val UNSUPPORTED_VERSION = "E_UNSUPPORTED_VERSION"
    const val UNSUPPORTED = "E_UNSUPPORTED"
    const val INTERNAL = "E_INTERNAL"
    const val TIMEOUT = "E_TIMEOUT"
    const val BUSY = "E_BUSY"
    const val CANCELLED = "E_CANCELLED"

    // 鉴权 / 提权
    const val AUTH_FAILED = "E_AUTH_FAILED"
    const val NO_PRIVILEGE = "E_NO_PRIVILEGE"
    const val PERMISSION_DENIED = "E_PERMISSION_DENIED"

    // 终端 / 投屏 / 输入
    const val SESSION_NOT_FOUND = "E_SESSION_NOT_FOUND"
    const val SCREEN_PERMISSION_REQUIRED = "E_SCREEN_PERMISSION_REQUIRED"
    const val SCREEN_ALREADY_RUNNING = "E_SCREEN_ALREADY_RUNNING"
    const val SCREEN_NOT_RUNNING = "E_SCREEN_NOT_RUNNING"
    const val SCREEN_UNAVAILABLE = "E_SCREEN_UNAVAILABLE"
    const val ENCODER_ERROR = "E_ENCODER_ERROR"
    const val UNSUPPORTED_TEXT = "E_UNSUPPORTED_TEXT"
    const val INPUT_FAILED = "E_INPUT_FAILED"

    // 文件
    const val NOT_FOUND = "E_NOT_FOUND"
    const val ALREADY_EXISTS = "E_ALREADY_EXISTS"
    const val INVALID_PATH = "E_INVALID_PATH"
    const val IS_DIRECTORY = "E_IS_DIRECTORY"
    const val NOT_DIRECTORY = "E_NOT_DIRECTORY"
    const val NOT_EMPTY = "E_NOT_EMPTY"
    const val IO = "E_IO"
    const val TOO_MANY_TRANSFERS = "E_TOO_MANY_TRANSFERS"
    const val TRANSFER_NOT_FOUND = "E_TRANSFER_NOT_FOUND"
    const val RESUME_MISMATCH = "E_RESUME_MISMATCH"
    const val CHECKSUM_MISMATCH = "E_CHECKSUM_MISMATCH"

    // 应用管理
    const val INSTALL_FAILED = "E_INSTALL_FAILED"
    const val INSTALL_NOT_FOUND = "E_INSTALL_NOT_FOUND"
    const val PACKAGE_NOT_FOUND = "E_PACKAGE_NOT_FOUND"
}

/** 文本消息 type 字段的全部取值（统一信封，详见 docs/PROTOCOL.md）。 */
object Msg {
    // ---- 握手 / 心跳 / 设备 ----
    const val HELLO = "hello"                      // C -> S 事件（连接建立后第一条）
    const val HELLO_ACK = "hello.ack"              // S -> C 响应 hello
    const val PING = "ping"                        // C -> S 请求（也是 S -> C 请求）
    const val PONG = "pong"                        // 对 ping 的响应
    const val DEVICE_INFO = "device.info"          // C -> S 事件（权限模式/设备信息变化时重发）
    const val DEVICE_INFO_GET = "device.info.get"  // S -> C 请求
    const val DEVICE_STATUS = "device.status"      // C -> S 事件（周期上报）+ 响应 device.status.get
    const val DEVICE_STATUS_GET = "device.status.get" // S -> C 请求

    // ---- 终端 ----
    const val TERMINAL_OPEN = "terminal.open"      // S -> C 请求
    const val TERMINAL_RESIZE = "terminal.resize"  // S -> C 请求
    const val TERMINAL_CLOSE = "terminal.close"    // S -> C 请求
    const val TERMINAL_EXIT = "terminal.exit"      // C -> S 事件

    // ---- 投屏 ----
    const val SCREEN_START = "screen.start"        // S -> C 请求
    const val SCREEN_STOP = "screen.stop"          // S -> C 请求
    const val SCREEN_KEYFRAME = "screen.keyframe"  // S -> C 请求
    const val SCREEN_CONFIG = "screen.config"      // C -> S 事件（旋转/尺寸变化）
    const val SCREEN_STOPPED = "screen.stopped"    // C -> S 事件

    // ---- 输入注入 ----
    const val INPUT_TOUCH = "input.touch"          // S -> C 请求（down / move / up 流）
    const val INPUT_TAP = "input.tap"              // S -> C 请求
    const val INPUT_SWIPE = "input.swipe"          // S -> C 请求
    const val INPUT_TEXT = "input.text"            // S -> C 请求
    const val INPUT_KEY = "input.key"              // S -> C 请求（远程按键/休眠/唤醒）
    const val INPUT_ERROR = "input.error"          // C -> S 事件

    // ---- 文件 ----
    const val FILE_LIST = "file.list"              // S -> C 请求
    const val FILE_STAT = "file.stat"              // S -> C 请求
    const val FILE_MKDIR = "file.mkdir"            // S -> C 请求
    const val FILE_RENAME = "file.rename"          // S -> C 请求
    const val FILE_DELETE = "file.delete"          // S -> C 请求
    const val FILE_DOWNLOAD_START = "file.download.start"   // S -> C 请求
    const val FILE_DOWNLOAD_CANCEL = "file.download.cancel" // S -> C 请求
    const val FILE_UPLOAD_START = "file.upload.start"       // S -> C 请求
    const val FILE_UPLOAD_COMPLETE = "file.upload.complete" // S -> C 请求
    const val FILE_UPLOAD_CANCEL = "file.upload.cancel"     // S -> C 请求
    const val FILE_TRANSFER_PROGRESS = "file.transfer.progress" // C -> S 事件
    const val FILE_TRANSFER_COMPLETE = "file.transfer.complete" // C -> S 事件
    const val FILE_TRANSFER_FAILED = "file.transfer.failed"     // C -> S 事件

    // ---- 应用管理 ----
    const val APP_LIST = "app.list"                // S -> C 请求
    const val APP_INSTALL_START = "app.install.start"       // S -> C 请求
    const val APP_INSTALL_COMPLETE = "app.install.complete" // S -> C 请求
    const val APP_INSTALL_CANCEL = "app.install.cancel"     // S -> C 请求
    const val APP_INSTALL_PROGRESS = "app.install.progress" // C -> S 事件
    const val APP_UNINSTALL = "app.uninstall"      // S -> C 请求
    const val APP_FORCE_STOP = "app.forceStop"     // S -> C 请求
    const val APP_LAUNCH = "app.launch"            // S -> C 请求
    const val APP_SET_ENABLED = "app.setEnabled"   // S -> C 请求
}