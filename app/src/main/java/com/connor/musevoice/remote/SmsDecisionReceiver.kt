package com.connor.musevoice.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Notification action buttons for a pending confirmation send (Send /
 * Decline). Same-app PendingIntents only — never exported. Send goes
 * through [SmsCommands.approve], whose keyguard check makes it a no-op
 * while the device is locked (the notification itself is also
 * VISIBILITY_SECRET, so nothing is even shown on the lock screen; this
 * receiver is the second line of defense).
 */
class SmsDecisionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val commandId = intent.getStringExtra(EXTRA_COMMAND_ID) ?: return
        val result = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    ACTION_SEND -> {
                        val pending = CommandStore.getPending(appContext, commandId) ?: return@launch
                        // approve refuses (and sends nothing) when locked.
                        SmsCommands.approve(appContext, pending, bodyOverride = null)
                    }
                    ACTION_DECLINE -> {
                        if (Keyguard.isLocked(appContext)) {
                            // Declining while locked would be fine, but the
                            // shade does not show the actions while locked
                            // anyway (secret visibility); treat as no-op.
                            Log.i(TAG, "decline while locked ignored ($commandId)")
                            return@launch
                        }
                        SmsCommands.decline(appContext, commandId)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "decision failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                result.finish()
            }
        }
    }

    companion object {
        private const val TAG = "SmsDecision"

        const val ACTION_SEND = "com.connor.musevoice.remote.SMS_SEND"
        const val ACTION_DECLINE = "com.connor.musevoice.remote.SMS_DECLINE"
        const val EXTRA_COMMAND_ID = "command_id"

        fun sendIntent(ctx: Context, commandId: String): Intent =
            Intent(ctx, SmsDecisionReceiver::class.java)
                .setAction(ACTION_SEND)
                .putExtra(EXTRA_COMMAND_ID, commandId)

        fun declineIntent(ctx: Context, commandId: String): Intent =
            Intent(ctx, SmsDecisionReceiver::class.java)
                .setAction(ACTION_DECLINE)
                .putExtra(EXTRA_COMMAND_ID, commandId)
    }
}

/** Keyguard state helper shared by the approval paths. */
object Keyguard {
    fun isLocked(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        return km.isKeyguardLocked
    }
}
