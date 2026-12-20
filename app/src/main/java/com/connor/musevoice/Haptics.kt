package com.connor.musevoice

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log

/**
 * Fixed haptic cues — the watch's v9 defaults, no settings screen:
 * - Recording started (ready to dictate): two 45 ms pulses with a
 *   60 ms gap (the "Double" preset).
 * - Tap to stop registered (clip queued): the same Double pattern.
 * - Recording paused (two-finger tap): one short tick. Resuming
 *   replays the start pattern: capture is running again.
 * The 10-minute cap auto-stop deliberately fires neither cue (watch
 * behavior): it is not a tap, and the clip leaving on its own needs no
 * acknowledgement.
 *
 * The timings live as plain data so unit tests can pin the shapes
 * without a vibrator.
 */
internal object HapticPatterns {
    /** Start cue: Double (2 x 45 ms pulses, 60 ms gap). */
    val START = HapticPattern(pulses = 2, lengthMs = 45, gapMs = 60)

    /** Tap-to-stop cue: the same Double pattern. */
    val STOP = HapticPattern(pulses = 2, lengthMs = 45, gapMs = 60)

    /** Attach cue: one short tick when a photo/screenshot attaches. */
    val ATTACH = HapticPattern(pulses = 1, lengthMs = 40, gapMs = 0)

    /** Pause cue: one short tick, capture has paused. */
    val PAUSE = HapticPattern(pulses = 1, lengthMs = 40, gapMs = 0)
}

internal data class HapticPattern(
    val pulses: Int,
    val lengthMs: Long,
    val gapMs: Long,
) {
    /** VibrationEffect waveform timings: delay 0, then pulse/gap pairs. */
    fun waveformTimings(): LongArray {
        val timings = LongArray(1 + pulses + (pulses - 1))
        timings[0] = 0L
        var i = 1
        repeat(pulses) { p ->
            timings[i++] = lengthMs
            if (p < pulses - 1) timings[i++] = gapMs
        }
        return timings
    }
}

internal object Haptics {

    /** Ready cue: the recorder is running, dictate without looking. */
    fun recordingStarted(context: Context) {
        play(context, HapticPatterns.START, "recordingStarted")
    }

    /** Stopped cue: the tap registered and the clip is on its way. */
    fun recordingStopped(context: Context) {
        play(context, HapticPatterns.STOP, "recordingStopped")
    }

    /** Attach cue: the photo/screenshot is on the recording. */
    fun attachTick(context: Context) {
        play(context, HapticPatterns.ATTACH, "attachTick")
    }

    /** Paused cue: the two-finger tap landed and capture is paused. */
    fun recordingPaused(context: Context) {
        play(context, HapticPatterns.PAUSE, "recordingPaused")
    }

    /** Resumed cue: capture is running again (the start pattern). */
    fun recordingResumed(context: Context) {
        play(context, HapticPatterns.START, "recordingResumed")
    }

    /**
     * Play a pattern, logging the effective shape under the
     * MuseVoiceHaptics tag at the moment the effect is handed to the
     * Vibrator service (this is what the emulator e2e asserts on; the
     * emulator has no physical vibrator).
     */
    private fun play(context: Context, pattern: HapticPattern, label: String) {
        Log.i(
            "MuseVoiceHaptics",
            "$label: waveform=${pattern.waveformTimings().toList()}",
        )
        try {
            @Suppress("DEPRECATION")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = if (pattern.pulses == 1) {
                    VibrationEffect.createOneShot(pattern.lengthMs, VibrationEffect.DEFAULT_AMPLITUDE)
                } else {
                    VibrationEffect.createWaveform(pattern.waveformTimings(), -1)
                }
                vibrator.vibrate(effect)
            } else {
                // Pre-channel-era fallback with the same semantics: the
                // deprecated vibrate(long[]) reads the same alternating
                // off/on timing array as createWaveform, -1 plays once.
                if (pattern.pulses == 1) vibrator.vibrate(pattern.lengthMs)
                else vibrator.vibrate(pattern.waveformTimings(), -1)
            }
        } catch (_: Exception) {
            // Haptics are a cue, never a blocker: a missing or failed
            // vibrator must not affect recording or sending.
        }
    }
}
