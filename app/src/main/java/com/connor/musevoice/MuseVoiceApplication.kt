package com.connor.musevoice

import android.app.Application
import com.connor.musevoice.data.Tls

/**
 * The process entry point: TLS setup before any network code can run
 * (the voice upload and the CouchDB results path both open HTTPS
 * connections from workers and sweeps that can start with any process
 * bring-up). See data/Tls.kt.
 */
class MuseVoiceApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Tls.install(this)
    }
}
