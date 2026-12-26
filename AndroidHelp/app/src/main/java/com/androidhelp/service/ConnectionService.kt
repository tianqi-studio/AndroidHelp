package com.androidhelp.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.androidhelp.AndroidHelpApp
import com.androidhelp.connection.ConnectionState
import com.androidhelp.di.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 常驻前台服务（Manifest 中声明 foregroundServiceType="specialUse"）。
 *
 * 选型说明：Android 15+ 对 dataSync 类型前台服务有“24 小时内累计最多 6 小时”的限制，
 * 会终止常驻长连接，因此这里使用 specialUse 类型并在 Manifest 中声明
 * PROPERTY_SPECIAL_USE_FGS_SUBTYPE；投屏另用 mediaProjection 类型的 ScreenCaptureService。
 *
 * 职责：承载 WebSocket 长连接（真正的连接逻辑在 ConnectionManager 单例中），
 * 并在通知栏实时显示连接状态与快捷「断开/重连」按钮。
 */
class ConnectionService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var graph: AppGraph
    private var notificationJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        graph = (application as AndroidHelpApp).graph
        NotificationHelper.ensureChannels(this)
        try {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.NOTIFICATION_ID_CONNECTION,
                NotificationHelper.buildConnectionNotification(this, graph.connectionManager.state.value, graph.cachedSettings.serverUrl),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } catch (e: Exception) {
            graph.log.e(TAG, "启动连接前台服务失败：${e.message}")
            stopSelf()
            return
        }
        notificationJob = serviceScope.launch {
            graph.connectionManager.state.collect { state ->
                updateNotification(state)
            }
        }
        graph.log.i(TAG, "连接前台服务已启动")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> graph.connectionManager.connect()
            ACTION_BOOT_START -> {
                // 设置读取是异步的：先读取最新设置再决定是否连接（不能依赖可能尚未加载的缓存）
                serviceScope.launch {
                    val s = runCatching { graph.settingsRepository.settings.first() }.getOrNull()
                    if (s != null && s.bootStart && s.isConfigured) {
                        graph.log.i(TAG, "开机自启：已配置服务器，开始连接")
                        graph.connectionManager.connect()
                    } else {
                        graph.log.i(TAG, "开机自启未开启或未配置服务器，跳过连接")
                        stopSelf()
                    }
                }
            }
            ACTION_DISCONNECT -> graph.connectionManager.disconnect()
            ACTION_RECONNECT -> graph.connectionManager.reconnect()
            ACTION_STOP -> {
                graph.connectionManager.disconnect()
                stopSelf()
            }
            else -> {
                // 从最近任务/系统重新拉起且没有 action：保持现状，不主动连接
            }
        }
        return START_STICKY
    }

    private fun updateNotification(state: ConnectionState) {
        val nm = getSystemService(android.app.NotificationManager::class.java) ?: return
        val notification = NotificationHelper.buildConnectionNotification(this, state, graph.cachedSettings.serverUrl)
        try {
            nm.notify(NotificationHelper.NOTIFICATION_ID_CONNECTION, notification)
        } catch (e: Exception) {
            graph.log.d(TAG, "更新通知失败：${e.message}")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        notificationJob?.cancel()
        graph.connectionManager.shutdown()
        serviceScope.cancel()
        graph.log.i(TAG, "连接前台服务已销毁")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ConnService"
        const val ACTION_CONNECT = "com.androidhelp.action.CONNECT"
        const val ACTION_DISCONNECT = "com.androidhelp.action.DISCONNECT"
        const val ACTION_RECONNECT = "com.androidhelp.action.RECONNECT"
        const val ACTION_BOOT_START = "com.androidhelp.action.BOOT_START"
        const val ACTION_STOP = "com.androidhelp.action.STOP"

        /** 启动前台服务并发起连接（可重复调用，重复连接会被 ConnectionManager 忽略）。 */
        fun startConnect(context: Context) {
            val intent = Intent(context, ConnectionService::class.java).setAction(ACTION_CONNECT)
            ContextCompat.startForegroundService(context, intent)
        }

        fun disconnect(context: Context) {
            val intent = Intent(context, ConnectionService::class.java).setAction(ACTION_DISCONNECT)
            ContextCompat.startForegroundService(context, intent)
        }

        fun reconnect(context: Context) {
            val intent = Intent(context, ConnectionService::class.java).setAction(ACTION_RECONNECT)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopService(context: Context) {
            context.stopService(Intent(context, ConnectionService::class.java))
        }
    }
}