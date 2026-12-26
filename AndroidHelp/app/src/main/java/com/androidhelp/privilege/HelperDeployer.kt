package com.androidhelp.privilege

import android.content.Context
import android.os.Build
import com.androidhelp.log.LogRepository
import com.androidhelp.protocol.ErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * 把打包在 APK 里的 PTY helper（libpty_helper.so）部署到 /data/local/tmp/androidhelp/，
 * 使其可被执行：
 *   - App 进程自身无权写 /data/local/tmp，因此通过提权 shell 执行 `cat > 文件` 并从 stdin 灌入字节；
 *   - 用 chmod 700 + 原子 mv 覆盖，避免半截文件被执行；
 *   - 同一提权模式（root / shizuku）只需部署一次。
 *
 * 之所以不直接执行 nativeLibraryDir 里的 .so：AGP 默认 extractNativeLibs=false 时那里可能
 * 没有实体文件，且 shell/root 域对 /data/app 的 SELinux 执行权限不可靠；/data/local/tmp 是
 * shell 域可执行的标准位置。
 */
class HelperDeployer(
    private val context: Context,
    private val log: LogRepository,
) {
    @Volatile
    private var deployedFor: PrivilegeMode? = null

    /** 调用方（除本类外）使用的 helper 绝对路径。 */
    val helperPath: String = "$REMOTE_DIR/$HELPER_NAME"

    /** 确保 helper 已部署，返回远端可执行文件路径。 */
    suspend fun ensureDeployed(backend: PrivilegeBackend): String = withContext(Dispatchers.IO) {
        if (deployedFor == backend.mode) return@withContext helperPath
        val bytes = readHelperBytes()
        if (bytes.isEmpty()) {
            throw PrivilegeException(
                "安装包中缺少 libpty_helper.so（请确认编译时包含 native 库）",
                ErrorCode.INTERNAL,
            )
        }
        val tmpPath = "$helperPath.tmp"
        val script = "mkdir -p $REMOTE_DIR && cat > $tmpPath && chmod 700 $tmpPath && mv $tmpPath $helperPath"
        val process: Process = backend.newShellProcess(script)

        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outThread = Thread({ stdout.append(ProcessUtils.drainToString(process.inputStream, 64 * 1024)) }, "ah-helper-out")
            .apply { isDaemon = true; start() }
        val errThread = Thread({ stderr.append(ProcessUtils.drainToString(process.errorStream, 64 * 1024)) }, "ah-helper-err")
            .apply { isDaemon = true; start() }

        try {
            process.outputStream.use { out ->
                out.write(bytes)
                out.flush()
            }
        } catch (e: IOException) {
            runCatching { process.destroy() }
            throw PrivilegeException("部署 PTY helper 失败：${e.message}", ErrorCode.INTERNAL)
        }

        val exited = waitForProcess(process, 10_000L)
        val exitCode = if (exited) runCatching { process.exitValue() }.getOrDefault(-1) else {
            process.destroy()
            -1
        }
        outThread.join(1000)
        errThread.join(1000)
        if (!exited || exitCode != 0) {
            val err = stderr.toString().trim().ifEmpty { stdout.toString().trim().ifEmpty { "exit=$exitCode" } }
            throw PrivilegeException("部署 PTY helper 失败（exit=$exitCode）：$err", ErrorCode.INTERNAL)
        }
        deployedFor = backend.mode
        log.i(TAG, "PTY helper 已部署到 $helperPath（${bytes.size} 字节）")
        helperPath
    }

    /** 重置部署标记（提权模式切换后调用，下次使用时重新部署）。 */
    fun invalidate() {
        deployedFor = null
    }

    /** 读取 helper 二进制：优先 nativeLibraryDir，否则直接从 APK 的 lib/<abi>/ 条目读取。 */
    private fun readHelperBytes(): ByteArray {
        val libFile = File(context.applicationInfo.nativeLibraryDir ?: "", HELPER_NAME)
        if (libFile.isFile && libFile.length() > 0) {
            return runCatching { libFile.readBytes() }.getOrElse { ByteArray(0) }
        }
        val apkPath = context.applicationInfo.sourceDir ?: return ByteArray(0)
        val abis = Build.SUPPORTED_ABIS ?: arrayOf("arm64-v8a")
        return runCatching {
            ZipFile(apkPath).use { zip ->
                for (abi in abis) {
                    val entry = zip.getEntry("lib/$abi/$HELPER_NAME") ?: continue
                    return zip.getInputStream(entry).use { it.readBytes() }
                }
                ByteArray(0)
            }
        }.getOrElse { ByteArray(0) }
    }

    companion object {
        private const val TAG = "HelperDeployer"
        private const val REMOTE_DIR = "/data/local/tmp/androidhelp"
        private const val HELPER_NAME = "libpty_helper.so"
    }
}