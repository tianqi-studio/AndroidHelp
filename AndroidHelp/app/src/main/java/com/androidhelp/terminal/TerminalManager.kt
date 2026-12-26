package com.androidhelp.terminal

import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.HelperDeployer
import com.androidhelp.privilege.PrivilegeBackend
import com.androidhelp.privilege.PrivilegeException
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.ProtocolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 终端会话管理器：支持多会话并发。
 *
 * 生命周期：open（部署 helper → 提权启动 helper → 创建 worker）→ input/output 双向透传
 * → resize → close / shell 自然退出（发送 terminal.exit 并回收进程与流）。
 *
 * 输出通过 [remoteSink] 交给协议层（二进制帧 TERMINAL_OUTPUT），
 * 本地调试会话通过 [localOutputListener]/[localExitListener] 回调给界面。
 */
class TerminalManager(
    private val scope: CoroutineScope,
    private val log: LogRepository,
    private val privilegeManager: PrivilegeManager,
    private val helperDeployer: HelperDeployer,
) {
    interface RemoteSink {
        /** 返回 false 表示当前无法发送（连接已断/队列满） */
        fun onOutput(sessionId: Int, data: ByteArray): Boolean
        fun onExit(sessionId: Int, exitCode: Int, signal: Int)
    }

    @Volatile
    var remoteSink: RemoteSink? = null

    /** （仅本地调试页使用）会话输出回调 */
    @Volatile
    var localOutputListener: ((sessionId: Int, data: ByteArray) -> Unit)? = null

    /** （仅本地调试页使用）会话退出回调 */
    @Volatile
    var localExitListener: ((sessionId: Int, exitCode: Int, signal: Int) -> Unit)? = null

    private val sessions = ConcurrentHashMap<Int, TerminalSession>()
    private val localIds = ConcurrentHashMap.newKeySet<Int>()
    private val nextId = AtomicInteger(1)

    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    /**
     * 打开一个新终端会话。
     * @param shellParam "sh"（默认）或 "bash"；null/空 等价于 sh
     * @param local 是否为本地调试会话（不通过 WebSocket 发输出）
     * 失败会抛出 [PrivilegeException] 或 [ProtocolException]。
     */
    suspend fun open(cols: Int, rows: Int, shellParam: String?, local: Boolean = false): TerminalSession {
        if (cols !in 1..1000 || rows !in 1..1000) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "cols/rows 超出范围（1~1000）：${cols}x${rows}")
        }
        val backend = privilegeManager.requireBackend()
        val helper = helperDeployer.ensureDeployed(backend)
        val shellPath = resolveShell(backend, shellParam)
        val argv = listOf(helper, shellPath, cols.toString(), rows.toString())
        val env = mapOf(
            "TERM" to "xterm-256color",
            "COLORTERM" to "truecolor",
            "LANG" to "en_US.UTF-8",
        )
        val process: Process = try {
            backend.newProcess(argv, env, "/")
        } catch (e: PrivilegeException) {
            throw e
        } catch (e: Exception) {
            throw PrivilegeException("启动 PTY 进程失败：${e.message ?: e.javaClass.simpleName}", ErrorCode.INTERNAL)
        }

        val id = nextId.getAndIncrement()
        if (local) localIds.add(id)

        lateinit var session: TerminalSession
        session = TerminalSession(
            sessionId = id,
            cols = cols,
            rows = rows,
            shell = shellPath,
            privilegeMode = backend.mode,
            process = process,
            scope = scope,
            log = log,
            isLocalDebug = local,
            deliver = { data ->
                if (local) {
                    localOutputListener?.invoke(id, data)
                    true
                } else {
                    remoteSink?.onOutput(id, data) ?: false
                }
            },
            onFinished = { s, exitCode, signal -> handleSessionFinished(s, local, exitCode, signal) },
        )
        sessions[id] = session
        _activeCount.value = sessions.size
        session.start()
        log.i(
            TAG,
            "终端会话 #$id 已创建（${backend.mode.displayName}，shell=$shellPath，${cols}x${rows}${if (local) "，本地调试" else ""}）",
        )
        return session
    }

    private suspend fun resolveShell(backend: PrivilegeBackend, param: String?): String {
        val want = param?.trim()?.lowercase().orEmpty()
        return when (want) {
            "", "sh", "default" -> "/system/bin/sh"
            "bash" -> {
                val r = runCatching { backend.exec("test -x /system/bin/bash", 3000L) }.getOrNull()
                if (r != null && r.success) "/system/bin/bash" else {
                    log.w(TAG, "请求 bash 但设备不存在 /system/bin/bash，已回退为 /system/bin/sh")
                    "/system/bin/sh"
                }
            }
            else -> throw ProtocolException(ErrorCode.BAD_REQUEST, "不支持的 shell：$param（可选 sh / bash）")
        }
    }

    private fun handleSessionFinished(session: TerminalSession, local: Boolean, exitCode: Int, signal: Int) {
        sessions.remove(session.sessionId)
        localIds.remove(session.sessionId)
        _activeCount.value = sessions.size
        log.i(TAG, "终端会话 #${session.sessionId} 已退出（exitCode=$exitCode, signal=$signal）")
        if (local) {
            localExitListener?.invoke(session.sessionId, exitCode, signal)
        } else {
            remoteSink?.onExit(session.sessionId, exitCode, signal)
        }
    }

    /** 服务端二进制帧 TERMINAL_INPUT 到达时调用。 */
    fun sendInput(sessionId: Int, data: ByteArray) {
        val s = sessions[sessionId]
        if (s == null) {
            log.d(TAG, "收到未知终端会话 #$sessionId 的输入，已忽略")
            return
        }
        s.writeInput(data)
    }

    /** 协议请求 terminal.resize：会话不存在返回 false。 */
    fun resize(sessionId: Int, cols: Int, rows: Int): Boolean {
        if (cols !in 1..1000 || rows !in 1..1000) {
            throw ProtocolException(ErrorCode.BAD_REQUEST, "cols/rows 超出范围（1~1000）：${cols}x${rows}")
        }
        val s = sessions[sessionId] ?: return false
        return s.resize(cols, rows)
    }

    /** 协议请求 terminal.close：会话不存在返回 false。 */
    fun close(sessionId: Int): Boolean {
        val s = sessions[sessionId] ?: return false
        s.close()
        return true
    }

    fun hasSession(sessionId: Int): Boolean = sessions.containsKey(sessionId)

    /** 权限模式切换/服务销毁时关闭全部会话。 */
    fun closeAll(reason: String) {
        if (sessions.isEmpty()) return
        log.i(TAG, "关闭全部终端会话（${sessions.size} 个）：$reason")
        for (s in sessions.values.toList()) {
            runCatching { s.close() }
        }
    }

    companion object {
        private const val TAG = "TerminalManager"
    }
}