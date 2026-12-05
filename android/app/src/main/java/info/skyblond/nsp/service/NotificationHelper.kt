package info.skyblond.nsp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import info.skyblond.nsp.MainActivity
import info.skyblond.nsp.R

/** Builds and updates the foreground-service notification. */
object NotificationHelper {
    const val CHANNEL_ID = "camera_connection_channel"
    const val NOTIFICATION_ID = 1
    const val ACTION_SEND_NOW = "info.skyblond.nsp.SEND_NOW"
    const val ACTION_EXIT = "info.skyblond.nsp.EXIT"

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notification_channel_description)
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    fun build(
        context: Context,
        titleText: String,
        statusText: String,
        showExitAction: Boolean
    ): Notification {
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val sendNowIntent = PendingIntent.getService(
            context,
            0,
            Intent(context, CameraConnectionService::class.java).apply {
                action = ACTION_SEND_NOW
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(titleText)
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(contentIntent)
            .addAction(R.drawable.ic_launcher_foreground, context.getString(R.string.action_send_now), sendNowIntent)
        if (showExitAction) {
            val exitIntent = PendingIntent.getService(
                context,
                1,
                Intent(context, CameraConnectionService::class.java).apply {
                    action = ACTION_EXIT
                },
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                R.drawable.ic_launcher_foreground,
                context.getString(R.string.action_exit_app),
                exitIntent
            )
        }
        return builder
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    fun update(context: Context, titleText: String, statusText: String, showExitAction: Boolean) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, build(context, titleText, statusText, showExitAction))
    }
}
