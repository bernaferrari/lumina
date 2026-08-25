package com.luminaflex.engine.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.luminaflex.engine.R

internal class HostNotificationController(private val context: Context) {
    private val notificationManager =
        context.getSystemService(NotificationManager::class.java)

    fun ensureChannels() {
        val live =
            NotificationChannel(
                CHANNEL_LIVE,
                context.getString(R.string.host_notification_channel_live),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.host_notification_channel_live_desc)
                setShowBadge(false)
            }
        val minimal =
            NotificationChannel(
                CHANNEL_MINIMAL,
                context.getString(R.string.host_notification_channel_minimal),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = context.getString(R.string.host_notification_channel_minimal_desc)
                setShowBadge(false)
            }
        notificationManager.createNotificationChannel(live)
        notificationManager.createNotificationChannel(minimal)
    }

    fun build(
        state: HostSessionState,
        liveUpdates: Boolean,
        estimatedFps: Int,
        openAppIntent: PendingIntent,
        stopIntent: PendingIntent,
    ): Notification {
        ensureChannels()
        val channelId = if (liveUpdates) CHANNEL_LIVE else CHANNEL_MINIMAL
        val statusText =
            if (state.viewerConnected) {
                context.getString(R.string.host_notification_connected)
            } else {
                context.getString(R.string.host_notification_waiting)
            }
        val detail = buildDetailLine(state, estimatedFps)

        val builder =
            NotificationCompat
                .Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_lumina_host)
                .setContentTitle(
                    if (liveUpdates) {
                        context.getString(R.string.host_notification_title_live)
                    } else {
                        context.getString(R.string.host_notification_title_minimal)
                    },
                ).setContentText(if (liveUpdates) statusText else context.getString(R.string.host_notification_title_minimal))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openAppIntent)
                .setDeleteIntent(stopIntent)
                .addAction(
                    NotificationCompat.Action
                        .Builder(
                            android.R.drawable.ic_menu_close_clear_cancel,
                            context.getString(R.string.host_notification_stop),
                            stopIntent,
                        ).build(),
                )

        if (liveUpdates) {
            builder
                .setSubText(detail)
                .setStyle(
                    NotificationCompat
                        .BigTextStyle()
                        .bigText("$statusText\n$detail")
                        .setSummaryText(context.getString(R.string.host_notification_title_live)),
                ).setShowWhen(true)
                .setUsesChronometer(true)
                .setWhen(state.startedAtEpochMs.coerceAtLeast(System.currentTimeMillis() - 1_000))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        } else {
            builder.setPriority(NotificationCompat.PRIORITY_MIN)
        }

        val notification = builder.build()
        if (liveUpdates && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            notification.flags = notification.flags or PROMOTED_ONGOING_FLAG
        }
        return notification
    }

    fun update(notificationId: Int, notification: Notification) {
        notificationManager.notify(notificationId, notification)
    }

    fun cancel(notificationId: Int) {
        notificationManager.cancel(notificationId)
    }

    private fun buildDetailLine(state: HostSessionState, estimatedFps: Int): String {
        val endpoint = state.bindAddress.ifBlank { "0.0.0.0:4433" }
        val fpsLabel = if (estimatedFps > 0) "$estimatedFps fps" else "starting…"
        return "$endpoint · $fpsLabel · ${state.framesSent} frames"
    }

    companion object {
        const val CHANNEL_LIVE = "lumina_host_live"
        const val CHANNEL_MINIMAL = "lumina_host_minimal"
        private const val PROMOTED_ONGOING_FLAG = 1 shl 9
    }
}
