package com.androidhelp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.core.app.NotificationCompat
import com.androidhelp.R
import com.androidhelp.connection.ConnectionState
import com.androidhelp.screen.ScreenCaptureService
import com.androidhelp.ui.MainActivity

/** 通知渠道与常驻通知构建（连接服务 + 投屏服务）。 */
object NotificationHelper {
    const val CHANNEL_CONNECTION = "connection"
    const val CHANNEL_SCREEN = "screen"
    const val NOTIFICATION_ID_CONNECTION = 1001
    const val NOTIFICATION_ID_SCREEN = 1002

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val connection = NotificationChannel(
            CHANNEL_CONNECTION,
            context.getString(R.string.channel_connection_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.channel_connection_desc)
            setShowBadge(false)
        }
        val screen = NotificationChannel(
            CHANNEL_SCREEN,
            context.getString(R.string.channel_screen_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.channel_screen_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(connection)
        nm.createNotificationChannel(screen)
    }

    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun serviceActionIntent(context: Context, serviceClass: Class<*>, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, serviceClass).setAction(action)
        return PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun buildConnectionNotification(context: Context, state: ConnectionState, serverUrl: String): Notification {
        val title = when (state) {
            ConnectionState.Disconnected -> context.getString(R.string.notif_disconnected_title)
            is ConnectionState.Connecting -> context.getString(R.string.notif_connecting_title)
            is ConnectionState.Connected -> context.getString(R.string.notif_connected_title)
            is ConnectionState.Reconnecting -> context.getString(R.string.notif_reconnecting_title)
            is ConnectionState.Failed -> context.getString(R.string.notif_failed_title)
        }
        val url = when (state) {
            is ConnectionState.Connected -> state.url
            is ConnectionState.Connecting -> state.url
            is ConnectionState.Reconnecting -> state.url
            is ConnectionState.Failed -> state.url
            ConnectionState.Disconnected -> serverUrl
        }
        val text = buildString {
            append(state.title)
            if (url.isNotBlank()) append(" · ").append(url)
            if (state is ConnectionState.Connected) {
                append(" · 自 ").append(DateFormat.format("HH:mm:ss", state.since))
            }
            if (state is ConnectionState.Failed) append(" · ").append(state.reason)
        }
        val showDisconnect = state is ConnectionState.Connected ||
            state is ConnectionState.Connecting ||
            state is ConnectionState.Reconnecting
        val action = if (showDisconnect) {
            NotificationCompat.Action(
                0,
                context.getString(R.string.notif_action_disconnect),
                serviceActionIntent(context, ConnectionService::class.java, ConnectionService.ACTION_DISCONNECT, 1),
            )
        } else {
            NotificationCompat.Action(
                0,
                context.getString(R.string.notif_action_reconnect),
                serviceActionIntent(context, ConnectionService::class.java, ConnectionService.ACTION_RECONNECT, 2),
            )
        }
        return NotificationCompat.Builder(context, CHANNEL_CONNECTION)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(action)
            .build()
    }

    fun buildScreenNotification(context: Context): Notification {
        return NotificationCompat.Builder(context, CHANNEL_SCREEN)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(context.getString(R.string.notif_screen_title))
            .setContentText(context.getString(R.string.notif_screen_text))
            .setContentIntent(contentIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                NotificationCompat.Action(
                    0,
                    context.getString(R.string.notif_screen_stop),
                    serviceActionIntent(context, ScreenCaptureService::class.java, ScreenCaptureService.ACTION_STOP, 3),
                )
            )
            .build()
    }
}