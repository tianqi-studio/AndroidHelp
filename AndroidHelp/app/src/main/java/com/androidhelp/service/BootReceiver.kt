package com.androidhelp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.androidhelp.AndroidHelpApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 开机自启接收器：仅在「开机自启」开关已开启且已配置服务器时启动前台服务并发起连接。
 * 注意：安装后用户必须手动打开一次 App（Android 的停止状态应用不会收到 BOOT_COMPLETED），
 * Android 13+ 若未授予通知权限，前台服务仍可运行但通知不可见。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? AndroidHelpApp ?: return
        val graph = app.graph
        val pending = goAsync()
        graph.appScope.launch {
            try {
                val settings = graph.settingsRepository.settings.first()
                if (!settings.bootStart) {
                    graph.log.d(TAG, "开机广播：未开启「开机自启」，忽略")
                    return@launch
                }
                if (!settings.isConfigured) {
                    graph.log.w(TAG, "开机广播：已开启「开机自启」但尚未配置服务器地址，忽略")
                    return@launch
                }
                graph.log.i(TAG, "开机广播：启动连接前台服务")
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ConnectionService::class.java).setAction(ConnectionService.ACTION_BOOT_START),
                )
            } catch (e: Exception) {
                graph.log.e(TAG, "开机自启启动失败：${e.message}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}