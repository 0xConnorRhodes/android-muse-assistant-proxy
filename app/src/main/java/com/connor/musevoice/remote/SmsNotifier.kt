package com.connor.musevoice.remote

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.connor.musevoice.R
import com.connor.musevoice.remote.CommandStore.PendingSend

/**
 * The SMS proxy's user-facing notifications: a pending confirmation
 * send (Send / Decline actions, body hidden on the lock screen), a
 * failed or handed-off send, and the SEND_SMS re-grant flow entry.
 * Raw errors go into notification text verbatim — never wrapped in
 * friendly wording.
 */
object SmsNotifier {

    private const val TAG = "SmsNotifier"
    private const val CHANNEL_PENDING = "sms_pending"
    private const val CHANNEL_FAILURES = "sms_failures"
    private const val CHANNEL_CALENDAR = "calendar_failures"

    fun notifyPending(context: Context, pending: PendingSend) {
        val nm = manager(context) ?: return
        ensureChannels(nm, context)
        if (!canPost(context)) return

        val text = "${RecipientLabel.of(context, pending.to)}: ${pending.body}"
        val openReview = PendingIntent.getActivity(
            context,
            ("review:" + pending.commandId).hashCode(),
            Intent(context, ReviewActivity::class.java)
                .putExtra(ReviewActivity.EXTRA_COMMAND_ID, pending.commandId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val sendAction = PendingIntent.getBroadcast(
            context,
            ("send:" + pending.commandId).hashCode(),
            SmsDecisionReceiver.sendIntent(context, pending.commandId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val declineAction = PendingIntent.getBroadcast(
            context,
            ("decline:" + pending.commandId).hashCode(),
            SmsDecisionReceiver.declineIntent(context, pending.commandId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_PENDING)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(context.getString(R.string.sms_notif_pending_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            // Nothing of this notification — body or action buttons —
            // exists on the lock screen; approval needs an unlocked
            // phone and this removes the temptation entirely.
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(openReview)
            .setAutoCancel(false) // withdrawn explicitly on send/decline/expire
            .addAction(0, context.getString(R.string.sms_notif_action_send), sendAction)
            .addAction(0, context.getString(R.string.sms_notif_action_decline), declineAction)
            .build()
        runCatching { nm.notify(notificationId(pending.commandId), notification) }
    }

    fun cancelPending(context: Context, commandId: String) {
        manager(context)?.let { nm -> runCatching { nm.cancel(notificationId(commandId)) } }
    }

    /** A send failed: raw reason as the body, tap opens the failure
     *  screen (recipient, full message, raw error, manual-retry
     *  actions). No automatic retry is offered or performed. */
    fun notifyFailed(context: Context, commandId: String, to: String, reason: String) {
        val nm = manager(context) ?: return
        ensureChannels(nm, context)
        if (!canPost(context)) return
        val openFailure = PendingIntent.getActivity(
            context,
            ("failure:" + commandId).hashCode(),
            Intent(context, FailureActivity::class.java)
                .putExtra(FailureActivity.EXTRA_COMMAND_ID, commandId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_FAILURES)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(context.getString(R.string.sms_notif_failed_title))
            .setContentText("${RecipientLabel.of(context, to)}: $reason")
            .setStyle(NotificationCompat.BigTextStyle().bigText("${RecipientLabel.of(context, to)}: $reason"))
            .setContentIntent(openFailure)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(("failure:" + commandId).hashCode(), notification) }
    }

    /** Group/MMS handoff: tapping opens Google Messages pre-filled with
     *  the exact recipient set and body (the smsto: intent). Nothing is
     *  sent by this app; the result doc says handed_off. */
    fun notifyHandoff(context: Context, commandId: String, recipients: List<String>, body: String, messagesIntent: Intent) {
        val nm = manager(context) ?: return
        ensureChannels(nm, context)
        if (!canPost(context)) return
        val openMessages = PendingIntent.getActivity(
            context,
            ("handoff:" + commandId).hashCode(),
            messagesIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = "${recipients.joinToString(",")}: $body"
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_PENDING)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(context.getString(R.string.sms_notif_handoff_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(openMessages)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(("handoff:" + commandId).hashCode(), notification) }
    }

    /** Calendar permission missing on an incoming calendar_add: the
     *  raw missing-permission text verbatim (the result doc's reason),
     *  tap opens the settings screen, which asks for the permission
     *  the moment it opens. One standing id: a second rejected command
     *  replaces the prompt instead of stacking prompts. */
    fun notifyCalendarRegrant(context: Context, reason: String) {
        val nm = manager(context) ?: return
        ensureChannels(nm, context)
        if (!canPost(context)) return
        val openSettings = PendingIntent.getActivity(
            context,
            "calregrant".hashCode(),
            Intent(context, com.connor.musevoice.SettingsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_CALENDAR)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(context.getString(R.string.calendar_notif_regrant_title))
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setContentIntent(openSettings)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify("calregrant".hashCode(), notification) }
    }

    /** SEND_SMS missing: the notification leads to the settings screen,
     *  which hosts the re-grant flow. */
    fun notifyRegrant(context: Context) {
        val nm = manager(context) ?: return
        ensureChannels(nm, context)
        if (!canPost(context)) return
        val openSettings = PendingIntent.getActivity(
            context,
            "regrant".hashCode(),
            Intent(context, com.connor.musevoice.SettingsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_FAILURES)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(context.getString(R.string.sms_notif_regrant_title))
            .setContentText(context.getString(R.string.sms_notif_regrant_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.sms_notif_regrant_text)))
            .setContentIntent(openSettings)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify("regrant".hashCode(), notification) }
    }

    /** A command that could not even be parsed (no command_id): raw
     *  reason, no content target. */
    fun notifyRaw(context: Context, reason: String) {
        val nm = manager(context) ?: return
        ensureChannels(nm, context)
        if (!canPost(context)) return
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_FAILURES)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(context.getString(R.string.sms_notif_failed_title))
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(("raw:" + reason).hashCode(), notification) }
    }

    private fun notificationId(commandId: String): Int = ("pending:" + commandId).hashCode()

    private fun manager(context: Context): NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun canPost(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun ensureChannels(nm: NotificationManager, context: Context) {
        // Channels exist only on API 26+; below that notifications use
        // the pre-channel default priority and these ids are unused.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PENDING,
                context.getString(R.string.sms_channel_pending_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.sms_channel_pending_desc)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_FAILURES,
                context.getString(R.string.sms_channel_failures_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.sms_channel_failures_desc)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_CALENDAR,
                context.getString(R.string.calendar_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.calendar_channel_desc)
            },
        )
    }
}
