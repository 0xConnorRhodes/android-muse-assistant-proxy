package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pause state machine (RecordTimer) and the recording screen's
 * gesture rule. The timer must count only unpaused spans: pause
 * freezes it, resume continues from the frozen value, and a send
 * while paused carries the frozen total.
 */
class RecordingPauseTest {

    @Test
    fun timerRunsFromStart() {
        val timer = RecordTimer()
        assertEquals(0L, timer.elapsedMs(1_000))
        timer.start(1_000)
        assertTrue(timer.isStarted)
        assertFalse(timer.isPaused)
        assertEquals(0L, timer.elapsedMs(1_000))
        assertEquals(2_000L, timer.elapsedMs(3_000))
    }

    @Test
    fun pauseFreezesTheTimer() {
        val timer = RecordTimer()
        timer.start(1_000)
        timer.pause(3_000)
        assertTrue(timer.isPaused)
        assertEquals(2_000L, timer.elapsedMs(3_000))
        // However long the pause lasts, the total does not move.
        assertEquals(2_000L, timer.elapsedMs(9_000))
        assertEquals(2_000L, timer.elapsedMs(600_000))
    }

    @Test
    fun resumeContinuesFromTheFrozenValue() {
        val timer = RecordTimer()
        timer.start(1_000)
        timer.pause(3_000)
        timer.resume(9_000)
        assertFalse(timer.isPaused)
        assertEquals(2_000L, timer.elapsedMs(9_000))
        assertEquals(3_500L, timer.elapsedMs(10_500))
    }

    @Test
    fun repeatedPausesBankOnlyUnpausedSpans() {
        val timer = RecordTimer()
        timer.start(0)
        timer.pause(1_000) // +1000
        timer.resume(5_000)
        timer.pause(6_500) // +1500
        timer.resume(7_000)
        assertEquals(3_000L, timer.elapsedMs(7_500)) // +500
    }

    @Test
    fun pauseAndResumeAreIdempotentNoOps() {
        val timer = RecordTimer()
        // Before start: both are no-ops.
        timer.pause(100)
        timer.resume(100)
        assertFalse(timer.isStarted)
        assertEquals(0L, timer.elapsedMs(1_000))
        timer.start(1_000)
        // Resume while running changes nothing.
        timer.resume(1_500)
        assertEquals(1_000L, timer.elapsedMs(2_000))
        // A second pause does not bank the span twice.
        timer.pause(2_000)
        timer.pause(2_500)
        assertEquals(1_000L, timer.elapsedMs(9_000))
    }

    @Test
    fun sendWhilePausedCarriesTheFrozenTotal() {
        // The value a send-while-paused reads off the timer is the
        // value at the moment of the pause, however late the send.
        val timer = RecordTimer()
        timer.start(10_000)
        timer.pause(12_400)
        assertEquals(2_400L, timer.elapsedMs(55_000))
    }

    @Test
    fun resetReturnsToUnstarted() {
        val timer = RecordTimer()
        timer.start(0)
        timer.pause(1_000)
        timer.reset()
        assertFalse(timer.isStarted)
        assertFalse(timer.isPaused)
        assertEquals(0L, timer.elapsedMs(5_000))
    }

    @Test
    fun twoFingerTapQualifies() {
        assertEquals(
            RecordGesture.TWO_FINGER_TAP,
            classifyRecordGesture(2, movedBeyondSlop = false, durationMs = 80, spoiled = false),
        )
        assertEquals(
            RecordGesture.TWO_FINGER_TAP,
            classifyRecordGesture(3, movedBeyondSlop = false, durationMs = 500, spoiled = false),
        )
        assertTrue(isTwoFingerTap(2, movedBeyondSlop = false, durationMs = 0))
    }

    @Test
    fun singleFingerIsTheSendTap() {
        assertEquals(
            RecordGesture.SINGLE_TAP,
            classifyRecordGesture(1, movedBeyondSlop = false, durationMs = 80, spoiled = false),
        )
        // The old tap-to-send fired on any one-finger press, long or
        // dragged; that behavior is unchanged.
        assertEquals(
            RecordGesture.SINGLE_TAP,
            classifyRecordGesture(1, movedBeyondSlop = true, durationMs = 3_000, spoiled = false),
        )
    }

    @Test
    fun twoFingerHoldOrSwipeDoesNothing() {
        assertNull(
            classifyRecordGesture(2, movedBeyondSlop = false, durationMs = 501, spoiled = false),
        )
        assertNull(
            classifyRecordGesture(2, movedBeyondSlop = true, durationMs = 80, spoiled = false),
        )
    }

    @Test
    fun consumedPressDoesNothing() {
        // A button (or the attachment bar) already took this press.
        assertNull(
            classifyRecordGesture(1, movedBeyondSlop = false, durationMs = 80, spoiled = true),
        )
        assertNull(
            classifyRecordGesture(2, movedBeyondSlop = false, durationMs = 80, spoiled = true),
        )
    }

    @Test
    fun waveformShowsOnlyWhileActivelyRecording() {
        // The waveform is live audio feedback: on screen while the
        // recorder is running, hidden for the whole pause (the state
        // the sampler and the recording screen both key off).
        assertTrue(waveformVisible(paused = false))
        assertFalse(waveformVisible(paused = true))
    }
}
