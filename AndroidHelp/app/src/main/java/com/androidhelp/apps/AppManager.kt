package com.androidhelp.apps

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.androidhelp.connection.HandlerOutcome
import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.privilege.ProcessUtils
import com.androidhelp.privilege.waitForProcess
import com.androidhelp.protocol.AppInfo
import com.androidhelp.protocol.AppInstallCancelPayload
import com.androidhelp.protocol.AppInstallCompletePayload
import com.androidhelp.protocol.AppInstallProgressPayload
import com.androidhelp.protocol.AppInstallResult
import com.androidhelp.protocol.AppInstallStartPayload
import com.androidhelp.protocol.AppInstallStartResult
import com.androidhelp.protocol.AppLaunchPayload
import com.androidhelp.protocol.AppListPayload
import com.androidhelp.protocol.AppListResult
import com.androidhelp.protocol.AppOpResult
import com.androidhelp.protocol.AppPackagePayload
import com.androidhelp.protocol.AppSetEnabledPayload
import com.androidhelp.protocol.AppUninstallPayload
import com.androidhelp.protocol.BinaryFrame
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.JsonCodec
import com.androidhelp.protocol.Msg
import com.androidhelp.protocol.Protocol
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.util.shellQuote
import com.androidhelp.util.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 应用管理：
 *  - 列表：通过 PackageManager 读取（Manifest 声明了 QUERY_ALL_PACKAGES），含包名/应用名/版本/是否系统应用/是否启用；
 *  - 安装：控制端按 256KB 分块发送 APK（APP_INSTALL_DATA 二进制帧，offset 连续校验），
 *          客户端流式写入 /data/local/tmp/androidhelp/install-<id>.apk，落盘并校验 sha256 后执行
 *          `pm install -r --user 0 <apk>`（以提权身份），结束后清理临时文件；
 *  - 卸载 / 强行停止 / 启动 / 停用 / 启用：通过提权 shell 的 pm / am / monkey 命令执行，
 *          返回 success + 原始输出（错误信息原样带回）。
 */
