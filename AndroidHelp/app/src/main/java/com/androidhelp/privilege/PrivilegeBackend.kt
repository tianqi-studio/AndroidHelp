package com.androidhelp.privilege

import com.androidhelp.protocol.ErrorCode
import com.androidhelp.util.shellQuote

/** 提权方式：root 优先，Shizuku 兜底，都没有则为 NONE。 */
enum class PrivilegeMode(val wire: String, val displayName: String) {
    ROOT("root", "Root"),
    SHIZUKU("shizuku", "Shizuku"),
    NONE("none", "未授权");

    companion object {
        fun fromWire(value: String?): PrivilegeMode =
            entries.firstOrNull { it.wire == value } ?: NONE
    }
}

/** 一条 shell 命令的执行结果。 */
data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
) {
    val success: Boolean get() = exitCode == 0 && !timedOut

    val combined: String
        get() = buildString {
            if (stdout.isNotEmpty()) append(stdout)
            if (stderr.isNotEmpty()) {
                if (isNotEmpty() && !endsWith("\n")) append('\n')
                append(stderr)
            }
        }

    /** 取第一条非空错误信息，用于协议响应的 error.message。 */
    val errorSummary: String
        get() = (stderr.lineSequence().firstOrNull { it.isNotBlank() }
            ?: stdout.lineSequence().firstOrNull { it.isNotBlank() }
            ?: if (timedOut) "命令执行超时" else "exit=$exitCode").trim()
}

/** 提权相关业务异常（code 取 ErrorCode 中的常量）。 */
class PrivilegeException(
    message: String,
    val code: String = ErrorCode.NO_PRIVILEGE,
) : Exception(message)

/**
 * 提权后端统一抽象：所有需要高权限的能力（PTY、输入注入、任意路径文件读写、
 * pm/am/input 等命令、按键锁屏、部分状态采集）都必须通过它执行，
 * 业务代码禁止直接 `Runtime.exec("su ...")`。
 */
interface PrivilegeBackend {
    val mode: PrivilegeMode

    /** 以提权身份执行一条 sh 命令，捕获 stdout/stderr/退出码，带超时（超时会强杀进程）。 */
    suspend fun exec(cmd: String, timeoutMs: Long = 15_000L): ShellResult

    /**
     * 以提权身份启动一个长驻进程（直接 exec argv，不经过 sh 解释）。
     * @param env 额外环境变量；null 时使用后端默认环境
     * @param cwd 工作目录，可为 null
     * 调用方负责读写三个流、等待并销毁进程。
     */
    fun newProcess(argv: List<String>, env: Map<String, String>? = null, cwd: String? = null): Process

    /** 启动 `sh -c <cmd>` 长驻进程（输入注入、文件流式读写等）。 */
    fun newShellProcess(cmd: String, env: Map<String, String>? = null): Process =
        newProcess(listOf("sh", "-c", cmd), env, null)
}

/**
 * 把 argv / env / cwd 拼成一条可供 `su -c` 的 sh 命令。
 * 所有参数都经过单引号转义，避免注入。
 * 生成形如：cd '<cwd>' && exec env 'K=V' ... '<argv0>' '<argv1>' ...
 * 注意 `exec` 必须在 `env` 之前（`env ... exec ...` 会把 exec 当作外部程序而失败）。
 */
fun buildExecCommand(argv: List<String>, env: Map<String, String>?, cwd: String?): String = buildString {
    if (!cwd.isNullOrBlank()) {
        append("cd ").append(shellQuote(cwd)).append(" && ")
    }
    append("exec ")
    if (!env.isNullOrEmpty()) {
        append("env ")
        for ((k, v) in env) {
            append(shellQuote("$k=$v")).append(' ')
        }
    }
    for (arg in argv) {
        append(shellQuote(arg)).append(' ')
    }
}