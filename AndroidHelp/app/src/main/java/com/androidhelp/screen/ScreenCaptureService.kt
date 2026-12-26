package com.androidhelp.screen

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.androidhelp.AndroidHelpApp
import com.androidhelp.log.LogRepository
import com.androidhelp.service.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 投屏专用前台服务（Manifest 中声明 foregroundServiceType="mediaProjection"）。
 *
 * Android 14+ 要求：必须先 startForeground(…, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)，
 * 之后才能调用 MediaProjectionManager.getMediaProjection()；本服务在 onStartCommand 中
 * 第一时间调用 startForeground，然后把真正的启动工作交给 ScreenSessionManager（IO 线程）。
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val graph = (application as AndroidHelpApp).graph
        when (intent?.action) {
            ACTION_START -> {
                try {
                    ServiceCompat.startForeground(
                        this,
                        NotificationHelper.NOTIFICATION_ID_SCREEN,
                        NotificationHelper.buildScreenNotification(this),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    )
                } catch (e: Exception) {
                    graph.log.e(TAG, "启动投屏前台服务失败：${e.message}")
                    graph.screenSessionManager.onForegroundStartFailed("无法启动投屏前台服务：${e.message ?: e.javaClass.simpleName}")
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch(Dispatchers.IO) {
                    graph.screenSessionManager.onServiceReadyToStart()
                }
            }
            ACTION_STOP -> {
                serviceScope.launch(Dispatchers.IO) {
                    graph.screenSessionManager.stopByNotification()
                }
                stopSelf()
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        val graph = (application as AndroidHelpApp).graph
        graph.screenSessionManager.onServiceDestroyed()
        serviceScope.cancel()
    }

    companion object {
        const val ACTION_START = "com.androidhelp.action.SCREEN_START"
        const val ACTION_STOP = "com.androidhelp.action.SCREEN_STOP"
        private const val TAG = "ScreenService"
    }
}