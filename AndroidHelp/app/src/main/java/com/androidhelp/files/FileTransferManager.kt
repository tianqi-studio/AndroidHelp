package com.androidhelp.files

import android.os.SystemClock
import com.androidhelp.connection.HandlerOutcome
import com.androidhelp.connection.Transport
import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.privilege.ProcessUtils
import com.androidhelp.privilege.waitForProcess
import com.androidhelp.protocol.BinaryFrame
import com.androidhelp.protocol.BinaryType
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.FileDownloadCancelPayload
import com.androidhelp.protocol.FileDownloadStartPayload
import com.androidhelp.protocol.FileDownloadStartResult
import com.androidhelp.protocol.FileUploadCancelPayload
import com.androidhelp.protocol.FileUploadCompletePayload
import com.androidhelp.protocol.FileUploadResult
import com.androidhelp.protocol.FileUploadStartPayload
import com.androidhelp.protocol.FileUploadStartResult
import com.androidhelp.protocol.JsonCodec
import com.androidhelp.protocol.Msg
import com.androidhelp.protocol.Protocol
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.protocol.TransferCompletePayload
import com.androidhelp.protocol.TransferFailedPayload
import com.androidhelp.protocol.TransferProgressPayload
import com.androidhelp.util.shellQuote
import com.androidhelp.util.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 文件传输管理：下载（手机 → 控制端）与上传（控制端 → 手机），全部流式处理（内存占用与文件大小无关）。
 *
 * 下载：`tail -c +<offset+1> -- <path>` 流式读出 → 每 chunkSize 字节打成 FILE_DOWNLOAD_DATA 二进制帧
 *       （payload = uint64 offset + 数据），完成后发送 file.transfer.complete（含整文件 sha256，仅 offset=0 时计算）。
 * 上传：临时文件为 `<path>.ahpart`；控制端按 offset 追加发送 FILE_UPLOAD_DATA 帧，收到
 *       file.upload.complete 后校验大小与 sha256，并原子重命名为目标文件；偏移不一致/超过 size 会中止任务并回 failed 事件。
 * 并发上限 MAX_CONCURRENT_FILE_TRANSFERS，超出返回 E_TOO_MANY_TRANSFERS。
 */
