package com.connor.musevoice

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionService
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log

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

    private val handler = Handler(Looper.getMainLooper())
    private var finished = false

    // If the system promised a screenshot but never delivers it, the
    // session must still end so the recording flow owns the screen.
    private val finishFallback = Runnable { finishOnce() }

    private fun finishOnce() {
        if (finished) return
        finished = true
        handler.removeCallbacks(finishFallback)
        finish()
    }

    override fun onShow(args: Bundle?, flags: Int) {
        super.onShow(args, flags)
        // v18/v19 diagnostic: record every show BEFORE the gate
        // acts, so what each trigger on the real phone actually
        // sends (raw flags, every flag bit decoded by name, the
        // full args Bundle, the decision) survives in
        // SharedPreferences for the main screen's invocation list.
        // Recording only: the gate decision itself is unchanged.
        val decision = ShowSourceGate.decision(flags)
        val bits = ShowInvocationLog.flagNames(flags)
        val bundleText = ShowInvocationLog.renderBundle(args)
        Log.i(TAG, "onShow record flags=$flags bits=$bits bundle=$bundleText decision=$decision")
        ShowInvocationLog.record(
            service,
            ShowInvocation(
                timestampMs = System.currentTimeMillis(),
                flags = flags,
                sources = bits,
                decision = decision,
                bundleText = bundleText,
            ),
        )
        // Power button only: an assist-gesture show (handle
        // long-press, corner swipe) is dismissed before anything
        // starts. No screenshot wait, no recording UI, nothing visible.
        if (decision == ShowDecision.DISMISS) {
            Log.i(TAG, "onShow dismissed flags=$flags source=${ShowSourceGate.sourceNames(flags)}")
            finish()
            return
        }
        // A new session: any previous session's screenshot is stale.
        StartScreenshot.beginSession()
        val intent = Intent(service, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        service.startActivity(intent)

        // The primary screenshot source (v7): when the system shows
        // this session with SHOW_WITH_SCREENSHOT, it hands us a
        // screenshot of the currently focused activity — the page
        // Connor was on before he invoked the assistant — via
        // onHandleScreenshot. Keep the session alive until it lands
        // (or the fallback timer fires) and hold the bitmap in memory
        // for the recording flow; the Screenshot button then attaches
        // it with one tap and no UI of any kind. When the flag is
        // absent, or the screenshot context is disabled (by the user
        // or the system), there is nothing to wait for: finish now
        // and the Screenshot button uses the accessibility fallback.
        val wantsScreenshot = flags and SHOW_WITH_SCREENSHOT != 0
        val disabled = try {
            (disabledShowContext or userDisabledShowContext) and SHOW_WITH_SCREENSHOT != 0
        } catch (e: Throwable) {
            // getUserDisabledShowContext is newer than getDisabledShowContext;
            // on an older platform the linkage failure must not kill the
            // session — treat the screenshot as not disabled and let
            // onHandleScreenshot (or its absence) decide.
            Log.w(TAG, "showContextCheckFailed: $e")
            false
        }
        Log.i(
            TAG,
            "onShow flags=$flags source=${ShowSourceGate.sourceNames(flags)} wantsScreenshot=$wantsScreenshot screenshotDisabled=$disabled",
        )
        if (ScreenshotChooser.hasUsableStartScreenshot(wantsScreenshot, disabled)) {
            handler.postDelayed(finishFallback, SCREENSHOT_WAIT_MS)
        } else {
            finishOnce()
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        if (screenshot != null) {
            // Copy: the delivered bitmap's lifetime past this callback
            // is not ours to assume, and the holder keeps it for the
            // whole recording.
            val copy = try {
                screenshot.copy(screenshot.config ?: Bitmap.Config.ARGB_8888, false)
            } catch (e: Exception) {
                Log.w(TAG, "startScreenshotCopyFailed: $e")
                null
            }
            if (copy != null) StartScreenshot.store(copy)
        } else {
            Log.i(TAG, "startScreenshotNull")
        }
        finishOnce()
    }

    override fun onDestroy() {
        handler.removeCallbacks(finishFallback)
        super.onDestroy()
    }

    private companion object {
        const val TAG = "MuseVoiceSession"
        const val SCREENSHOT_WAIT_MS = 1500L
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
