package com.connor.musevoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The server settings store: both sections start unconfigured, flip
 *  configured only when every field is set, round-trip through the
 *  prefs file (a fresh instance reads what a previous one saved), and
 *  keep the secrets encrypted at rest. PlainCipher stands in for the
 *  Keystore cipher so the store logic runs on the JVM. */
@RunWith(RobolectricTestRunner::class)
class ServerSettingsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun store() = ServerSettings(context, PlainCipher())

    @Test
    fun startsUnconfigured() {
        val s = store()
        assertFalse(s.voiceConfigured())
        assertFalse(s.couchConfigured())
    }

    @Test
    fun voiceConfiguresWhenUrlAndTokenSet() {
        val s = store()
        s.setVoiceUrl("https://voice.example.com/")
        assertFalse(s.voiceConfigured())
        s.setVoiceToken("tok123")
        assertTrue(s.voiceConfigured())
        // The trailing slash is normalized off the stored URL.
        assertEquals("https://voice.example.com", s.voiceUrl.value)
        assertEquals("tok123", s.voiceToken.value)
    }

    @Test
    fun couchConfiguresWhenAllFourFieldsSet() {
        val s = store()
        s.setCouchUrl("https://db.example.com")
        s.setCouchDbName("assistant-results")
        s.setCouchUser("app-user")
        assertFalse(s.couchConfigured())
        s.setCouchPassword("pw")
        assertTrue(s.couchConfigured())
    }

    @Test
    fun valuesSurviveAFreshInstance() {
        val s = store()
        s.setVoiceUrl("https://voice.example.com")
        s.setVoiceToken("tok123")
        s.setCouchUrl("https://db.example.com")
        s.setCouchDbName("assistant-results")
        s.setCouchUser("app-user")
        s.setCouchPassword("pw")
        val fresh = store()
        assertTrue(fresh.voiceConfigured())
        assertTrue(fresh.couchConfigured())
        assertEquals("tok123", fresh.voiceToken.value)
        assertEquals("pw", fresh.couchPassword.value)
    }

    @Test
    fun secretsAreNotStoredInPlaintext() {
        val s = store()
        s.setVoiceToken("tok123")
        s.setCouchPassword("pw")
        val prefs = context.getSharedPreferences("server_settings", Context.MODE_PRIVATE)
        assertNotEquals("tok123", prefs.getString("voice_token", null))
        assertNotEquals("pw", prefs.getString("couch_password", null))
    }
}
