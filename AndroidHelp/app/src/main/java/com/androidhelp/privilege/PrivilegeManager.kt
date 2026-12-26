package com.androidhelp.privilege

import android.content.Context
import android.content.pm.PackageManager
import com.androidhelp.log.LogRepository
import com.androidhelp.protocol.ErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

enum class ShizukuStatus(val label: String) {
    UNKNOWN("尚未检测"),
    NOT_INSTALLED("未安装 Shizuku"),
    NOT_RUNNING("Shizuku 服务未运行"),
    NOT_AUTHORIZED("未授权"),
    AUTHORIZED("已授权"),
    INCOMPATIBLE("不兼容"),
}

data class PrivilegeState(
    val detecting: Boolean = false,
    val mode: PrivilegeMode = PrivilegeMode.NONE,
    val rootAvailable: Boolean = false,
    val rootDetail: String = "尚未检测",
    val shizukuStatus: ShizukuStatus = ShizukuStatus.UNKNOWN,
    val shizukuDetail: String = "尚未检测",
    val lastCheckAt: Long = 0L,
    /** 是否正在请求 Root 权限（su 授权弹窗等待中） */
    val rootRequesting: Boolean = false,
    val message: String? = null,
)

/**
 * 提权管理器：负责 root / Shizuku 自动检测与状态维护。
 *
 * 检测顺序（启动时、回到前台时、用户点“重新检测”时触发）：
 *  1. `su -c id` 返回 uid=0 → RootBackend（优先）；
 *  2. 否则检查 Shizuku：未安装 / 服务未运行 / 未授权 / 已授权 → ShizukuBackend；
 *  3. 都没有 → NONE，除本地 UI 外所有远程功能返回 E_NO_PRIVILEGE。
 */