class AppManager(
    context: Context,
    private val scope: CoroutineScope,
    private val log: LogRepository,
    private val privilegeManager: PrivilegeManager,
) {
    private val appContext = context.applicationContext
    private val nextInstallId = AtomicInteger(1)
    private val installLock = Any()

    @Volatile
    private var installTask: InstallTask? = null

    private class InstallTask(
        val installId: Int,
        val totalSize: Long,
        val expectedSha256: String?,
        val tempPath: String,
    ) {
        val lock = Any()
        val channel = Channel<ByteArray>(CHANNEL_CAPACITY)
        val finished = CompletableDeferred<InstallWriteResult>()
        var nextExpectedOffset: Long = 0L
        @Volatile var aborted: Boolean = false
        @Volatile var abortError: ProtocolException? = null
        @Volatile var cancelled: Boolean = false
        @Volatile var process: Process? = null
    }

    private class InstallWriteResult(
        val ok: Boolean,
        val error: ProtocolException? = null,
        val sha256: String? = null,
        val bytesWritten: Long = 0,
    )

    // ------------------------------------------------------------------
    // 应用列表
    // ------------------------------------------------------------------

    suspend fun list(payload: AppListPayload): AppListResult {
        val pm = appContext.packageManager
        val apps: List<ApplicationInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
        }
        val result = ArrayList<AppInfo>(apps.size)
        for (ai in apps) {
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (!payload.includeSystem && isSystem) continue
            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(ai.packageName)
            var versionName: String? = null
            var versionCode = 0L
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val pi = pm.getPackageInfo(ai.packageName, PackageManager.PackageInfoFlags.of(0))
                    versionName = pi.versionName
                    versionCode = packageLongVersionCode(pi)
                } else {
                    @Suppress("DEPRECATION")
                    val pi = pm.getPackageInfo(ai.packageName, 0)
                    versionName = pi.versionName
                    @Suppress("DEPRECATION")
                    versionCode = pi.versionCode.toLong()
                }
            }
            result.add(
                AppInfo(
                    packageName = ai.packageName,
                    label = label,
                    versionName = versionName,
                    versionCode = versionCode,
                    isSystem = isSystem,
                    enabled = ai.enabled,
                )
            )
        }
        result.sortWith(compareBy<AppInfo> { if (it.isSystem) 1 else 0 }.thenBy { it.label.lowercase() })
        log.d(TAG, "列出应用：${result.size} 个（includeSystem=${payload.includeSystem}）")
        return AppListResult(result)
    }

    private fun packageLongVersionCode(pi: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else {
            @Suppress("DEPRECATION")
            pi.versionCode.toLong()
        }

    // ------------------------------------------------------------------
    // APK 流式安装
    // ------------------------------------------------------------------

    suspend fun startInstall(payload: AppInstallStartPayload): HandlerOutcome {
        if (payload.size <= 0) throw ProtocolException(ErrorCode.BAD_REQUEST, "APK size 必须大于 0")
        val sha = payload.sha256?.lowercase()
        if (sha != null && !Regex("^[0-9a-f]{64}$").matches(sha)) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "sha256 必须是 64 位十六进制字符串")
        }
        val id = nextInstallId.getAndIncrement()
        val task = InstallTask(id, payload.size, sha, "$INSTALL_DIR/install-$id.apk")
        synchronized(installLock) {
            if (installTask != null) throw ProtocolException(ErrorCode.BUSY, "已有 APK 安装任务进行中，请等待完成或取消")
            installTask = task
        }
        log.i(TAG, "开始接收 APK #$id（size=${payload.size}，fileName=${payload.fileName ?: "-"}）")
        return HandlerOutcome(
            payload = JsonCodec.encodePayload(AppInstallStartResult(installId = id, chunkSize = Protocol.DEFAULT_FILE_CHUNK_SIZE)),
            afterResponse = { scope.launch(Dispatchers.IO) { runInstallWriter(task) } },
        )
    }

    /** 处理二进制帧 APP_INSTALL_DATA（channelId = installId）。 */
    fun onInstallChunk(frame: BinaryFrame) {
        val task = installTask
        if (task == null || task.installId != frame.channelId) {
            log.d(TAG, "收到未知安装任务 #${frame.channelId} 的数据块，已忽略")
            return
        }
        val offset = BinaryFrame.offsetOf(frame.payload)
        val data = BinaryFrame.dataOf(frame.payload)
        if (offset < 0) {
            abortInstall(task, ProtocolException(ErrorCode.BAD_REQUEST, "APK 数据块缺少 offset 头"))
            return
        }
        synchronized(task.lock) {
            if (task.aborted || task.cancelled) return
            if (offset != task.nextExpectedOffset) {
                abortInstallLocked(
                    task,
                    ProtocolException(ErrorCode.IO, "APK 数据块 offset 不连续：期望 ${task.nextExpectedOffset}，收到 $offset"),
                )
                return
            }
            if (offset + data.size > task.totalSize) {
                abortInstallLocked(task, ProtocolException(ErrorCode.IO, "APK 数据超过声明的 size（${task.totalSize}）"))
                return
            }
            if (data.isEmpty()) return
            if (task.channel.trySend(data).isFailure) {
                abortInstallLocked(task, ProtocolException(ErrorCode.BUSY, "APK 写入速度跟不上网络速度（缓冲区已满），请降低发送速率"))
                return
            }
            task.nextExpectedOffset += data.size
        }
    }

    private fun abortInstall(task: InstallTask, e: ProtocolException) {
        synchronized(task.lock) { abortInstallLocked(task, e) }
    }

    private fun abortInstallLocked(task: InstallTask, e: ProtocolException) {
        if (task.aborted) return
        task.aborted = true
        task.abortError = e
        task.channel.close(e)
        runCatching { task.process?.destroy() }
    }

    private suspend fun runInstallWriter(task: InstallTask) {
        var process: Process? = null
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var result = InstallWriteResult(ok = false, error = ProtocolException(ErrorCode.IO, "APK 接收未完成"))
        try {
            val backend = privilegeManager.requireBackend()
            val cmd = "mkdir -p $INSTALL_DIR && cat > ${shellQuote(task.tempPath)}"
            val p = backend.newShellProcess(cmd, null)
            process = p
            task.process = p
            val errBuf = StringBuilder()
            val errJob = scope.launch(Dispatchers.IO) {
                errBuf.append(ProcessUtils.drainToString(p.errorStream, 64 * 1024))
            }
            val out = p.outputStream
            var lastProgressAt = 0L
            var lastPct = -1
            try {
                for (chunk in task.channel) {
                    out.write(chunk)
                    out.flush()
                    digest.update(chunk)
                    written += chunk.size
                    val now = SystemClock.elapsedRealtime()
                    val pct = ((written * 100) / task.totalSize).toInt()
                    if (now - lastProgressAt >= 500L || pct - lastPct >= 5) {
                        lastProgressAt = now
                        lastPct = pct
                        transportSendProgress(task.installId, written, task.totalSize)
                    }
                }
            } catch (e: ProtocolException) {
                throw e
            } catch (e: IOException) {
                throw ProtocolException(ErrorCode.IO, "写入 APK 临时文件失败：${e.message ?: e.javaClass.simpleName}")
            }
            out.close()
            val exited = waitForProcess(p, 10_000L)
            if (!exited) {
                p.destroy()
                waitForProcess(p, 1_000L)
            }
            errJob.join()
            val exit = if (exited) runCatching { p.exitValue() }.getOrDefault(-1) else -1
            if (exit != 0) {
                val err = errBuf.toString().trim()
                throw ProtocolException(ErrorCode.IO, "写入 APK 临时文件失败：${err.ifEmpty { "exit=$exit" }}")
            }
            if (written != task.totalSize) {
                throw ProtocolException(ErrorCode.IO, "APK 接收不完整：已接收 $written / ${task.totalSize} 字节")
            }
            result = InstallWriteResult(ok = true, sha256 = digest.digest().toHex(), bytesWritten = written)
        } catch (e: ProtocolException) {
            result = InstallWriteResult(false, e, bytesWritten = written)
        } catch (e: Exception) {
            result = InstallWriteResult(
                ok = false,
                error = ProtocolException(ErrorCode.IO, e.message ?: e.javaClass.simpleName),
                bytesWritten = written,
            )
        } finally {
            runCatching { process?.destroy() }
            task.finished.complete(result)
        }
    }

    private fun transportSendProgress(installId: Int, received: Long, total: Long) {
        // 进度事件通过 Application 级传输出口发送；AppManager 不持有 Transport 引用，由 AppGraph 注入
        progressSender?.invoke(
            Msg.APP_INSTALL_PROGRESS,
            JsonCodec.encodePayload(AppInstallProgressPayload(installId, received, total)),
        )
    }

    /** 由 AppGraph 注入：发送 Events（进度等）。 */
    @Volatile
    var progressSender: ((String, kotlinx.serialization.json.JsonElement) -> Unit)? = null

    /** 处理 app.install.complete：等待落盘与校验，然后以提权身份执行 pm install。 */
    suspend fun completeInstall(payload: AppInstallCompletePayload): AppInstallResult {
        val task = synchronized(installLock) {
            val t = installTask
            if (t == null || t.installId != payload.installId) {
                throw ProtocolException(ErrorCode.INSTALL_NOT_FOUND, "安装任务不存在：${payload.installId}")
            }
            installTask = null
            t
        }
        try {
            synchronized(task.lock) {
                if (task.aborted) throw task.abortError ?: ProtocolException(ErrorCode.IO, "APK 数据接收已中止")
            }
            if (task.cancelled) return AppInstallResult(payload.installId, success = false, message = "安装已取消")
            task.channel.close()
            val result = withTimeoutOrNull(30_000L) { task.finished.await() }
                ?: return AppInstallResult(payload.installId, success = false, message = "等待 APK 写入临时文件超时")
            if (!result.ok) throw result.error ?: ProtocolException(ErrorCode.IO, "写入 APK 临时文件失败")
            if (result.bytesWritten != task.totalSize) {
                throw ProtocolException(ErrorCode.IO, "APK 接收不完整：已接收 ${result.bytesWritten} / ${task.totalSize} 字节")
            }
            if (task.expectedSha256 != null && result.sha256 != task.expectedSha256) {
                throw ProtocolException(
                    ErrorCode.CHECKSUM_MISMATCH,
                    "APK SHA-256 校验失败：期望 ${task.expectedSha256}，实际 ${result.sha256 ?: "未知"}",
                )
            }
            val backend = privilegeManager.requireBackend()
            log.i(TAG, "APK 接收完成（${result.bytesWritten} 字节），开始执行 pm install")
            val r = backend.exec("pm install -r --user 0 ${shellQuote(task.tempPath)}", 180_000L)
            val output = r.combined.trim()
            val success = r.success && output.contains("Success", ignoreCase = true) && !output.contains("Failure", ignoreCase = true)
            log.i(TAG, "pm install 结果（exit=${r.exitCode}）：${output.take(300)}")
            return AppInstallResult(
                installId = task.installId,
                success = success,
                message = output.ifEmpty { if (r.timedOut) "pm install 执行超时" else "exit=${r.exitCode}" },
            )
        } finally {
            runCatching { privilegeManager.backend?.exec("rm -f -- ${shellQuote(task.tempPath)}") }
        }
    }

    suspend fun cancelInstall(payload: AppInstallCancelPayload): Boolean {
        val task = synchronized(installLock) {
            val t = installTask
            if (t != null && t.installId == payload.installId) {
                installTask = null
                t
            } else {
                null
            }
        } ?: throw ProtocolException(ErrorCode.INSTALL_NOT_FOUND, "安装任务不存在：${payload.installId}")
        task.cancelled = true
        runCatching { task.channel.close(CancellationException("install cancelled")) }
        runCatching { task.process?.destroy() }
        runCatching { privilegeManager.backend?.exec("rm -f -- ${shellQuote(task.tempPath)}") }
        log.i(TAG, "已取消 APK 安装 #${task.installId}")
        return true
    }

    /** 连接断开/服务销毁时清理进行中的安装任务（不发事件）。 */
    fun cancelActiveInstall(reason: String) {
        val task = synchronized(installLock) {
            val t = installTask
            installTask = null
            t
        } ?: return
        task.cancelled = true
        runCatching { task.channel.close(CancellationException(reason)) }
        runCatching { task.process?.destroy() }
        scope.launch(Dispatchers.IO) {
            runCatching { privilegeManager.backend?.exec("rm -f -- ${shellQuote(task.tempPath)}") }
        }
        log.i(TAG, "已中止 APK 安装任务 #${task.installId}：$reason")
    }

    // ------------------------------------------------------------------
    // 卸载 / 强行停止 / 启动 / 停用 / 启用
    // ------------------------------------------------------------------

    suspend fun uninstall(payload: AppUninstallPayload): AppOpResult {
        val pkg = validatePackage(payload.packageName)
        val keep = if (payload.keepData) "-k " else ""
        val r = execPrivileged("pm uninstall ${keep}--user 0 $pkg", 60_000L)
        return toOpResult(r, "卸载失败")
    }

    suspend fun forceStop(payload: AppPackagePayload): AppOpResult {
        val pkg = validatePackage(payload.packageName)
        val r = execPrivileged("am force-stop $pkg", 15_000L)
        return toOpResult(r, "强行停止失败")
    }

    suspend fun launch(payload: AppLaunchPayload): AppOpResult {
        val pkg = validatePackage(payload.packageName)
        val activity = payload.activity?.trim()?.takeIf { it.isNotEmpty() }
        if (activity != null) {
            if (!Regex("^[A-Za-z0-9_.$/]+$").matches(activity)) {
                throw ProtocolException(ErrorCode.BAD_REQUEST, "activity 名称包含非法字符：${payload.activity}")
            }
            val component = if (activity.contains('/')) "$pkg/$activity" else "$pkg/$activity"
            val r = execPrivileged("am start -n ${shellQuote(component)}", 20_000L)
            val out = r.combined.trim()
            val success = r.success && !out.contains("Error", ignoreCase = true) && !out.contains("Exception", ignoreCase = true)
            return AppOpResult(success = success, output = out, message = if (success) null else out.ifEmpty { "am start 失败（exit=${r.exitCode}）" })
        }
        val r = execPrivileged("monkey -p $pkg -c android.intent.category.LAUNCHER 1", 20_000L)
        val out = r.combined.trim()
        val lower = out.lowercase()
        val success = r.success && !lower.contains("no activities") && !lower.contains("aborted") && lower.contains("events injected: 1")
        return AppOpResult(
            success = success,
            output = out,
            message = if (success) null else out.ifEmpty { "monkey 启动失败（exit=${r.exitCode}）" },
        )
    }

    suspend fun setEnabled(payload: AppSetEnabledPayload): AppOpResult {
        val pkg = validatePackage(payload.packageName)
        val cmd = if (payload.enabled) "pm enable --user 0 $pkg" else "pm disable-user --user 0 $pkg"
        val r = execPrivileged(cmd, 20_000L)
        return toOpResult(r, if (payload.enabled) "启用失败" else "停用失败")
    }

    private suspend fun execPrivileged(cmd: String, timeoutMs: Long) =
        privilegeManager.requireBackend().exec(cmd, timeoutMs)

    private fun toOpResult(r: com.androidhelp.privilege.ShellResult, fallback: String): AppOpResult {
        val out = r.combined.trim()
        val lower = out.lowercase()
        val failed = !r.success || lower.contains("failure") || lower.contains("error") || lower.contains("exception") || lower.contains("does not exist")
        return AppOpResult(
            success = !failed,
            output = out,
            message = if (failed) "$fallback：${out.ifEmpty { "exit=${r.exitCode}" }}" else null,
        )
    }

    private fun validatePackage(packageName: String): String {
        val p = packageName.trim()
        if (!Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$").matches(p)) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "非法的包名：$packageName")
        }
        return p
    }

    companion object {
        private const val TAG = "AppManager"
        private const val INSTALL_DIR = "/data/local/tmp/androidhelp"
        private const val CHANNEL_CAPACITY = 32
    }
}