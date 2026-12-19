package com.connor.musevoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The settings bundle: parse (format, app-id rejection, scalar
 * coercion) and apply through the same store the settings screen
 * uses (the secrets encrypted at rest, surviving a rebuild).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SettingsImportTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("server_settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun store() = ServerSettings(context, PlainCipher())

    private fun bundle(fields: String, appId: String = SettingsImport.APP_ID) = """
        {"appId": "$appId", "formatVersion": 1, "fields": {$fields}}
    """.trimIndent()

    @Test
    fun parseValidBundle() {
        val parsed = SettingsImport.parse(
            bundle("\"Voice server base URL\": \"https://api.example.com\", \"Upload token\": \"tok-1\"")
        )
        assertEquals(SettingsImport.APP_ID, parsed.appId)
        assertEquals(1, parsed.formatVersion)
        assertEquals("https://api.example.com", parsed.fields["Voice server base URL"])
        assertEquals("tok-1", parsed.fields["Upload token"])
    }

    @Test
    fun wrongAppIsRejectedByName() {
        try {
            SettingsImport.parse(
                bundle("\"Upload token\": \"x\"", appId = "com.connor.notes")
            )
            fail("expected WrongAppException")
        } catch (e: WrongAppException) {
            assertEquals("com.connor.notes", e.bundleAppId)
            assertTrue(e.message!!.contains("com.connor.notes"))
        }
    }

    @Test
    fun malformedAndUnversionedFilesAreRefused() {
        for (text in listOf(
            "not json at all",
            "{\"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\"}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 2, \"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1, " +
                "\"fields\": {\"Upload token\": {\"nested\": true}}}",
        )) {
            try {
                SettingsImport.parse(text)
                fail("expected InvalidBundleException for: $text")
            } catch (expected: InvalidBundleException) {
                // one of the six malformed shapes above
            } catch (wrong: WrongAppException) {
                fail("wrong-app rejection must not fire for: $text")
            }
        }
    }

    @Test
    fun applyWritesTheSameStoreTheSettingsScreenUses() {
        val s = store()
        val parsed = SettingsImport.parse(
            bundle(
                "\"Voice server base URL\": \"https://api.example.com\"," +
                    "\"Upload token\": \"tok-1\"," +
                    "\"Database base URL\": \"https://db.example.com\"," +
                    "\"Database name\": \"results\"," +
                    "\"Username\": \"muse-proxy\"," +
                    "\"Password\": \"pw-123\"," +
                    "\"futureField\": \"ignored\""
            )
        )
        val applied = SettingsImport.apply(parsed, s)
        assertEquals(
            listOf(
                "Voice server base URL", "Upload token",
                "Database base URL", "Database name", "Username", "Password",
            ),
            applied,
        )
        assertEquals("https://api.example.com", s.voiceUrl.value)
        assertEquals("tok-1", s.voiceToken.value)
        assertEquals("https://db.example.com", s.couchUrl.value)
        assertEquals("results", s.couchDbName.value)
        assertEquals("muse-proxy", s.couchUser.value)
        assertEquals("pw-123", s.couchPassword.value)
        assertTrue(s.voiceConfigured())
        assertTrue(s.couchConfigured())
    }

    @Test
    fun importedSecretsSurviveARebuild() {
        val parsed = SettingsImport.parse(
            bundle("\"Upload token\": \"tok-1\", \"Password\": \"pw-123\"")
        )
        SettingsImport.apply(parsed, store())
        val rebuilt = store()
        assertEquals("tok-1", rebuilt.voiceToken.value)
        assertEquals("pw-123", rebuilt.couchPassword.value)
    }

    @Test
    fun fieldSectionsCoverEveryKnownField() {
        assertEquals(
            setOf(
                "Voice server base URL", "Upload token",
                "Database base URL", "Database name", "Username", "Password",
            ),
            SettingsImport.FIELD_SECTIONS.keys,
        )
        assertEquals(
            setOf("Voice server", "Results database"),
            SettingsImport.FIELD_SECTIONS.values.toSet(),
        )
    }
}
