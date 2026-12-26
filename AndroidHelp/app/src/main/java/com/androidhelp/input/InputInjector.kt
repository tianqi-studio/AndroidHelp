package com.androidhelp.input

import android.os.Build
import android.os.SystemClock
import com.androidhelp.connection.DeviceInfoProvider
import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.privilege.ShellResult
import com.androidhelp.privilege.isProcessAlive
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.InputErrorPayload
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.util.shellQuote
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicLong

/**
 * 输入注入器（走提权接口，shell 身份）。
 *
 * 实现方式：维持一条常驻的提权 `sh` 进程，所有注入命令按到达顺序排队、逐条执行。
 * 每条命令都追加 `echo __AH_DONE_<seq>:$?` 标记，读取输出直到标记行即可得到退出码，
 * 因此连续拖动（DOWN → MOVE → MOVE … → UP）严格有序，不会被并发打乱。
 *
 * 性能说明：
 *  - Android 11+（API 30+）使用 `input motionevent DOWN|MOVE|UP x y`；
 *    MOVE 事件做“合并”优化：队列里尚未执行的 MOVE 会被最新坐标替换，避免拖动越拖越卡。
 *  - Android 8~10 没有 `input motionevent`，降级为：DOWN 记录起点、MOVE 记录最新位置、
 *    UP 时用一条 `input swipe x1 y1 x2 y2 <按住时长>` 完成整段手势。
 *  - `input` 每次调用都要启动一个 app_process（约 100~400ms），因此离散的 MOVE 步骤无法达到
 *    60fps 的丝滑度；需要平滑滑动时请控制端使用 `input.swipe`（单条命令内部插值）。详见 README 已知限制。
 *
 * 所有坐标在协议层是 0~1 归一化值，这里按当前屏幕真实分辨率换算为像素。
 */
