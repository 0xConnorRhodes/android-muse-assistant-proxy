package com.connor.musevoice

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * Assistant qualification, phone-style stack. An app is selectable as
 * the default digital assistant when it implements a
 * VoiceInteractionService with supportsAssist; Connor makes that
 * selection himself in Settings (Apps, Default apps, Digital assistant
 * app). After that, the home-gesture long press binds this service,
 * starts a session, and the session forwards straight to the recording
 * flow — full screen, recording immediately, no extra tap.
 *
 * Unlike the watch app there is no ACTION_ASSIST activity: the
 * VoiceInteractionService is the only qualification path (the phone
 * picker lists supportsAssist services directly).
 *
 * The service is not a voice UI. When the system starts a session with
 * it, the session launches MainActivity and finishes, so there is
 * exactly one way this app responds to being invoked as the assistant:
 * record.
 */
class MuseVoiceInteractionService : VoiceInteractionService()

class MuseVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        MuseVoiceSession(this)
}

private class MuseVoiceSession(
    private val service: MuseVoiceSessionService,
) : VoiceInteractionSession(service) {

    override fun onShow(args: Bundle?, flags: Int) {
        super.onShow(args, flags)
        val intent = Intent(service, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        service.startActivity(intent)
        finish()
    }
}

/**
 * Declared so the voice interaction service config is complete. Muse
 * Voice does its own recording and sends audio to its server for
 * transcription, so it never asks the system for speech recognition;
 * this stub exists only because the assistant qualification template
 * names a recognition service. It reports no recognizer as available
 * by simply never being bound in practice (nothing requests it).
 */
class MuseVoiceRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, callback: Callback?) {
        callback?.error(android.speech.SpeechRecognizer.ERROR_SERVER)
    }

    override fun onCancel(callback: Callback?) {}

    override fun onStopListening(callback: Callback?) {}
}