class PrivilegeManager(
    private val context: Context,
    private val log: LogRepository,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(PrivilegeState())
    val state: StateFlow<PrivilegeState> = _state.asStateFlow()

    private val rootBackend = RootBackend()
    private val shizukuBackend = ShizukuBackend()
    private val detectLock = Mutex()

    @Volatile
    private var activeBackend: PrivilegeBackend? = null

    @Volatile
    private var lastRequestAt = 0L

    val backend: PrivilegeBackend? get() = activeBackend
    val mode: PrivilegeMode get() = activeBackend?.mode ?: PrivilegeMode.NONE

    /** 取当前可用后端；无权限时抛出带 E_NO_PRIVILEGE 的 [PrivilegeException]。 */
    fun requireBackend(): PrivilegeBackend = activeBackend
        ?: throw PrivilegeException("未获得 Root 或 Shizuku 授权，无法执行该操作", ErrorCode.NO_PRIVILEGE)

    init {
        // 注册 Shizuku 监听（Shizuku 未安装时这些调用也不会崩，但统一 runCatching 兜底）
        runCatching {
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                if (requestCode == REQUEST_CODE_SHIZUKU_PERMISSION) {
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    log.i(TAG, "Shizuku 授权结果：${if (granted) "已允许" else "已拒绝"}")
                    requestDetect("shizuku_permission_result")
                }
            }
            Shizuku.addBinderReceivedListenerSticky { requestDetect("shizuku_binder_received") }
            Shizuku.addBinderDeadListener { requestDetect("shizuku_binder_dead") }
        }.onFailure { log.w(TAG, "注册 Shizuku 监听失败：${it.message}") }
    }

    /**
     * 触发一次异步检测。
     * @param reason "start" | "resume" | "manual" | "shizuku_*" 等；"resume" 在 1.5 秒内去重
     */
    fun requestDetect(reason: String) {
        val now = System.currentTimeMillis()
        if (reason == REASON_RESUME && now - lastRequestAt < 1500L) return
        lastRequestAt = now
        scope.launch { detect(reason) }
    }

    /** 实际执行检测（串行化，避免并发重复跑 su）。 */
    suspend fun detect(reason: String = REASON_MANUAL) {
        if (!detectLock.tryLock()) return
        try {
            detectLocked(reason)
        } finally {
            detectLock.unlock()
        }
    }

    /** 在已持有 detectLock 的情况下执行一次完整检测。 */
    private suspend fun detectLocked(reason: String) {
        run {
            _state.value = _state.value.copy(detecting = true, message = null)
            log.d(TAG, "开始检测提权方式（$reason）")

            val rootOk = withContext(Dispatchers.IO) {
                runCatching { RootBackend.probe() }
                    .onFailure { log.w(TAG, "root 探测异常：${it.message}") }
                    .getOrDefault(false)
            }

            var shizukuStatus: ShizukuStatus
            var shizukuDetail: String
            run {
                val r = checkShizukuState()
                shizukuStatus = r.first
                shizukuDetail = r.second
            }

            var newBackend: PrivilegeBackend? = null
            if (rootOk) {
                newBackend = rootBackend
            } else if (shizukuStatus == ShizukuStatus.AUTHORIZED) {
                val verify = withContext(Dispatchers.IO) {
                    runCatching { shizukuBackend.exec("id", 8_000L) }.getOrNull()
                }
                if (verify != null && verify.success && verify.stdout.contains("uid=")) {
                    newBackend = shizukuBackend
                    log.i(TAG, "Shizuku 进程接口验证通过：${verify.stdout.trim()}")
                } else {
                    shizukuStatus = ShizukuStatus.INCOMPATIBLE
                    val why = verify?.errorSummary ?: "newProcess 不可用"
                    shizukuDetail = "Shizuku 已授权，但无法启动特权进程（$why）。可能 Shizuku 版本过新已移除 newProcess 接口"
                    log.w(TAG, shizukuDetail)
                }
            }

            val previousMode = activeBackend?.mode ?: PrivilegeMode.NONE
            activeBackend = newBackend
            val newMode = newBackend?.mode ?: PrivilegeMode.NONE

            val rootDetail = if (rootOk) "Root 可用（su -c id → uid=0）" else "未获取 root（su 不可用或已被拒绝）"
            _state.value = PrivilegeState(
                detecting = false,
                mode = newMode,
                rootAvailable = rootOk,
                rootDetail = rootDetail,
                shizukuStatus = shizukuStatus,
                shizukuDetail = shizukuDetail,
                lastCheckAt = System.currentTimeMillis(),
                rootRequesting = false,
                message = null,
            )
            log.i(TAG, "提权检测完成：${newMode.displayName}（root=$rootOk, shizuku=$shizukuStatus）" + if (previousMode != newMode) "，模式由 $previousMode 变为 $newMode" else "")
        }
    }

    /**
     * 主动请求 Root 权限：执行 `su -c id` 触发 root 管理器（Magisk / KernelSU 等）的授权弹窗，
     * 最长等待 15 秒；完成后自动重新检测并更新状态。
     * @param onDone 请求结束后的回调，参数表示是否已获得 Root（可能在后台线程调用）
     */
    fun requestRootPermission(onDone: ((Boolean) -> Unit)? = null) {
        scope.launch {
            if (_state.value.rootRequesting) {
                onDone?.invoke(_state.value.rootAvailable)
                return@launch
            }
            _state.value = _state.value.copy(
                rootRequesting = true,
                message = "正在请求 Root 权限，请在 root 管理器弹窗中点击「允许」…",
            )
            log.i(TAG, "开始请求 Root 权限（su -c id，最长等待 15 秒）")
            val ok = withContext(Dispatchers.IO) {
                runCatching { RootBackend.probe() }
                    .onFailure { log.w(TAG, "请求 Root 权限异常：${it.message}") }
                    .getOrDefault(false)
            }
            // 等待当前正在进行的检测结束，再刷新一次完整状态
            detectLock.withLock { detectLocked("root_request") }
            _state.value = _state.value.copy(
                rootRequesting = false,
                message = if (ok) {
                    "已获得 Root 权限（uid=0）"
                } else {
                    "未获得 Root 权限：设备未 root、无 su 或已拒绝授权"
                },
            )
            log.i(TAG, "Root 权限请求结束：${if (ok) "已允许（uid=0）" else "未获得"}")
            onDone?.invoke(ok)
        }
    }

    private fun checkShizukuState(): Pair<ShizukuStatus, String> {
        if (!ShizukuBackend.isInstalled(context)) {
            return ShizukuStatus.NOT_INSTALLED to "未安装 Shizuku。请先安装 Shizuku（shizuku.rikka.app）"
        }
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            return ShizukuStatus.NOT_RUNNING to
                "已安装 Shizuku，但服务未运行。Android 11+ 可在「无线调试」中启动 Shizuku；手机重启后需要重新启动"
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            return ShizukuStatus.NOT_AUTHORIZED to "Shizuku 服务运行中，尚未授权本应用。点击「请求授权」并在弹窗中允许"
        }
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val who = when (uid) {
            0 -> "root 身份（uid=0）"
            2000 -> "shell 身份（uid=2000）"
            else -> "uid=$uid"
        }
        return ShizukuStatus.AUTHORIZED to "已授权，$who"
    }

    /** 向 Shizuku 请求授权（需在已安装且服务运行、尚未授权时调用）。 */
    fun requestShizukuPermission() {
        scope.launch(Dispatchers.Main) {
            val st = _state.value.shizukuStatus
            if (st != ShizukuStatus.NOT_AUTHORIZED) {
                log.d(TAG, "当前 Shizuku 状态为 $st，无需请求授权")
                return@launch
            }
            runCatching { Shizuku.requestPermission(REQUEST_CODE_SHIZUKU_PERMISSION) }
                .onSuccess { log.i(TAG, "已发起 Shizuku 授权请求，等待用户在弹窗中确认") }
                .onFailure {
                    log.e(TAG, "请求 Shizuku 授权失败：${it.message}")
                    _state.value = _state.value.copy(message = "请求 Shizuku 授权失败：${it.message}")
                }
        }
    }

    companion object {
        private const val TAG = "Privilege"
        const val REQUEST_CODE_SHIZUKU_PERMISSION = 1001
        const val REASON_START = "start"
        const val REASON_RESUME = "resume"
        const val REASON_MANUAL = "manual"
    }
}