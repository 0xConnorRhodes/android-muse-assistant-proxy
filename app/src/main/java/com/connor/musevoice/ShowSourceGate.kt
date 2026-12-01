package com.connor.musevoice

import android.service.voice.VoiceInteractionSession

enum class ShowDecision { DISMISS, PROCEED }

/**
 * Which invocations MuseVoiceSession acts on. Connor wants the
 * assistant reachable only from the power button long-press, so any
 * show carrying SHOW_SOURCE_ASSIST_GESTURE (handle long-press,
 * corner swipe) is dismissed. Every other source, push-to-talk
 * included, and shows with no source bits proceed as before.
 */
internal object ShowSourceGate {

    fun decision(flags: Int): ShowDecision =
        if (flags and VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE != 0) {
            ShowDecision.DISMISS
        } else {
            ShowDecision.PROCEED
        }

    /** Decoded source names for the onShow log line, or "none". */
    fun sourceNames(flags: Int): String {
        val names = mutableListOf<String>()
        if (flags and VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE != 0) {
            names += "SHOW_SOURCE_ASSIST_GESTURE"
        }
        if (flags and VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK != 0) {
            names += "SHOW_SOURCE_PUSH_TO_TALK"
        }
        return if (names.isEmpty()) "none" else names.joinToString("+")
    }
}
