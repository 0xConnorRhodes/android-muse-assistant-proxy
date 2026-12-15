package com.connor.musevoice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Debug-only e2e hook: writes the server settings from broadcast
 *  extras, so a scenario can configure the app against a test server
 *  the same way the Settings UI would, without driving the form.
 *  Mirrors the ServerSettings setters exactly (the same keys, the
 *  same Keystore encryption at rest). Not present in any release
 *  variant: the receiver lives in src/debug. */
class SettingsTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val settings = ServerSettings(context)
        intent.getStringExtra("voice_url")?.let { settings.setVoiceUrl(it) }
        intent.getStringExtra("voice_token")?.let { settings.setVoiceToken(it) }
        intent.getStringExtra("couch_url")?.let { settings.setCouchUrl(it) }
        intent.getStringExtra("couch_db")?.let { settings.setCouchDbName(it) }
        intent.getStringExtra("couch_user")?.let { settings.setCouchUser(it) }
        intent.getStringExtra("couch_password")?.let { settings.setCouchPassword(it) }
    }

    companion object { const val ACTION = "com.connor.musevoice.SETTINGS_TEST" }
}
