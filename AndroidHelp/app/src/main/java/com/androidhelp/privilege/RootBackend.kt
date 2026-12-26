package com.androidhelp.privilege

import java.io.IOException

/** Root 后端：所有命令通过 `su -c` 以 uid=0 执行。 */
class RootBackend : PrivilegeBackend {
    override val mode: PrivilegeMode = PrivilegeMode.ROOT

    override suspend fun exec(cmd: String, timeoutMs: Long): ShellResult =
        ProcessUtils.execProcess({ ProcessBuilder("su", "-c", cmd).start() }, timeoutMs)

    override fun newProcess(argv: List<String>, env: Map<String, String>?, cwd: String?): Process {
        val cmd = buildExecCommand(argv, env, cwd)
        try {
            return ProcessBuilder("su", "-c", cmd).start()
        } catch (e: IOException) {
            throw PrivilegeException("无法启动 su：${e.message}")
        }
    }

    companion object {
        private val UID0_REGEX = Regex("""uid=0\(""")

        /** 探测 root：`su -c id` 能在超时时间内返回 uid=0。首次授权时可能弹出 Magisk/SuperSU 确认框，所以超时放宽到 15 秒。 */
        suspend fun probe(): Boolean {
            val r = ProcessUtils.execProcess({ ProcessBuilder("su", "-c", "id").start() }, 15_000L)
            return r.success && UID0_REGEX.containsMatchIn(r.stdout)
        }
    }
}