package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cues are fixed at the watch's v9 defaults: Double (2 x 45 ms
 * pulses, 60 ms gap) for both record start and tap to stop. The shapes
 * are pinned here so nothing can drift them (there is no settings
 * screen to correct through).
 */
class HapticsTest {

    @Test
    fun startCueIsDouble45ms60msGap() {
        val timings = HapticPatterns.START.waveformTimings().toList()
        assertEquals(listOf(0L, 45L, 60L, 45L), timings)
    }

    @Test
    fun stopCueIsDouble45ms60msGap() {
        val timings = HapticPatterns.STOP.waveformTimings().toList()
        assertEquals(listOf(0L, 45L, 60L, 45L), timings)
    }

    @Test
    fun bothCuesMatch() {
        assertEquals(HapticPatterns.START, HapticPatterns.STOP)
    }

    @Test
    fun waveformAlternatesPulseAndGap() {
        val p = HapticPattern(pulses = 3, lengthMs = 45, gapMs = 60)
        val timings = p.waveformTimings()
        assertEquals(6, timings.size) // delay + 3 pulses + 2 gaps
        assertTrue(timings.drop(1).zipWithNext().all { (a, b) -> a > 0 && b > 0 })
    }

    @Test
    fun pauseCueIsOneShortPulse() {
        val timings = HapticPatterns.PAUSE.waveformTimings().toList()
        assertEquals(listOf(0L, 40L), timings)
    }

    @Test
    fun attachCueIsOneShortPulse() {
        val timings = HapticPatterns.ATTACH.waveformTimings().toList()
        assertEquals(listOf(0L, 40L), timings)
    }
}
