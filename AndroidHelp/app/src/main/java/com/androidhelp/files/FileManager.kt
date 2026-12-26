package com.androidhelp.files

import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.privilege.ShellResult
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.FileDeletePayload
import com.androidhelp.protocol.FileDeleteResult
import com.androidhelp.protocol.FileEntry
import com.androidhelp.protocol.FileListPayload
import com.androidhelp.protocol.FileListResult
import com.androidhelp.protocol.FileMkdirPayload
import com.androidhelp.protocol.FileMkdirResult
import com.androidhelp.protocol.FileRenamePayload
import com.androidhelp.protocol.FileRenameResult
import com.androidhelp.protocol.FileStatPayload
import com.androidhelp.protocol.FileStatResult
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.util.shellQuote

/**
 * 文件管理（列目录 / stat / 新建目录 / 重命名 / 删除）。
 * 所有操作都通过提权 shell（root 或 Shizuku 的 shell 身份）执行，
 * 因此 root 模式可访问任意路径；Shizuku 模式下受限目录会返回 E_PERMISSION_DENIED 而不是崩溃。
 *
 * 已知限制：文件名包含换行符（\n）时，目录列表的行格式无法正确解析（属于极端边角情况，README 已记录）。
 */
class FileManager(
    private val privilegeManager: PrivilegeManager,
    private val log: LogRepository,
) {
    /** 校验并规范化绝对路径：折叠 `.` 与 `..`，去除多余斜杠。 */
    fun normalizePath(raw: String): String {
        val p = raw.trim()
        if (p.isEmpty()) throw ProtocolException(ErrorCode.INVALID_PATH, "路径不能为空")
        if (!p.startsWith("/")) throw ProtocolException(ErrorCode.INVALID_PATH, "路径必须是绝对路径：$raw")
        if (p.contains('\u0000')) throw ProtocolException(ErrorCode.INVALID_PATH, "路径包含非法字符（NUL）")
        val stack = ArrayDeque<String>()
        for (seg in p.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        val normalized = "/" + stack.joinToString("/")
        return if (normalized.isEmpty()) "/" else normalized
    }

    private suspend fun exec(cmd: String, timeoutMs: Long = 20_000L): ShellResult =
        privilegeManager.requireBackend().exec(cmd, timeoutMs)

    // ------------------------------------------------------------------
    // list / stat
    // ------------------------------------------------------------------

    suspend fun list(payload: FileListPayload): FileListResult {
        val path = normalizePath(payload.path)
        val st = statOrNull(path) ?: throw ProtocolException(ErrorCode.NOT_FOUND, "路径不存在：$path")
        if (st.type != "dir") throw ProtocolException(ErrorCode.NOT_DIRECTORY, "不是目录：$path")

        val script = buildString {
            append("d=").append(shellQuote(path)).append("; ")
            append("for f in \"\$d\"/* \"\$d\"/.[!.]* \"\$d\"/..?*; do ")
            append("[ -e \"\$f\" ] || [ -L \"\$f\" ] || continue; ")
            append("if [ -L \"\$f\" ]; then t=link; elif [ -d \"\$f\" ]; then t=dir; elif [ -f \"\$f\" ]; then t=file; else t=other; fi; ")
            append("if [ -L \"\$f\" ]; then i=\$(stat -L -c '%a\t%s\t%Y' \"\$f\" 2>/dev/null || stat -c '%a\t%s\t%Y' \"\$f\" 2>/dev/null); else i=\$(stat -c '%a\t%s\t%Y' \"\$f\" 2>/dev/null); fi; ")
            append("printf '%s\\t%s\\t%s\\n' \"\$t\" \"\$i\" \"\$f\"; ")
            append("done")
        }
        val r = exec(script, 30_000L)
        if (!r.success && r.stdout.isBlank()) throw mapShellError(r, "读取目录失败")

        val entries = ArrayList<FileEntry>()
        for (line in r.stdout.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\t')
            if (parts.size < 2) continue
            val type = parts[0]
            val mode: String
            val size: Long
            val mtimeMs: Long
            val fullPath: String
            if (parts.size >= 5) {
                mode = parts[1]
                size = parts[2].toLongOrNull() ?: 0L
                mtimeMs = (parts[3].toLongOrNull() ?: 0L) * 1000L
                fullPath = parts.subList(4, parts.size).joinToString("\t")
            } else {
                mode = ""
                size = 0L
                mtimeMs = 0L
                fullPath = parts.last()
            }
            val name = fullPath.substringAfterLast('/').ifEmpty { fullPath }
            entries.add(FileEntry(name = name, path = fullPath, type = type, size = size, mtimeMs = mtimeMs, mode = mode))
        }
        entries.sortWith(compareBy<FileEntry> { if (it.type == "dir") 0 else 1 }.thenBy { it.name.lowercase() })
        log.d(TAG, "列出目录 $path：${entries.size} 项")
        return FileListResult(path = path, entries = entries)
    }

    suspend fun stat(payload: FileStatPayload): FileStatResult {
        val path = normalizePath(payload.path)
        return statOrNull(path) ?: throw ProtocolException(ErrorCode.NOT_FOUND, "路径不存在：$path")
    }

    /** 返回规范化路径对应的 stat；不存在返回 null。 */
    suspend fun statOrNull(path: String): FileStatResult? {
        val p = shellQuote(path)
        val script = "p=$p; " +
            "if [ ! -e \"\$p\" ] && [ ! -L \"\$p\" ]; then " +
            "par=\$(dirname \"\$p\"); if [ -d \"\$par\" ] && { [ ! -x \"\$par\" ] || [ ! -r \"\$par\" ]; }; then exit 4; fi; exit 3; fi; " +
            "if [ -L \"\$p\" ]; then t=link; elif [ -d \"\$p\" ]; then t=dir; elif [ -f \"\$p\" ]; then t=file; else t=other; fi; " +
            "if [ -L \"\$p\" ]; then i=\$(stat -L -c '%a\t%s\t%Y' \"\$p\" 2>/dev/null || stat -c '%a\t%s\t%Y' \"\$p\" 2>/dev/null); else i=\$(stat -c '%a\t%s\t%Y' \"\$p\" 2>/dev/null); fi; " +
            "r=0; w=0; x=0; [ -r \"\$p\" ] && r=1; [ -w \"\$p\" ] && w=1; [ -x \"\$p\" ] && x=1; " +
            "printf '%s\\t%s\\t%s\\t%s\\t%s\\n' \"\$t\" \"\$i\" \"\$r\" \"\$w\" \"\$x\""
        val r = exec(script, 15_000L)
        if (r.exitCode == 3) return null
        if (r.exitCode == 4) throw ProtocolException(ErrorCode.PERMISSION_DENIED, "无权限访问路径：$path")
        val line = r.stdout.lineSequence().firstOrNull { it.isNotBlank() } ?: return null
        val parts = line.split('\t')
        if (parts.size < 7) return null
        val type = parts[0]
        val mode = parts[1]
        val size = parts[2].toLongOrNull() ?: 0L
        val mtimeMs = (parts[3].toLongOrNull() ?: 0L) * 1000L
        return FileStatResult(
            path = path,
            type = type,
            size = size,
            mtimeMs = mtimeMs,
            mode = mode,
            readable = parts[4] == "1",
            writable = parts[5] == "1",
            executable = parts[6] == "1",
        )
    }

    // ------------------------------------------------------------------
    // mkdir / rename / delete
    // ------------------------------------------------------------------

    suspend fun mkdir(payload: FileMkdirPayload): FileMkdirResult {
        val path = normalizePath(payload.path)
        val existing = statOrNull(path)
        if (existing != null) {
            if (existing.type == "dir") return FileMkdirResult(path = path) // 已存在目录：幂等成功
            throw ProtocolException(ErrorCode.ALREADY_EXISTS, "目标已存在且不是目录：$path")
        }
        if (path == "/") return FileMkdirResult(path = path)
        val cmd = if (payload.parents) "mkdir -p -- ${shellQuote(path)}" else "mkdir -- ${shellQuote(path)}"
        val r = exec(cmd)
        if (!r.success) throw mapShellError(r, "新建目录失败")
        log.i(TAG, "已新建目录：$path")
        return FileMkdirResult(path = path)
    }

    suspend fun rename(payload: FileRenamePayload): FileRenameResult {
        val src = normalizePath(payload.src)
        val dst = normalizePath(payload.dst)
        if (src == dst) throw ProtocolException(ErrorCode.BAD_REQUEST, "源路径与目标路径相同：$src")
        if (src == "/" || dst == "/") throw ProtocolException(ErrorCode.BAD_REQUEST, "不能重命名根目录")
        val srcStat = statOrNull(src) ?: throw ProtocolException(ErrorCode.NOT_FOUND, "源路径不存在：$src")
        if (statOrNull(dst) != null) throw ProtocolException(ErrorCode.ALREADY_EXISTS, "目标路径已存在：$dst")
        if (srcStat.type == "dir" && dst.startsWith("$src/")) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "不能把目录移动到它自己的子目录中")
        }
        val r = exec("mv -- ${shellQuote(src)} ${shellQuote(dst)}")
        if (!r.success) throw mapShellError(r, "重命名失败")
        log.i(TAG, "已重命名：$src → $dst")
        return FileRenameResult(src = src, dst = dst)
    }

    suspend fun delete(payload: FileDeletePayload): FileDeleteResult {
        val path = normalizePath(payload.path)
        if (path == "/") throw ProtocolException(ErrorCode.BAD_REQUEST, "拒绝删除根目录")
        val st = statOrNull(path) ?: throw ProtocolException(ErrorCode.NOT_FOUND, "路径不存在：$path")
        val cmd = when {
            st.type == "dir" && payload.recursive -> "rm -rf -- ${shellQuote(path)}"
            st.type == "dir" -> "rmdir -- ${shellQuote(path)}"
            else -> "rm -f -- ${shellQuote(path)}"
        }
        val r = exec(cmd, 60_000L)
        if (!r.success) throw mapShellError(r, "删除失败")
        log.i(TAG, "已删除（${if (st.type == "dir") "目录" else "文件"}${if (payload.recursive) "，递归" else ""}）：$path")
        return FileDeleteResult(path = path, deleted = 1)
    }

    /** 把 shell 的原始报错映射为协议错误码。 */
    fun mapShellError(r: ShellResult, fallbackMessage: String): ProtocolException {
        val text = r.combined.trim()
        val lower = text.lowercase()
        val code = when {
            "no such file" in lower || "not found" in lower -> ErrorCode.NOT_FOUND
            "permission denied" in lower || "operation not permitted" in lower || "read-only file system" in lower -> ErrorCode.PERMISSION_DENIED
            "file exists" in lower -> ErrorCode.ALREADY_EXISTS
            "directory not empty" in lower -> ErrorCode.NOT_EMPTY
            "not a directory" in lower -> ErrorCode.NOT_DIRECTORY
            "is a directory" in lower -> ErrorCode.IS_DIRECTORY
            else -> ErrorCode.IO
        }
        return ProtocolException(code, "$fallbackMessage：${text.ifEmpty { if (r.timedOut) "命令超时" else "exit=${r.exitCode}" }}")
    }

    companion object {
        private const val TAG = "FileManager"
    }
}