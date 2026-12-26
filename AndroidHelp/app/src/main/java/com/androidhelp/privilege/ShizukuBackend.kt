package com.androidhelp.privilege

import android.content.Context
import com.androidhelp.protocol.ErrorCode
import rikka.shizuku.Shizuku
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Shizuku 后端：通过 Shizuku 服务以 shell（uid=2000）或 root（uid=0）身份启动进程。
 *
 * 注意：Shizuku API 13.1.5 已把 `Shizuku.newProcess(String[], String[], String)` 改为 private，
 * 官方说明计划在后续版本移除（推荐改用 UserService）。由于本应用需要以提权身份启动
 * 原生 PTY helper 与长驻 shell，这里通过反射调用该方法；若未来版本彻底移除，
 * 检测阶段会把 Shizuku 标记为 INCOMPATIBLE 并给出明确提示（见 README 已知限制）。
 */
class ShizukuBackend : PrivilegeBackend {
    override val mode: PrivilegeMode = PrivilegeMode.SHIZUKU

    private val newProcessMethod: Method? by lazy {
        runCatching {
            Shizuku::class.java
                .getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java,
                )
                .apply { isAccessible = true }
        }.getOrNull()
    }

    val isProcessApiAvailable: Boolean get() = newProcessMethod != null

    override suspend fun exec(cmd: String, timeoutMs: Long): ShellResult =
        ProcessUtils.execProcess({ newShellProcess(cmd) }, timeoutMs)

    override fun newProcess(argv: List<String>, env: Map<String, String>?, cwd: String?): Process {
        val method = newProcessMethod ?: throw PrivilegeException(
            "当前 Shizuku 版本不支持进程接口（newProcess 已被移除）",
            ErrorCode.UNSUPPORTED,
        )
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            throw PrivilegeException("Shizuku 服务未运行或连接已断开")
        }
        val envArray = (env ?: defaultEnv()).map { "${it.key}=${it.value}" }.toTypedArray()
        try {
            val result = method.invoke(null, argv.toTypedArray(), envArray, cwd)
            return result as Process
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            val msg = cause.message ?: cause.javaClass.simpleName
            throw PrivilegeException("Shizuku 启动进程失败：$msg")
        } catch (e: Exception) {
            throw PrivilegeException("Shizuku 启动进程失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

        /** Shizuku 启动的进程使用的最小环境变量集合（与 adb shell 保持一致的关键项）。 */
        fun defaultEnv(): Map<String, String> = mapOf(
            "PATH" to "/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin:/data/local/tmp",
            "ANDROID_ROOT" to "/system",
            "ANDROID_DATA" to "/data",
            "HOME" to "/data/local/tmp",
            "TMPDIR" to "/data/local/tmp",
            "TERM" to "xterm-256color",
        )

        fun isInstalled(context: Context): Boolean = runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }
}