package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The first-frame state must be decided synchronously from the
 * permission lookup: with the permission granted the first frame is
 * the recording screen (no permission-screen flash — the watch app's
 * v5 lesson).
 */
class InitialUiStateTest {

    @Test
    fun grantedStartsRecording() {
        assertEquals(UiState.Recording, initialUiState(permissionGranted = true))
    }

    @Test
    fun missingStartsAtPermission() {
        assertEquals(UiState.NeedPermission, initialUiState(permissionGranted = false))
    }
}

/** Elapsed clock format and the amplitude-to-meter curve. */
class FormatAndMeterTest {

    @Test
    fun elapsedFormatsAsMss() {
        assertEquals("0:00", formatElapsed(0))
        assertEquals("0:07", formatElapsed(7_400))
        assertEquals("1:05", formatElapsed(65_000))
        assertEquals("10:00", formatElapsed(MAX_RECORD_MS.toLong()))
    }

    @Test
    fun meterLevelScalesAndClamps() {
        assertEquals(0f, meterLevel(0))
        assertEquals(1f, meterLevel(AMP_MAX))
        assertEquals(1f, meterLevel(99_999))
        assert(meterLevel(AMP_MAX / 2) > 0.7f) // sqrt curve reads mid levels as loud
        assert(meterLevel(-5) >= 0f)
    }
}