class FileTransferManager(
    private val scope: CoroutineScope,
    private val log: LogRepository,
    private val privilegeManager: PrivilegeManager,
    private val fileManager: FileManager,
    private val transportProvider: () -> Transport,
    private val maxConcurrent: Int = Protocol.MAX_CONCURRENT_FILE_TRANSFERS,
) {
    private val nextTransferId = AtomicInteger(1)
    private val downloads = ConcurrentHashMap<Int, DownloadTask>()
    private val uploads = ConcurrentHashMap<Int, UploadTask>()
    private val gateLock = Any()

    private class DownloadTask(
        val transferId: Int,
        val path: String,
        val size: Long,
        val startOffset: Long,
        val chunkSize: Int,
    ) {
        @Volatile var cancelled: Boolean = false
        @Volatile var process: Process? = null
    }

    private class UploadTask(
        val transferId: Int,
        val path: String,
        val tempPath: String,
        val totalSize: Long,
        val startOffset: Long,
        val overwrite: Boolean,
        val expectedSha256: String?,
        val chunkSize: Int,
    ) {
        val lock = Any()
        val channel = Channel<ByteArray>(CHANNEL_CAPACITY)
        val finished = CompletableDeferred<UploadWorkerResult>()
        var nextExpectedOffset: Long = startOffset
        @Volatile var aborted: Boolean = false
        @Volatile var abortError: ProtocolException? = null
        @Volatile var cancelled: Boolean = false
        @Volatile var process: Process? = null
    }

    private class UploadWorkerResult(
        val ok: Boolean,
        val error: ProtocolException? = null,
        val sha256: String? = null,
        val bytesWritten: Long = 0,
    )

    // ------------------------------------------------------------------
    // 下载
    // ------------------------------------------------------------------

    /** 处理 file.download.start：校验并创建任务，返回结果；afterResponse 里启动发送协程（保证先响应后发数据）。 */
    suspend fun startDownload(payload: FileDownloadStartPayload): HandlerOutcome {
        val path = fileManager.normalizePath(payload.path)
        val st = fileManager.statOrNull(path) ?: throw ProtocolException(ErrorCode.NOT_FOUND, "文件不存在：$path")
        if (st.type == "dir") throw ProtocolException(ErrorCode.IS_DIRECTORY, "不能下载目录：$path")
        if (st.type != "file" && st.type != "link") {
            throw ProtocolException(ErrorCode.UNSUPPORTED, "不支持下载该类型路径（${st.type}）：$path")
        }
        val size = st.size
        val offset = payload.offset
        if (offset < 0 || offset > size) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "offset 超出范围（0~$size）：$offset")
        }
        val chunkSize = (payload.chunkSize ?: Protocol.DEFAULT_FILE_CHUNK_SIZE)
            .coerceIn(Protocol.MIN_FILE_CHUNK_SIZE, Protocol.MAX_FILE_CHUNK_SIZE)
        val task = DownloadTask(nextTransferId.getAndIncrement(), path, size, offset, chunkSize)
        synchronized(gateLock) {
            if (downloads.size + uploads.size >= maxConcurrent) {
                throw ProtocolException(ErrorCode.TOO_MANY_TRANSFERS, "并发传输已达上限（$maxConcurrent），请等待其他传输结束")
            }
            downloads[task.transferId] = task
        }
        log.i(TAG, "开始下载 #${task.transferId}：$path（offset=$offset size=$size chunk=$chunkSize）")
        return HandlerOutcome(
            payload = JsonCodec.encodePayload(
                FileDownloadStartResult(
                    transferId = task.transferId,
                    path = path,
                    size = size,
                    offset = offset,
                    chunkSize = chunkSize,
                )
            ),
            afterResponse = { scope.launch(Dispatchers.IO) { runDownload(task) } },
        )
    }

    /** 处理 file.download.cancel：取消后不再发送进度/完成/失败事件。 */
    fun cancelDownload(payload: FileDownloadCancelPayload): Boolean {
        val task = downloads.remove(payload.transferId)
            ?: throw ProtocolException(ErrorCode.TRANSFER_NOT_FOUND, "下载任务不存在：${payload.transferId}")
        task.cancelled = true
        runCatching { task.process?.destroy() }
        log.i(TAG, "已取消下载 #${task.transferId}")
        return true
    }

    private suspend fun runDownload(task: DownloadTask) {
        var process: Process? = null
        try {
            val backend = privilegeManager.requireBackend()
            // tail -c +N 从第 N 个字节（1 起始）开始输出到 EOF
            val cmd = "tail -c +${task.startOffset + 1} -- ${shellQuote(task.path)}"
            val p = backend.newShellProcess(cmd, null)
            process = p
            task.process = p
            val errBuf = StringBuilder()
            val errJob = scope.launch(Dispatchers.IO) {
                errBuf.append(ProcessUtils.drainToString(p.errorStream, 64 * 1024))
            }
            val digest: MessageDigest? = if (task.startOffset == 0L) MessageDigest.getInstance("SHA-256") else null
            var pos = task.startOffset
            val buf = ByteArray(task.chunkSize)
            var lastProgressAt = 0L
            var lastPct = -1

            while (!task.cancelled) {
                val n = readChunk(p.inputStream, buf, task.chunkSize)
                if (n <= 0) break
                val chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                digest?.update(chunk)
                val framePayload = BinaryFrame.withOffset(pos, chunk)
                var sent = false
                for (attempt in 0 until SEND_RETRY_COUNT) {
                    if (task.cancelled) break
                    sent = transportProvider().sendBinary(BinaryType.FILE_DOWNLOAD_DATA, 0, task.transferId, framePayload)
                    if (sent) break
                    delay(SEND_RETRY_INTERVAL_MS)
                }
                if (task.cancelled) break
                if (!sent) {
                    throw ProtocolException(ErrorCode.IO, "发送下载数据失败：连接已断开或发送队列持续拥塞（已发送 ${pos - task.startOffset} 字节）")
                }
                pos += n.toLong()
                val now = SystemClock.elapsedRealtime()
                val pct = if (task.size > 0) ((pos * 100) / task.size).toInt() else 100
                if (now - lastProgressAt >= PROGRESS_INTERVAL_MS || pct - lastPct >= 5) {
                    lastProgressAt = now
                    lastPct = pct
                    sendProgress(task.transferId, "download", task.path, pos, task.size)
                }
            }
            if (task.cancelled) {
                runCatching { p.destroy() }
                return
            }
            val exited = waitForProcess(p, 5_000L)
            if (!exited) {
                p.destroy()
                waitForProcess(p, 1_000L)
            }
            errJob.join()
            val exit = if (exited) runCatching { p.exitValue() }.getOrDefault(-1) else -1
            val err = errBuf.toString().trim()
            if (exit != 0) {
                val code = when {
                    err.contains("No such file", true) || err.contains("not found", true) -> ErrorCode.NOT_FOUND
                    err.contains("Permission denied", true) -> ErrorCode.PERMISSION_DENIED
                    else -> ErrorCode.IO
                }
                throw ProtocolException(code, "读取文件失败：${err.ifEmpty { "exit=$exit" }}")
            }
            if (pos < task.size) {
                throw ProtocolException(ErrorCode.IO, "下载不完整：已发送 ${pos - task.startOffset} / ${task.size - task.startOffset} 字节")
            }
            if (pos > task.size) {
                throw ProtocolException(ErrorCode.IO, "读取到的数据超过文件声明大小（${pos} > ${task.size}），文件可能已被修改")
            }
            val sha = digest?.digest()?.toHex()
            transportProvider().sendEvent(
                Msg.FILE_TRANSFER_COMPLETE,
                JsonCodec.encodePayload(
                    TransferCompletePayload(
                        transferId = task.transferId,
                        direction = "download",
                        path = task.path,
                        size = pos,
                        sha256 = sha,
                    )
                ),
            )
            log.i(TAG, "下载完成 #${task.transferId}：${task.path}（$pos 字节，sha256=${sha ?: "续传未计算"}）")
        } catch (e: CancellationException) {
            runCatching { process?.destroy() }
            throw e
        } catch (e: ProtocolException) {
            if (!task.cancelled) {
                log.w(TAG, "下载失败 #${task.transferId}：${e.code} ${e.message}")
                sendFailed(task.transferId, "download", task.path, e.code, e.message ?: "下载失败")
            }
        } catch (e: Exception) {
            if (!task.cancelled) {
                log.w(TAG, "下载异常 #${task.transferId}：${e.message}")
                sendFailed(task.transferId, "download", task.path, ErrorCode.IO, e.message ?: e.javaClass.simpleName)
            }
        } finally {
            downloads.remove(task.transferId)
            runCatching { process?.destroy() }
        }
    }

    private fun readChunk(input: InputStream, buf: ByteArray, want: Int): Int {
        var filled = 0
        while (filled < want) {
            val n = try {
                input.read(buf, filled, want - filled)
            } catch (e: IOException) {
                if (filled > 0) break else return -1
            }
            if (n < 0) break
            filled += n
        }
        return filled
    }

    // ------------------------------------------------------------------
    // 上传
    // ------------------------------------------------------------------

    /** 处理 file.upload.start：准备临时文件写入任务并返回结果；afterResponse 启动写入协程。 */
    suspend fun startUpload(payload: FileUploadStartPayload): HandlerOutcome {
        val path = fileManager.normalizePath(payload.path)
        if (path == "/") throw ProtocolException(ErrorCode.INVALID_PATH, "不能上传到根目录路径")
        if (payload.size < 0) throw ProtocolException(ErrorCode.BAD_REQUEST, "size 不能为负数")
        if (payload.offset < 0 || payload.offset > payload.size) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "offset 超出范围（0~${payload.size}）：${payload.offset}")
        }
        val chunkSize = (payload.chunkSize ?: Protocol.DEFAULT_FILE_CHUNK_SIZE)
            .coerceIn(Protocol.MIN_FILE_CHUNK_SIZE, Protocol.MAX_FILE_CHUNK_SIZE)
        val parent = path.substringBeforeLast('/', "").ifEmpty { "/" }
        val parentStat = fileManager.statOrNull(parent)
            ?: throw ProtocolException(ErrorCode.NOT_FOUND, "父目录不存在：$parent")
        if (parentStat.type != "dir") throw ProtocolException(ErrorCode.NOT_DIRECTORY, "父路径不是目录：$parent")
        val existing = fileManager.statOrNull(path)
        if (existing != null) {
            if (existing.type == "dir") throw ProtocolException(ErrorCode.IS_DIRECTORY, "目标路径是目录，无法覆盖：$path")
            if (!payload.overwrite) throw ProtocolException(ErrorCode.ALREADY_EXISTS, "目标文件已存在且 overwrite=false：$path")
        }
        val sha = payload.sha256?.lowercase()
        if (sha != null && !Regex("^[0-9a-f]{64}$").matches(sha)) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "sha256 必须是 64 位十六进制字符串")
        }
        val tempPath = "$path.ahpart"
        val offset = payload.offset
        if (offset > 0) {
            val tempStat = fileManager.statOrNull(tempPath)
                ?: throw ProtocolException(ErrorCode.RESUME_MISMATCH, "无法续传：临时文件不存在（$tempPath），请从 offset=0 重新开始")
            if (tempStat.type != "file" || tempStat.size != offset) {
                throw ProtocolException(
                    ErrorCode.RESUME_MISMATCH,
                    "无法续传：临时文件大小为 ${tempStat.size}，与 offset=$offset 不一致，请从 offset=0 重新开始",
                )
            }
        }
        val task = UploadTask(
            transferId = nextTransferId.getAndIncrement(),
            path = path,
            tempPath = tempPath,
            totalSize = payload.size,
            startOffset = offset,
            overwrite = payload.overwrite,
            expectedSha256 = sha,
            chunkSize = chunkSize,
        )
        synchronized(gateLock) {
            if (downloads.size + uploads.size >= maxConcurrent) {
                throw ProtocolException(ErrorCode.TOO_MANY_TRANSFERS, "并发传输已达上限（$maxConcurrent），请等待其他传输结束")
            }
            uploads[task.transferId] = task
        }
        log.i(TAG, "开始上传 #${task.transferId}：$path（offset=$offset size=${payload.size} overwrite=${payload.overwrite}）")
        return HandlerOutcome(
            payload = JsonCodec.encodePayload(
                FileUploadStartResult(
                    transferId = task.transferId,
                    path = path,
                    offset = offset,
                    chunkSize = chunkSize,
                    tempPath = tempPath,
                )
            ),
            afterResponse = { scope.launch(Dispatchers.IO) { runUpload(task) } },
        )
    }

    /** 处理二进制帧 FILE_UPLOAD_DATA：按 offset 顺序校验后放入任务队列（由写入协程落盘）。 */
    fun onUploadChunk(frame: BinaryFrame) {
        val task = uploads[frame.channelId]
        if (task == null) {
            log.d(TAG, "收到未知上传任务 #${frame.channelId} 的数据块，已忽略")
            return
        }
        val offset = BinaryFrame.offsetOf(frame.payload)
        val data = BinaryFrame.dataOf(frame.payload)
        if (offset < 0) {
            abortUpload(task, ProtocolException(ErrorCode.BAD_REQUEST, "上传数据块缺少 offset 头"))
            return
        }
        synchronized(task.lock) {
            if (task.aborted || task.cancelled) return
            if (offset != task.nextExpectedOffset) {
                abortUploadLocked(
                    task,
                    ProtocolException(ErrorCode.IO, "上传数据块 offset 不连续：期望 ${task.nextExpectedOffset}，收到 $offset"),
                )
                return
            }
            if (offset + data.size > task.totalSize) {
                abortUploadLocked(task, ProtocolException(ErrorCode.IO, "上传数据超过声明的 size（${task.totalSize}）"))
                return
            }
            if (data.isEmpty()) return
            val res = task.channel.trySend(data)
            if (res.isFailure) {
                abortUploadLocked(task, ProtocolException(ErrorCode.BUSY, "上传写入速度跟不上网络速度（缓冲区已满），请降低发送速率后重试"))
                return
            }
            task.nextExpectedOffset += data.size
        }
    }

    private fun abortUpload(task: UploadTask, e: ProtocolException) {
        synchronized(task.lock) { abortUploadLocked(task, e) }
    }

    private fun abortUploadLocked(task: UploadTask, e: ProtocolException) {
        if (task.aborted) return
        task.aborted = true
        task.abortError = e
        task.channel.close(e)
        runCatching { task.process?.destroy() }
    }

    private suspend fun runUpload(task: UploadTask) {
        var process: Process? = null
        val digest: MessageDigest? = if (task.startOffset == 0L) MessageDigest.getInstance("SHA-256") else null
        var written = task.startOffset
        var result = UploadWorkerResult(ok = false, error = ProtocolException(ErrorCode.IO, "上传未完成"), bytesWritten = written)
        try {
            val backend = privilegeManager.requireBackend()
            val redirect = if (task.startOffset > 0L) ">>" else ">"
            val cmd = "cat $redirect ${shellQuote(task.tempPath)}"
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
                    digest?.update(chunk)
                    written += chunk.size
                    val now = SystemClock.elapsedRealtime()
                    val pct = if (task.totalSize > 0) ((written * 100) / task.totalSize).toInt() else 100
                    if (now - lastProgressAt >= PROGRESS_INTERVAL_MS || pct - lastPct >= 5) {
                        lastProgressAt = now
                        lastPct = pct
                        sendProgress(task.transferId, "upload", task.path, written, task.totalSize)
                    }
                }
            } catch (e: ProtocolException) {
                throw e
            } catch (e: IOException) {
                throw ProtocolException(ErrorCode.IO, "写入临时文件失败：${e.message ?: e.javaClass.simpleName}")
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
                throw ProtocolException(ErrorCode.IO, "写入临时文件失败：${err.ifEmpty { "exit=$exit" }}")
            }
            if (written != task.totalSize) {
                throw ProtocolException(
                    ErrorCode.IO,
                    "上传不完整：已接收 $written / ${task.totalSize} 字节（临时文件保留在 ${task.tempPath}，可从 offset=$written 续传）",
                )
            }
            result = UploadWorkerResult(ok = true, sha256 = digest?.digest()?.toHex(), bytesWritten = written)
        } catch (e: ProtocolException) {
            result = UploadWorkerResult(ok = false, error = e, bytesWritten = written)
        } catch (e: Exception) {
            result = UploadWorkerResult(
                ok = false,
                error = ProtocolException(ErrorCode.IO, e.message ?: e.javaClass.simpleName),
                bytesWritten = written,
            )
        } finally {
            runCatching { process?.destroy() }
            val err = result.error
            if (err != null && !task.cancelled) {
                log.w(TAG, "上传失败 #${task.transferId}：${err.code} ${err.message}")
                sendFailed(task.transferId, "upload", task.path, err.code, err.message ?: "上传失败")
            }
            if (err != null) uploads.remove(task.transferId, task)
            task.finished.complete(result)
        }
    }

    /** 处理 file.upload.complete：等待落盘完成 → 校验大小与 sha256 → 重命名为目标文件。 */
    suspend fun completeUpload(payload: FileUploadCompletePayload): FileUploadResult {
        val task = uploads.remove(payload.transferId)
            ?: throw ProtocolException(ErrorCode.TRANSFER_NOT_FOUND, "上传任务不存在：${payload.transferId}")
        synchronized(task.lock) {
            if (task.aborted) throw task.abortError ?: ProtocolException(ErrorCode.IO, "上传已中止")
        }
        if (task.cancelled) throw ProtocolException(ErrorCode.CANCELLED, "上传已取消")
        task.channel.close()
        val result = withTimeoutOrNull(30_000L) { task.finished.await() }
            ?: throw ProtocolException(ErrorCode.TIMEOUT, "等待上传数据写入临时文件超时")
        if (!result.ok) throw result.error ?: ProtocolException(ErrorCode.IO, "上传失败")
        val received = result.bytesWritten
        if (received != task.totalSize) {
            throw ProtocolException(
                ErrorCode.IO,
                "上传不完整：已接收 $received / ${task.totalSize} 字节（临时文件保留在 ${task.tempPath}，可从 offset=$received 续传）",
            )
        }
        val expectedSha = payload.sha256?.lowercase() ?: task.expectedSha256
        if (expectedSha != null) {
            if (task.startOffset > 0L) {
                log.w(TAG, "上传 #${task.transferId} 为断点续传（offset=${task.startOffset}），无法校验整体 sha256，已跳过")
            } else if (result.sha256 != expectedSha) {
                runCatching {
                    privilegeManager.requireBackend().exec("rm -f -- ${shellQuote(task.tempPath)}")
                }
                throw ProtocolException(
                    ErrorCode.CHECKSUM_MISMATCH,
                    "SHA-256 校验失败：期望 $expectedSha，实际 ${result.sha256 ?: "未知"}（已删除临时文件）",
                )
            }
        }
        val existing = fileManager.statOrNull(task.path)
        if (existing != null) {
            if (existing.type == "dir") throw ProtocolException(ErrorCode.IS_DIRECTORY, "目标路径是目录，无法覆盖：${task.path}")
            if (!task.overwrite) throw ProtocolException(ErrorCode.ALREADY_EXISTS, "目标文件已存在且 overwrite=false：${task.path}")
        }
        val r = privilegeManager.requireBackend().exec("mv -f -- ${shellQuote(task.tempPath)} ${shellQuote(task.path)}")
        if (!r.success) throw fileManager.mapShellError(r, "保存上传文件失败")
        log.i(TAG, "上传完成 #${task.transferId}：${task.path}（$received 字节，sha256=${result.sha256 ?: "续传未计算"}）")
        return FileUploadResult(path = task.path, size = received, sha256 = result.sha256)
    }

    /** 处理 file.upload.cancel：中止写入、按需删除临时文件；取消后不再发送进度/失败事件。 */
    suspend fun cancelUpload(payload: FileUploadCancelPayload): Boolean {
        val task = uploads.remove(payload.transferId)
            ?: throw ProtocolException(ErrorCode.TRANSFER_NOT_FOUND, "上传任务不存在：${payload.transferId}")
        task.cancelled = true
        task.channel.close(CancellationException("upload cancelled by peer"))
        runCatching { task.process?.destroy() }
        if (payload.deleteTemp) {
            runCatching {
                privilegeManager.requireBackend().exec("rm -f -- ${shellQuote(task.tempPath)}")
            }
        }
        log.i(TAG, "已取消上传 #${task.transferId}${if (payload.deleteTemp) "（已删除临时文件）" else ""}")
        return true
    }

    /** 连接断开 / 服务销毁时中止全部进行中的传输（不发事件）。 */
    fun cancelAll(reason: String) {
        val d = downloads.values.toList()
        val u = uploads.values.toList()
        if (d.isEmpty() && u.isEmpty()) return
        downloads.clear()
        uploads.clear()
        for (t in d) {
            t.cancelled = true
            runCatching { t.process?.destroy() }
        }
        for (t in u) {
            t.cancelled = true
            runCatching { t.channel.close(CancellationException(reason)) }
            runCatching { t.process?.destroy() }
        }
        log.i(TAG, "已中止全部文件传输（下载 ${d.size} 个，上传 ${u.size} 个）：$reason")
    }

    // ------------------------------------------------------------------
    // 事件发送
    // ------------------------------------------------------------------

    private fun sendProgress(transferId: Int, direction: String, path: String, transferred: Long, total: Long) {
        val percent = if (total > 0) ((transferred.toDouble() / total) * 1000.0).toInt() / 10.0 else 100.0
        transportProvider().sendEvent(
            Msg.FILE_TRANSFER_PROGRESS,
            JsonCodec.encodePayload(
                TransferProgressPayload(
                    transferId = transferId,
                    direction = direction,
                    path = path,
                    transferred = transferred,
                    total = total,
                    percent = percent,
                )
            ),
        )
    }

    private fun sendFailed(transferId: Int, direction: String, path: String, code: String, message: String) {
        transportProvider().sendEvent(
            Msg.FILE_TRANSFER_FAILED,
            JsonCodec.encodePayload(
                TransferFailedPayload(
                    transferId = transferId,
                    direction = direction,
                    path = path,
                    code = code,
                    message = message,
                )
            ),
        )
    }

    companion object {
        private const val TAG = "FileTransfer"
        private const val CHANNEL_CAPACITY = 32
        private const val SEND_RETRY_COUNT = 25
        private const val SEND_RETRY_INTERVAL_MS = 200L
        private const val PROGRESS_INTERVAL_MS = 500L
    }
}