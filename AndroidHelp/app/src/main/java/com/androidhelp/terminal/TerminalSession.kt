package com.androidhelp.terminal

import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 一个 PTY 终端会话：管理 helper 进程的成帧读写、输出背压队列与退出回收。
 *
 * helper 协议（与 cpp/pty_helper.c 对应，全部大端序）：
 *   写入 helper stdin： [1][len:u32][bytes] 输入 / [2][cols:u16][rows:u16] 调整窗口 / [3] 关闭
 *   读取 helper stdout：[1][len:u32][bytes] 输出 / [2][exitCode:u32][signal:u32] 退出
 */
class TerminalSession(
    val sessionId: Int,
    val cols: Int,
    val rows: Int,
    val shell: String,
    val privilegeMode: PrivilegeMode,
    private val process: Process,
    private val scope: CoroutineScope,
    private val log: LogRepository,
    private val isLocalDebug: Boolean,
    /** 把输出块交付给下游（远端=发二进制帧，本地调试=回调界面）；返回 false 表示发送失败 */
    private val deliver: (ByteArray) -> Boolean,
    private val onFinished: (TerminalSession, exitCode: Int, signal: Int) -> Unit,
) {
    private val writeLock = Any()
    private val queueLock = Any()
    private val outQueue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0L
    private val queueSignal = Channel<Unit>(Channel.CONFLATED)
    private val droppedBytes = AtomicLong(0)
    private val finishedSignal = CompletableDeferred<Unit>()

    @Volatile
    private var lastDropLogAt = 0L

    @Volatile
    var finished: Boolean = false
        private set

    private var readerJob: Job? = null
    private var writerJob: Job? = null

    fun start() {
        readerJob = scope.launch(Dispatchers.IO) { readLoop() }
        writerJob = scope.launch(Dispatchers.IO) { writeLoop() }
    }

    // ------------------------------------------------------------------
    // helper -> App（输出/退出）
    // ------------------------------------------------------------------

    private suspend fun readLoop() {
        var exitCode = -1
        var signal = 0
        var gotExitFrame = false
        try {
            val input = process.inputStream
            val typeBuf = ByteArray(1)
            while (!finished && readExact(input, typeBuf, 0, 1)) {
                when (typeBuf[0].toInt() and 0xFF) {
                    FRAME_OUTPUT -> {
                        val lenBuf = ByteArray(4)
                        if (!readExact(input, lenBuf, 0, 4)) break
                        val len = ByteBuffer.wrap(lenBuf).order(ByteOrder.BIG_ENDIAN).int
                        if (len <= 0) continue
                        if (len > MAX_OUTPUT_FRAME) {
                            log.w(TAG, "终端 #$sessionId 输出帧长度异常：$len，终止会话")
                            break
                        }
                        val data = ByteArray(len)
                        if (!readExact(input, data, 0, len)) break
                        enqueueOutput(data)
                    }
                    FRAME_EXIT -> {
                        val body = ByteArray(8)
                        if (!readExact(input, body, 0, 8)) break
                        val bb = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
                        exitCode = bb.int
                        signal = bb.int
                        gotExitFrame = true
                        break
                    }
                    else -> {
                        log.w(TAG, "终端 #$sessionId 收到未知 helper 帧类型：${typeBuf[0].toInt() and 0xFF}")
                        break
                    }
                }
            }
        } catch (e: IOException) {
            if (!finished) log.d(TAG, "终端 #$sessionId 读取流结束：${e.message}")
        } catch (e: Exception) {
            if (!finished) log.w(TAG, "终端 #$sessionId 读取循环异常：${e.javaClass.simpleName}: ${e.message}")
        }
        if (!gotExitFrame && !finished) {
            // 未收到 EXIT 帧（helper 被强杀/流断开）：尽量从进程退出码兜底
            exitCode = runCatching {
                if (com.androidhelp.privilege.waitForProcess(process, 500L)) {
                    runCatching { process.exitValue() }.getOrDefault(-1)
                } else {
                    -1
                }
            }.getOrDefault(-1)
        }
        finish(exitCode, signal)
    }

    private fun readExact(input: InputStream, buf: ByteArray, off: Int, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = input.read(buf, off + read, len - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    private fun enqueueOutput(data: ByteArray) {
        var dropped = false
        synchronized(queueLock) {
            if (queuedBytes + data.size > MAX_QUEUE_BYTES) {
                dropped = true
                droppedBytes.addAndGet(data.size.toLong())
            } else {
                outQueue.addLast(data)
                queuedBytes += data.size
            }
        }
        if (dropped) {
            val now = System.currentTimeMillis()
            if (now - lastDropLogAt > 2000L) {
                lastDropLogAt = now
                log.w(
                    TAG,
                    "终端 #$sessionId 输出积压超过 ${MAX_QUEUE_BYTES / 1024}KB，已丢弃最新输出（累计丢弃 ${droppedBytes.get()} 字节）",
                )
            }
        } else {
            queueSignal.trySend(Unit)
        }
    }

    private suspend fun writeLoop() {
        for (signal in queueSignal) {
            while (true) {
                val chunk: ByteArray = synchronized(queueLock) {
                    if (outQueue.isEmpty()) null
                    else outQueue.removeFirst().also { queuedBytes -= it.size.toLong() }
                } ?: break
                var sent = false
                for (attempt in 0 until 3) {
                    sent = deliver(chunk)
                    if (sent) break
                    delay(40)
                }
                if (!sent) {
                    droppedBytes.addAndGet(chunk.size.toLong())
                    val now = System.currentTimeMillis()
                    if (now - lastDropLogAt > 2000L) {
                        lastDropLogAt = now
                        log.w(TAG, "终端 #$sessionId 输出发送失败（连接拥塞或已断开），已丢弃 ${chunk.size} 字节")
                    }
                }
            }
            if (finished) break
        }
    }

    // ------------------------------------------------------------------
    // App -> helper（输入/缩放/关闭）
    // ------------------------------------------------------------------

    /** 写入终端输入（原始字节，不做任何转义）。 */
    fun writeInput(data: ByteArray) {
        if (finished || data.isEmpty()) return
        synchronized(writeLock) {
            try {
                val frame = ByteArray(5 + data.size)
                frame[0] = CTRL_INPUT.toByte()
                ByteBuffer.wrap(frame, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(data.size)
                System.arraycopy(data, 0, frame, 5, data.size)
                val out = process.outputStream
                out.write(frame)
                out.flush()
            } catch (e: IOException) {
                log.d(TAG, "终端 #$sessionId 写入输入失败（进程可能已退出）：${e.message}")
            }
        }
    }

    /** 修改 PTY 窗口大小（helper 内 ioctl TIOCSWINSZ，内核自动向 shell 发送 SIGWINCH）。 */
    fun resize(cols: Int, rows: Int): Boolean {
        if (finished) return false
        synchronized(writeLock) {
            return try {
                val frame = byteArrayOf(
                    CTRL_RESIZE.toByte(),
                    ((cols shr 8) and 0xFF).toByte(),
                    (cols and 0xFF).toByte(),
                    ((rows shr 8) and 0xFF).toByte(),
                    (rows and 0xFF).toByte(),
                )
                val out = process.outputStream
                out.write(frame)
                out.flush()
                true
            } catch (e: IOException) {
                log.d(TAG, "终端 #$sessionId resize 失败：${e.message}")
                false
            }
        }
    }

    /** 请求关闭会话：通知 helper 结束 shell，超时后升级为强杀。 */
    fun close() {
        if (finished) return
        synchronized(writeLock) {
            runCatching { process.outputStream.write(byteArrayOf(CTRL_CLOSE.toByte())) }
            runCatching { process.outputStream.flush() }
        }
        scope.launch(Dispatchers.IO) {
            withTimeoutOrNull(1500) { finishedSignal.await() }
            if (finished) return@launch
            log.w(TAG, "终端 #$sessionId 未在 1.5 秒内退出，强制结束进程")
            runCatching { process.destroy() }
            withTimeoutOrNull(800) { finishedSignal.await() }
            if (!finished) {
                runCatching { process.destroyForcibly() }
                finish(-1, 0)
            }
        }
    }

    private fun finish(exitCode: Int, signal: Int) {
        synchronized(this) {
            if (finished) return
            finished = true
        }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        finishedSignal.complete(Unit)
        queueSignal.close()
        onFinished(this, exitCode, signal)
    }

    companion object {
        private const val TAG = "Terminal"
        private const val FRAME_OUTPUT = 1
        private const val FRAME_EXIT = 2
        private const val CTRL_INPUT = 1
        private const val CTRL_RESIZE = 2
        private const val CTRL_CLOSE = 3
        private const val MAX_OUTPUT_FRAME = 1024 * 1024
        /** 单会话输出待发送队列上限（4MB），超出丢弃最新输出并告警，防止 OOM */
        const val MAX_QUEUE_BYTES = 4L * 1024 * 1024
    }
}