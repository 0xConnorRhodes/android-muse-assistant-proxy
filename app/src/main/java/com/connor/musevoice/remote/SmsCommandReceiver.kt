package com.connor.musevoice.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The SMS proxy's remote front door, the Clock v33 pattern: Muse
 * Launcher BROADCASTS here with the gadget `intent` command — component
 * `com.connor.musevoice/.remote.SmsCommandReceiver`, action
 * [SmsCommands.ACTION_COMMAND], extra [EXTRA_CMD] (string, JSON command
 * object). Delivery is entirely in the background; nothing here shows
 * UI of its own (a confirmation need posts a notification).
 *
 * The manifest protects this component with the shared signature-level
 * Forge permission (`com.connor.forge.permission.REMOTE_COMMAND`,
 * defined in Muse Launcher), so only apps signed with the shared Forge
 * certificate can trigger a send.
 *
 * goAsync() keeps the receiver alive while the command runs on a
 * background thread (policy check, possible SmsManager send, result doc
 * writes). Failures surface raw — a swallowed failure would look like a
 * silently dead command.
 */
class SmsCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_COMMAND) return
        val cmdJson = intent.getStringExtra(EXTRA_CMD) ?: ""
        val result = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ProxyCommands.execute(appContext, cmdJson)
                Log.i(TAG, "remote command ok (${summary(cmdJson)})")
            } catch (e: Exception) {
                // Anything unexpected surfaces raw; the doc may already
                // have been written by the failing path itself.
                val reason = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "remote command crashed: $reason")
                SmsNotifier.notifyRaw(appContext, reason)
            } finally {
                result.finish()
            }
        }
    }

    companion object {
        private const val TAG = "SmsCommand"

        /** The action Muse Launcher's `intent` command fires. */
        const val ACTION_COMMAND = "com.connor.musevoice.remote.COMMAND"
        const val EXTRA_CMD = "cmd"

        /** Short human summary of a command, for logs. */
        fun summary(cmdJson: String): String =
            runCatching {
                val cmd = org.json.JSONObject(cmdJson)
                when (cmd.optString("action")) {
                    CalendarCommands.ACTION ->
                        "action=calendar_add title=${cmd.optString("title")}"
                    else -> "to=${cmd.optString("to")}"
                }
            }.getOrDefault("?")

        /** The exact intent Muse Launcher's broadcast delivers (also used
         *  by unit tests). */
        fun intent(ctx: Context, cmdJson: String): Intent =
            Intent(ACTION_COMMAND)
                .setClassName(ctx, ctx.packageName + ".remote.SmsCommandReceiver")
                .putExtra(EXTRA_CMD, cmdJson)
    }
}
