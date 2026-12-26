package com.androidhelp.privilege

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 等待进程结束（带超时）。
 * Shizuku 的 ShizukuRemoteProcess 其 exitValue() 跨 Binder 的异常语义与本地 Process 不同，
 * 直接调用它公开的 waitForTimeout()；其余进程（root 的本地 Process 等）使用 Process.waitFor(timeout)。
 */
fun waitForProcess(process: Process, timeoutMs: Long): Boolean {
    if (process is rikka.shizuku.ShizukuRemoteProcess) {
        return try {
            process.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }
    return try {
        process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        throw e
    } catch (e: Exception) {
        false
    }
}

/** 判断进程是否仍存活（同样区分 ShizukuRemoteProcess 与本地 Process）。 */
fun isProcessAlive(process: Process): Boolean {
    if (process is rikka.shizuku.ShizukuRemoteProcess) {
        return try {
            process.alive()
        } catch (e: Exception) {
            false
        }
    }
    return try {
        process.isAlive
    } catch (e: Exception) {
        false
    }
}

/** 进程输出捕获与超时回收的公共工具。 */
object ProcessUtils {
    /** 单次 exec 捕获的 stdout/stderr 上限（超出部分继续读取但丢弃，避免子进程阻塞） */
    const val MAX_CAPTURE_BYTES = 512 * 1024

    /** 异步读取流并截断到上限；必须一直读到 EOF，防止子进程写满管道阻塞。 */
    fun drainToString(stream: InputStream, cap: Int = MAX_CAPTURE_BYTES): String {
        val sb = StringBuilder()
        val buf = ByteArray(8192)
        var captured = 0
        try {
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (captured < cap) {
                    val canTake = minOf(n, cap - captured)
                    sb.append(String(buf, 0, canTake, Charsets.UTF_8))
                    captured += canTake
                }
            }
        } catch (_: IOException) {
            // 流被关闭或进程被杀：返回已捕获部分
        }
        return sb.toString()
    }

    /**
     * 启动进程并等待结束（带超时）。stdout/stderr 由后台线程读取，避免管道写满死锁。
     * @param starter 实际启动进程的闭包（可能抛 IOException）
     */
    suspend fun execProcess(starter: () -> Process, timeoutMs: Long): ShellResult = withContext(Dispatchers.IO) {
        val process: Process = try {
            starter()
        } catch (e: Exception) {
            return@withContext ShellResult(127, "", e.message ?: "无法启动进程")
        }
        val out = StringBuilder()
        val err = StringBuilder()
        val errCapHit = AtomicInteger(0)
        val tOut = Thread({
            out.append(drainToString(process.inputStream))
        }, "ah-exec-out").apply { isDaemon = true; start() }
        val tErr = Thread({
            err.append(drainToString(process.errorStream))
        }, "ah-exec-err").apply { isDaemon = true; start() }

        var timedOut = false
        val exit: Int
        try {
            if (waitForProcess(process, timeoutMs)) {
                exit = runCatching { process.exitValue() }.getOrDefault(-1)
            } else {
                timedOut = true
                process.destroy()
                if (!waitForProcess(process, 800)) {
                    process.destroyForcibly()
                    waitForProcess(process, 800)
                }
                exit = -1
            }
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            throw e
        }
        tOut.join(1500)
        tErr.join(1500)
        ShellResult(exit, out.toString(), err.toString(), timedOut)
    }
}