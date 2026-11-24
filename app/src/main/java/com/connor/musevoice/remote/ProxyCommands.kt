package com.connor.musevoice.remote

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Routes one remote command JSON (the `cmd` extra Muse Launcher
 * broadcasts to [SmsCommandReceiver]) by its `action` field:
 * `calendar_add` goes to [CalendarCommands], everything else stays with
 * [SmsCommands] (commands without an action have been plain send_sms
 * since v1 — the default preserves that). Malformed JSON cannot reveal
 * an action and routes to the SMS path, whose malformed-cmd reporting
 * is unchanged.
 */
object ProxyCommands {

    suspend fun execute(context: Context, cmdJson: String) = withContext(Dispatchers.IO) {
        val action = runCatching { JSONObject(cmdJson).optString("action") }.getOrDefault("")
        if (action == CalendarCommands.ACTION) {
            CalendarCommands.execute(context, cmdJson)
        } else {
            SmsCommands.execute(context, cmdJson)
        }
    }
}
