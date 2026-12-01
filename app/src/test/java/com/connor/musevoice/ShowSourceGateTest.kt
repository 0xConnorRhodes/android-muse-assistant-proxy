package com.connor.musevoice

import android.service.voice.VoiceInteractionSession
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Power button only: assist-gesture shows dismiss unless
 * push-to-talk is also set. On Pixel phones the power button
 * long-press carries both bits, so push-to-talk must win.
 * SHOW_WITH_SCREENSHOT is a show flag, not a source, and
 * must not save a gesture show from dismissal.
 */
class ShowSourceGateTest {

    @Test
    fun assistGestureAloneDismisses() {
        assertEquals(
            ShowDecision.DISMISS,
            ShowSourceGate.decision(VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE),
        )
    }

    @Test
    fun assistGestureWithScreenshotStillDismisses() {
        assertEquals(
            ShowDecision.DISMISS,
            ShowSourceGate.decision(
                VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE or
                    VoiceInteractionSession.SHOW_WITH_SCREENSHOT
            ),
        )
    }

    @Test
    fun assistGesturePlusPushToTalkProceeds() {
        assertEquals(
            ShowDecision.PROCEED,
            ShowSourceGate.decision(
                VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE or
                    VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK
            ),
        )
    }

    @Test
    fun pushToTalkProceeds() {
        assertEquals(
            ShowDecision.PROCEED,
            ShowSourceGate.decision(VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK),
        )
    }

    @Test
    fun zeroFlagsProceeds() {
        assertEquals(ShowDecision.PROCEED, ShowSourceGate.decision(0))
    }

    @Test
    fun sourceNamesDecodeForLog() {
        assertEquals(
            "SHOW_SOURCE_ASSIST_GESTURE",
            ShowSourceGate.sourceNames(VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE),
        )
        assertEquals(
            "SHOW_SOURCE_PUSH_TO_TALK",
            ShowSourceGate.sourceNames(VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK),
        )
        assertEquals("none", ShowSourceGate.sourceNames(0))
        assertEquals(
            "none",
            ShowSourceGate.sourceNames(VoiceInteractionSession.SHOW_WITH_SCREENSHOT),
        )
    }
}
