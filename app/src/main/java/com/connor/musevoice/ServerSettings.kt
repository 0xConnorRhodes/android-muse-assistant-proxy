package com.connor.musevoice

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Machine-local server settings: the voice upload server and the
 * command-results database. Both are configured once in Settings and
 * nothing about them is baked into the build; the two secrets (the
 * upload token and the database password) are stored Keystore-encrypted
 * at rest. Until a section is filled in, its feature stays in its
 * not-configured state: uploads wait on disk and result documents
 * queue on-device.
 *
 * SharedPreferences survive app updates, so the settings (and the
 * encrypted secrets) persist across upgrades.
 */
class ServerSettings(context: Context, cipher: SecretCipher = KeystoreCipher()) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cipher = cipher

    // ---- the voice upload server, entered once in Settings --------------
    private val _voiceUrl = MutableStateFlow(prefs.getString(KEY_VOICE_URL, "").orEmpty())
    val voiceUrl: StateFlow<String> = _voiceUrl.asStateFlow()
    private val _voiceToken = MutableStateFlow(decryptSecret(prefs.getString(KEY_VOICE_TOKEN, null)))
    val voiceToken: StateFlow<String> = _voiceToken.asStateFlow()

    // ---- the command-results database, entered once in Settings ---------
    private val _couchUrl = MutableStateFlow(prefs.getString(KEY_COUCH_URL, "").orEmpty())
    val couchUrl: StateFlow<String> = _couchUrl.asStateFlow()
    private val _couchDbName = MutableStateFlow(prefs.getString(KEY_COUCH_DB, "").orEmpty())
    val couchDbName: StateFlow<String> = _couchDbName.asStateFlow()
    private val _couchUser = MutableStateFlow(prefs.getString(KEY_COUCH_USER, "").orEmpty())
    val couchUser: StateFlow<String> = _couchUser.asStateFlow()
    private val _couchPassword = MutableStateFlow(decryptSecret(prefs.getString(KEY_COUCH_PASSWORD, null)))
    val couchPassword: StateFlow<String> = _couchPassword.asStateFlow()

    /** True when each section has everything it needs. The configured
     *  StateFlows recompute on every setter, so a screen collecting one
     *  flips the moment the last field is saved. */
    private fun computeVoiceConfigured(): Boolean =
        _voiceUrl.value.isNotBlank() && _voiceToken.value.isNotBlank()

    private fun computeCouchConfigured(): Boolean =
        _couchUrl.value.isNotBlank() && _couchDbName.value.isNotBlank() &&
            _couchUser.value.isNotBlank() && _couchPassword.value.isNotBlank()

    private val _voiceConfigured = MutableStateFlow(computeVoiceConfigured())
    val voiceConfiguredFlow: StateFlow<Boolean> = _voiceConfigured.asStateFlow()
    private val _couchConfigured = MutableStateFlow(computeCouchConfigured())
    val couchConfiguredFlow: StateFlow<Boolean> = _couchConfigured.asStateFlow()

    private fun recompute() {
        _voiceConfigured.value = computeVoiceConfigured()
        _couchConfigured.value = computeCouchConfigured()
    }

    fun voiceConfigured(): Boolean = _voiceConfigured.value
    fun couchConfigured(): Boolean = _couchConfigured.value

    fun setVoiceUrl(url: String) {
        _voiceUrl.value = url.trim().trimEnd('/')
        prefs.edit { putString(KEY_VOICE_URL, _voiceUrl.value) }
        recompute()
    }

    fun setVoiceToken(token: String) {
        _voiceToken.value = token.trim()
        prefs.edit { putString(KEY_VOICE_TOKEN, cipher.encrypt(_voiceToken.value)) }
        recompute()
    }

    fun setCouchUrl(url: String) {
        _couchUrl.value = url.trim().trimEnd('/')
        prefs.edit { putString(KEY_COUCH_URL, _couchUrl.value) }
        recompute()
    }

    fun setCouchDbName(name: String) {
        _couchDbName.value = name.trim()
        prefs.edit { putString(KEY_COUCH_DB, _couchDbName.value) }
        recompute()
    }

    fun setCouchUser(user: String) {
        _couchUser.value = user.trim()
        prefs.edit { putString(KEY_COUCH_USER, _couchUser.value) }
        recompute()
    }

    fun setCouchPassword(password: String) {
        _couchPassword.value = password
        prefs.edit { putString(KEY_COUCH_PASSWORD, cipher.encrypt(password)) }
        recompute()
    }

    private fun decryptSecret(encoded: String?): String =
        encoded?.takeIf { it.isNotBlank() }?.let { runCatching { cipher.decrypt(it) }.getOrDefault("") } ?: ""

    companion object {
        private const val PREFS_NAME = "server_settings"
        private const val KEY_VOICE_URL = "voice_url"
        private const val KEY_VOICE_TOKEN = "voice_token"
        private const val KEY_COUCH_URL = "couch_url"
        private const val KEY_COUCH_DB = "couch_db"
        private const val KEY_COUCH_USER = "couch_user"
        private const val KEY_COUCH_PASSWORD = "couch_password"
    }
}
