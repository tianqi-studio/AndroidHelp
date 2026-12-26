package com.androidhelp.ui

import android.app.Application
import android.content.Intent
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.androidhelp.AndroidHelpApp
import com.androidhelp.connection.ConnectionState
import com.androidhelp.connection.EndpointException
import com.androidhelp.connection.ServerEndpoint
import com.androidhelp.log.LogEntry
import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.privilege.PrivilegeState
import com.androidhelp.screen.ScreenSessionManager
import com.androidhelp.service.ConnectionService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SystemPermInfo(
    val notificationsEnabled: Boolean = true,
    val batteryOptimizationIgnored: Boolean = false,
)

/**
 * 全局 ViewModel：把 AppGraph 里各单例的 StateFlow 暴露给 Compose，并封装用户操作。
 * 所有 IO 都在 viewModelScope / 后台线程中执行，不阻塞主线程。
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val graph = (application as AndroidHelpApp).graph

    val connectionState: StateFlow<ConnectionState> = graph.connectionManager.state
    val privilegeState: StateFlow<PrivilegeState> = graph.privilegeManager.state

    /** 设置是否已从 DataStore 读取到真实值（用于避免首次启动引导弹窗在默认值上闪一下） */
    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    val settings = graph.settingsRepository.settings.let { flow ->
        // DataStore 没有初始值，用 cachedSettings 作为初始值实现 StateFlow
        val state = MutableStateFlow(graph.cachedSettings)
        viewModelScope.launch {
            flow.collect {
                state.value = it
                _settingsLoaded.value = true
            }
        }
        state.asStateFlow()
    }
    val screenState: StateFlow<ScreenSessionManager.UiState> = graph.screenSessionManager.uiState
    val terminalCount: StateFlow<Int> = graph.terminalManager.activeCount
    val screenCount: StateFlow<Int> = graph.screenSessionManager.activeCount
    val logs: StateFlow<List<LogEntry>> = graph.log.logs

    private val _systemPerms = MutableStateFlow(SystemPermInfo())
    val systemPerms: StateFlow<SystemPermInfo> = _systemPerms.asStateFlow()

    private val _debugOutput = MutableStateFlow("")
    val debugOutput: StateFlow<String> = _debugOutput.asStateFlow()
    private val debugLock = Any()
    private val debugBuffer = StringBuilder()

    private val _debugRunning = MutableStateFlow(false)
    val debugRunning: StateFlow<Boolean> = _debugRunning.asStateFlow()

    init {
        // 本地调试页的 PTY 输出回调
        graph.terminalManager.localOutputListener = { _, data ->
            appendDebug(String(data, Charsets.UTF_8))
        }
        graph.terminalManager.localExitListener = { sessionId, exitCode, signal ->
            _debugRunning.value = false
            appendDebug("\n[会话 #$sessionId 已退出，exitCode=$exitCode, signal=$signal]\n")
        }
        refreshSystemPerms()
    }

    // ------------------------------------------------------------------
    // 生命周期 / 系统权限状态
    // ------------------------------------------------------------------

    fun onResume() {
        graph.privilegeManager.requestDetect(PrivilegeManager.REASON_RESUME)
        refreshSystemPerms()
    }

    fun refreshSystemPerms() {
        val app = getApplication<Application>()
        val notif = NotificationManagerCompat.from(app).areNotificationsEnabled()
        val pm = app.getSystemService(PowerManager::class.java)
        val ignored = pm?.isIgnoringBatteryOptimizations(app.packageName) == true
        _systemPerms.value = SystemPermInfo(notificationsEnabled = notif, batteryOptimizationIgnored = ignored)
    }

    // ------------------------------------------------------------------
    // 首页操作
    // ------------------------------------------------------------------

    fun connect() {
        ConnectionService.startConnect(getApplication())
    }

    fun disconnect() {
        ConnectionService.disconnect(getApplication())
    }

    fun reconnect() {
        ConnectionService.reconnect(getApplication())
    }

    fun redetectPrivilege() {
        graph.privilegeManager.requestDetect(PrivilegeManager.REASON_MANUAL)
    }

    fun requestShizukuPermission() {
        graph.privilegeManager.requestShizukuPermission()
    }

    /** 主动请求 Root 权限（触发 root 管理器授权弹窗），结束后自动重新检测；onDone 参数为是否已获得 Root。 */
    fun requestRootPermission(onDone: ((Boolean) -> Unit)? = null) {
        graph.privilegeManager.requestRootPermission(onDone)
    }

    /** 标记「首次启动授予全部权限」引导已展示（跳过或开始授权后调用），之后不再弹出。 */
    fun markFirstLaunchPermissionPromptShown() {
        viewModelScope.launch { graph.settingsRepository.setFirstLaunchPermissionPromptShown(true) }
    }

    /** 标记「首次启动配置服务器」对话框已展示（保存或跳过后调用），之后不再弹出。 */
    fun markFirstLaunchServerSetupShown() {
        viewModelScope.launch { graph.settingsRepository.setFirstLaunchServerSetupShown(true) }
    }

    // ------------------------------------------------------------------
    // 设置项
    // ------------------------------------------------------------------

    /**
     * 保存连接配置（服务器地址 / Token / 设备名）。
     * @return null 表示保存成功；非 null 为校验失败提示
     */
    fun saveConnectionConfig(serverUrl: String, token: String, deviceName: String): String? {
        val url = serverUrl.trim()
        if (url.isNotEmpty()) {
            try {
                ServerEndpoint.normalize(url, graph.cachedSettings.allowInsecureWs)
            } catch (e: EndpointException) {
                return e.message ?: "服务器地址格式不正确"
            }
        }
        viewModelScope.launch {
            graph.settingsRepository.setServerUrl(url)
            graph.settingsRepository.setToken(token)
            graph.settingsRepository.setDeviceName(deviceName)
        }
        return null
    }

    fun setAutoReconnect(value: Boolean) = viewModelScope.launch { graph.settingsRepository.setAutoReconnect(value) }
    fun setAllowInsecureWs(value: Boolean) = viewModelScope.launch { graph.settingsRepository.setAllowInsecureWs(value) }
    fun setBootStart(value: Boolean) = viewModelScope.launch { graph.settingsRepository.setBootStart(value) }
    fun setScreenScale(value: String) = viewModelScope.launch { graph.settingsRepository.setScreenScale(value) }
    fun setScreenBitRateKbps(value: Int) = viewModelScope.launch { graph.settingsRepository.setScreenBitRateKbps(value) }
    fun setScreenFrameRate(value: Int) = viewModelScope.launch { graph.settingsRepository.setScreenFrameRate(value) }
    fun setStatusIntervalSec(value: Int) = viewModelScope.launch { graph.settingsRepository.setStatusIntervalSec(value) }
    fun setLogLevel(value: String) = viewModelScope.launch { graph.settingsRepository.setLogLevel(value) }

    // ------------------------------------------------------------------
    // 投屏授权（Activity 的 MediaProjection 授权回调透传）
    // ------------------------------------------------------------------

    fun onProjectionPermissionResult(resultCode: Int, data: Intent?) {
        graph.screenSessionManager.onPermissionGranted(resultCode, data)
    }

    // ------------------------------------------------------------------
    // 日志
    // ------------------------------------------------------------------

    fun clearLogs() = graph.log.clear()

    fun exportLogs(entries: List<LogEntry>): String = graph.log.exportText(entries)

    // ------------------------------------------------------------------
    // 调试页：本地 PTY
    // ------------------------------------------------------------------

    fun openDebugSession() {
        if (_debugRunning.value) return
        appendDebug("\n[正在打开本地 PTY 会话（80x24）…]\n")
        viewModelScope.launch {
            try {
                val id = graph.openDebugSession(80, 24)
                _debugRunning.value = true
                appendDebug("[已打开本地 PTY 会话 #$id，输入命令测试（如 id、tty、top）]\n")
            } catch (e: Exception) {
                appendDebug("[打开失败] ${e.message ?: e.javaClass.simpleName}\n")
            }
        }
    }

    fun sendDebugInput(text: String, appendEnter: Boolean) {
        if (!_debugRunning.value) return
        val data = if (appendEnter) "$text\n" else text
        graph.sendDebugInput(data)
    }

    fun closeDebugSession() {
        graph.closeDebugSession()
        _debugRunning.value = false
        appendDebug("\n[已请求关闭本地 PTY 会话]\n")
    }

    fun clearDebugOutput() {
        synchronized(debugLock) {
            debugBuffer.clear()
            _debugOutput.value = ""
        }
    }

    private fun appendDebug(text: String) {
        synchronized(debugLock) {
            debugBuffer.append(text)
            if (debugBuffer.length > MAX_DEBUG_CHARS) {
                debugBuffer.delete(0, debugBuffer.length - MAX_DEBUG_CHARS)
            }
            _debugOutput.value = debugBuffer.toString()
        }
    }

    companion object {
        private const val MAX_DEBUG_CHARS = 64 * 1024
    }
}