package com.connor.musevoice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The FLAG_SECURE detection heuristic, on plain samples (the bitmap
 * sampling wrapper is thin; Robolectric's legacy bitmaps read every
 * pixel as black, so the decision is tested on data): a projected
 * screen where the app underneath blocks capture comes back uniformly
 * black, and that must read as "blocked". A real screen with content —
 * even a mostly dark one — must NOT read as blocked.
 */
class BlockedCaptureTest {

    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    private fun samples(vararg pixels: Int): IntArray = pixels

    @Test
    fun allBlackReadsAsBlocked() {
        assertTrue(ScreenshotPixels.isBlockedSamples(samples(black, black, black, black)))
    }

    @Test
    fun allOneColorReadsAsBlocked() {
        // A capture that failed to composite can come back uniform in
        // any color; nothing on a real screen is pixel-uniform.
        val s = IntArray(500) { 0xFF123456.toInt() }
        assertTrue(ScreenshotPixels.isBlockedSamples(s))
    }

    @Test
    fun emptySamplesReadAsBlocked() {
        assertTrue(ScreenshotPixels.isBlockedSamples(IntArray(0)))
    }

    @Test
    fun mostlyBlackWithSomeContentIsNotBlocked() {
        // Sparse but real content, like text on a dark-mode screen.
        val s = samples(black, black, black, black, black, white, black, black)
        assertFalse(ScreenshotPixels.isBlockedSamples(s))
    }

    @Test
    fun mostlyBlackAboveTheThresholdIsBlocked() {
        // 999 near-black + 1 black = uniform anyway; the interesting
        // case: uniformity broken but content under 0.3%.
        val s = IntArray(1000) { black }
        s[999] = 0xFF010101.toInt() // different value, still near-black
        assertTrue(ScreenshotPixels.isBlockedSamples(s))
    }

    @Test
    fun busyLightScreenIsNotBlocked() {
        val s = IntArray(10_000) { if (it % 40 == 0) black else white }
        assertFalse(ScreenshotPixels.isBlockedSamples(s))
    }
}
