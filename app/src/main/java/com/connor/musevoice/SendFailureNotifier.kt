package com.connor.musevoice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * The app's only user-facing notification: a clip that terminally
 * failed to reach the server (bad token, or the retry cap ran out).
 * Successful and merely-queued sends never notify. One notification
 * per failed clip, posted by UploadWorker exactly once — a failed
 * worker is never rerun.
 */
object SendFailureNotifier {
    private const val CHANNEL_ID = "send_failures"

    fun notifySendFailed(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        // Channels exist only on API 26+; below that notifications use
        // the pre-channel default priority and this id is unused.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.notif_channel_desc)
                }
            )
        }
        if (
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            // Granted best-effort on first open; without it the
            // notification cannot post (API 33+). Nothing else to do —
            // the clip stays on disk for diagnosis.
            return
        }
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(context.getString(R.string.notif_send_failed_title))
            .setContentText(context.getString(R.string.notif_send_failed_text))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(R.string.notif_send_failed_text))
            )
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        manager.notify(TAG.hashCode(), notification)
    }

    private const val TAG = "send-failed"
}