class InputInjector(
    private val scope: CoroutineScope,
    private val log: LogRepository,
    private val privilegeManager: PrivilegeManager,
    private val deviceInfoProvider: DeviceInfoProvider,
) {
    /** 触控流异步执行失败时回调（由协议层发送 input.error 事件） */
    @Volatile
    var onAsyncError: ((InputErrorPayload) -> Unit)? = null

    private val queueLock = Any()
    private val shellIoLocks = Any()
    private val queue = ArrayDeque<PendingCmd>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var workerStarted = false
    private val seqGen = AtomicLong(0)

    private var shellProcess: Process? = null
    private var shellReader: BufferedReader? = null
    private var shellWriter: BufferedWriter? = null
    private var shellError: String? = null

    @Volatile
    private var lastAsyncErrorAt = 0L

    private var legacyGesture: LegacyGesture? = null

    private data class PendingCmd(
        val seq: Long,
        val command: String,
        val label: String,
        val deferred: CompletableDeferred<ShellResult>? = null,
        val onResult: ((ShellResult) -> Unit)? = null,
        /** 非 null 时：若队尾存在相同 key 且尚未执行的命令，则直接替换为最新命令（MOVE 合并） */
        val coalesceKey: String? = null,
    )

    private data class LegacyGesture(
        val downX: Int,
        val downY: Int,
        val downTimeMs: Long,
        var lastX: Int,
        var lastY: Int,
    )

    // ------------------------------------------------------------------
    // 公开 API
    // ------------------------------------------------------------------

    /** 点击 / 长按（durationMs=0 为点击）。 */
    suspend fun tap(x: Double, y: Double, durationMs: Int): ShellResult {
        val (px, py) = toPx(x, y)
        val dur = durationMs.coerceIn(0, 60_000)
        val cmd = if (dur <= 0) "input tap $px $py" else "input swipe $px $py $px $py $dur"
        return awaitCommand(cmd, "tap")
    }

    /** 滑动（单条 input swipe，内部由 input 命令自身平滑插值）。 */
    suspend fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Int): ShellResult {
        val (px1, py1) = toPx(x1, y1)
        val (px2, py2) = toPx(x2, y2)
        val dur = durationMs.coerceIn(1, 60_000)
        return awaitCommand("input swipe $px1 $py1 $px2 $py2 $dur", "swipe")
    }

    /** 远程按键（含电源、音量、导航键、休眠 WRITE / 唤醒）。 */
    suspend fun key(key: String): ShellResult {
        val resolved = KeyCodes.resolve(key)
            ?: throw ProtocolException(
                ErrorCode.BAD_REQUEST,
                "不支持的按键：$key（可用别名：${KeyCodes.aliasList().joinToString("/")}，或 KEYCODE_XXX，或数字 keycode）",
            )
        return awaitCommand("input keyevent $resolved", "key:$resolved")
    }

    /** 文本输入：仅支持 ASCII 可见字符（0x20~0x7E）；非 ASCII 明确返回 E_UNSUPPORTED_TEXT。 */
    suspend fun text(text: String): ShellResult {
        if (text.isEmpty()) throw ProtocolException(ErrorCode.BAD_REQUEST, "text 不能为空")
        if (text.length > 4096) throw ProtocolException(ErrorCode.BAD_REQUEST, "text 过长（上限 4096 字符）")
        val bad = text.firstOrNull { it.code !in 0x20..0x7E }
        if (bad != null) {
            throw ProtocolException(
                ErrorCode.UNSUPPORTED_TEXT,
                "input text 只能可靠注入 ASCII 可见字符（0x20~0x7E）；字符「$bad」(U+${bad.code.toString(16).uppercase()}) 属于非 ASCII，" +
                    "Android 的 input 命令不支持，请改用输入法/粘贴方式。",
            )
        }
        return awaitCommand("input text ${shellQuote(text)}", "text")
    }

    /**
     * 触控流（down / move / up），入队后立即返回（有序执行）。
     * 异步执行失败时通过 [onAsyncError] 上报 input.error 事件。
     */
    fun enqueueTouch(action: String, x: Double, y: Double) {
        val act = action.trim().lowercase()
        if (act != "down" && act != "move" && act != "up") {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "action 只能是 down / move / up，收到：$action")
        }
        val (px, py) = toPx(x, y)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cmd = "input motionevent ${act.uppercase()} $px $py"
            val coalesce = if (act == "move") COALESCE_TOUCH_MOVE else null
            enqueue(
                PendingCmd(
                    seq = seqGen.incrementAndGet(),
                    command = cmd,
                    label = "touch.$act",
                    onResult = { result -> reportAsyncError("touch.$act", result) },
                    coalesceKey = coalesce,
                )
            )
            return
        }

        // Android 8~10 降级路径：整段手势在 UP 时合并为一条 input swipe
        val swipeCmd: String?
        synchronized(queueLock) {
            when (act) {
                "down" -> {
                    legacyGesture = LegacyGesture(px, py, SystemClock.uptimeMillis(), px, py)
                    swipeCmd = null
                }
                "move" -> {
                    val g = legacyGesture
                    if (g == null) {
                        swipeCmd = null
                        reportLocalError("touch.move", "在收到 down 之前收到了 move，已忽略")
                    } else {
                        g.lastX = px
                        g.lastY = py
                        swipeCmd = null
                    }
                }
                else -> {
                    val g = legacyGesture
                    legacyGesture = null
                    if (g == null) {
                        reportLocalError("touch.up", "在收到 down 之前收到了 up，已忽略")
                        swipeCmd = null
                    } else {
                        val duration = (SystemClock.uptimeMillis() - g.downTimeMs).toInt().coerceIn(1, 10_000)
                        swipeCmd = "input swipe ${g.downX} ${g.downY} $px $py $duration"
                    }
                }
            }
        }
        if (swipeCmd != null) {
            enqueue(
                PendingCmd(
                    seq = seqGen.incrementAndGet(),
                    command = swipeCmd,
                    label = "touch.up",
                    onResult = { result -> reportAsyncError("touch.up", result) },
                )
            )
        }
    }

    /** 权限模式变化/服务销毁时调用：关闭常驻 shell 并清空未执行的命令。 */
    fun reset(reason: String) {
        val dropped: List<PendingCmd>
        synchronized(queueLock) {
            dropped = queue.toList()
            queue.clear()
            legacyGesture = null
        }
        for (cmd in dropped) {
            val r = ShellResult(127, "", "输入注入已重置：$reason")
            cmd.deferred?.complete(r)
            cmd.onResult?.invoke(r)
        }
        synchronized(shellIoLocks) { closeShellLocked() }
        log.i(TAG, "输入注入器已重置（$reason）")
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private fun toPx(x: Double, y: Double): Pair<Int, Int> {
        if (x.isNaN() || y.isNaN() || x < 0.0 || x > 1.0 || y < 0.0 || y > 1.0) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "坐标必须是 0~1 的归一化值：($x, $y)")
        }
        val d = deviceInfoProvider.currentDisplayInfo()
        val w = d.width.coerceAtLeast(1)
        val h = d.height.coerceAtLeast(1)
        val px = Math.round(x * (w - 1)).toInt().coerceIn(0, w - 1)
        val py = Math.round(y * (h - 1)).toInt().coerceIn(0, h - 1)
        return px to py
    }

    private suspend fun awaitCommand(command: String, label: String): ShellResult {
        val deferred = CompletableDeferred<ShellResult>()
        enqueue(PendingCmd(seq = seqGen.incrementAndGet(), command = command, label = label, deferred = deferred))
        val result = withTimeoutOrNull(COMMAND_TIMEOUT_MS) { deferred.await() }
        return result ?: ShellResult(-1, "", "等待注入命令超时（${COMMAND_TIMEOUT_MS / 1000} 秒）")
    }

    private fun enqueue(cmd: PendingCmd) {
        synchronized(queueLock) {
            if (cmd.coalesceKey != null) {
                val last = queue.lastOrNull()
                if (last != null && last.coalesceKey == cmd.coalesceKey && last.deferred == null) {
                    queue.removeLast()
                }
            }
            queue.addLast(cmd)
        }
        ensureWorker()
        wake.trySend(Unit)
    }

    private fun ensureWorker() {
        synchronized(queueLock) {
            if (workerStarted) return
            workerStarted = true
        }
        scope.launch(Dispatchers.IO) {
            try {
                for (ignored in wake) {
                    while (true) {
                        val cmd = synchronized(queueLock) { queue.removeFirstOrNull() } ?: break
                        val result = runOnShell(cmd)
                        cmd.deferred?.complete(result)
                        cmd.onResult?.invoke(result)
                    }
                }
            } catch (e: Exception) {
                log.e(TAG, "输入注入 worker 异常退出：${e.javaClass.simpleName}: ${e.message}")
            } finally {
                synchronized(queueLock) { workerStarted = false }
                // 若退出瞬间又有命令入队，重新拉起 worker
                val hasPending = synchronized(queueLock) { queue.isNotEmpty() }
                if (hasPending) ensureWorker()
            }
        }
    }

    private fun runOnShell(cmd: PendingCmd): ShellResult {
        synchronized(shellIoLocks) {
            if (!ensureShellLocked()) {
                return ShellResult(127, "", shellError ?: "提权 shell 不可用")
            }
            val writer = shellWriter
            val reader = shellReader
            if (writer == null || reader == null) {
                return ShellResult(127, "", "提权 shell 不可用")
            }
            try {
                val marker = "__AH_DONE_${cmd.seq}__"
                writer.write("{ ${cmd.command} ; } 2>&1; echo \"$marker:\$?\"\n")
                writer.flush()
                val sb = StringBuilder()
                while (true) {
                    val line = reader.readLine()
                    if (line == null) {
                        closeShellLocked()
                        return ShellResult(127, sb.toString(), "提权 shell 意外退出")
                    }
                    if (line.startsWith(marker + ":")) {
                        val code = line.substring(marker.length + 1).trim().toIntOrNull() ?: -1
                        return ShellResult(code, sb.toString(), "")
                    }
                    if (sb.length < MAX_CAPTURE_CHARS) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(line)
                    }
                }
            } catch (e: Exception) {
                closeShellLocked()
                return ShellResult(127, "", "执行注入命令失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun ensureShellLocked(): Boolean {
        val existing = shellProcess
        if (existing != null) {
            val alive = isProcessAlive(existing)
            if (alive) return true
            closeShellLocked()
        }
        val backend = privilegeManager.backend
        if (backend == null) {
            shellError = "未获得 Root 或 Shizuku 授权"
            return false
        }
        return try {
            val env = mapOf(
                "PATH" to "/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin:/data/local/tmp",
                "ANDROID_ROOT" to "/system",
                "ANDROID_DATA" to "/data",
                "HOME" to "/data/local/tmp",
                "TMPDIR" to "/data/local/tmp",
            )
            val p = backend.newProcess(listOf("sh"), env, "/data/local/tmp")
            val reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            // shell 的 stderr 单独排空，避免管道写满导致子进程阻塞
            Thread({
                runCatching { ProcessUtilsDrain.drain(p.errorStream) }
            }, "ah-input-stderr").apply { isDaemon = true; start() }
            shellProcess = p
            shellReader = reader
            shellWriter = writer
            shellError = null
            log.i(TAG, "输入注入常驻 shell 已启动（${backend.mode.displayName}）")
            true
        } catch (e: Exception) {
            shellError = e.message ?: e.javaClass.simpleName
            log.w(TAG, "启动输入注入 shell 失败：$shellError")
            false
        }
    }

    private fun closeShellLocked() {
        val p = shellProcess
        shellProcess = null
        shellReader = null
        shellWriter = null
        if (p != null) {
            runCatching { p.outputStream.close() }
            runCatching { p.inputStream.close() }
            runCatching { p.errorStream.close() }
            runCatching { p.destroy() }
        }
    }

    private fun reportAsyncError(action: String, result: ShellResult) {
        if (result.success) return
        val now = System.currentTimeMillis()
        if (now - lastAsyncErrorAt < 500L) return
        lastAsyncErrorAt = now
        val message = result.combined.trim().ifEmpty { "exit=${result.exitCode}" }
        log.w(TAG, "输入注入失败（$action）：$message")
        onAsyncError?.invoke(InputErrorPayload(action = action, code = ErrorCode.INPUT_FAILED, message = message))
    }

    private fun reportLocalError(action: String, message: String) {
        log.w(TAG, "输入注入提示（$action）：$message")
        onAsyncError?.invoke(InputErrorPayload(action = action, code = ErrorCode.BAD_REQUEST, message = message))
    }

    /** 简易 stderr 排空（避免引入 ProcessUtils 的字符串分配）。 */
    private object ProcessUtilsDrain {
        fun drain(stream: java.io.InputStream) {
            val buf = ByteArray(4096)
            try {
                while (true) {
                    if (stream.read(buf) < 0) break
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "InputInjector"
        private const val COALESCE_TOUCH_MOVE = "touch_move"
        private const val COMMAND_TIMEOUT_MS = 30_000L
        private const val MAX_CAPTURE_CHARS = 64 * 1024
    }
}