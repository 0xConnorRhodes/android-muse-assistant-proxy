package com.connor.musevoice

import android.accessibilityservice.AccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The v7 screenshot source selection: one tap, no consent UI. The
 * session-start screenshot wins whenever it was delivered and not
 * disabled; the accessibility capture is the only fallback; with
 * neither, the tap is blocked. takeScreenshot failures (secure window
 * included) all map to the blocked pill.
 */
class ScreenshotChooserTest {

    @Test
    fun startScreenshotPresentAlwaysWins() {
        assertEquals(
            ScreenshotRoute.START_SCREENSHOT,
            ScreenshotChooser.route(hasStartScreenshot = true, accessibilityEnabled = true),
        )
        assertEquals(
            ScreenshotRoute.START_SCREENSHOT,
            ScreenshotChooser.route(hasStartScreenshot = true, accessibilityEnabled = false),
        )
    }

    @Test
    fun noStartScreenshotFallsBackToAccessibility() {
        assertEquals(
            ScreenshotRoute.ACCESSIBILITY,
            ScreenshotChooser.route(hasStartScreenshot = false, accessibilityEnabled = true),
        )
    }

    @Test
    fun noStartScreenshotAndServiceOffIsBlocked() {
        assertEquals(
            ScreenshotRoute.BLOCKED,
            ScreenshotChooser.route(hasStartScreenshot = false, accessibilityEnabled = false),
        )
    }

    @Test
    fun disabledStartScreenshotCountsAsAbsent() {
        // The session folds "delivered but disabled" into absent: a
        // user/system-disabled SHOW_WITH_SCREENSHOT must not be used.
        assertTrue(ScreenshotChooser.hasUsableStartScreenshot(delivered = true, screenshotDisabled = false))
        assertFalse(ScreenshotChooser.hasUsableStartScreenshot(delivered = true, screenshotDisabled = true))
        assertFalse(ScreenshotChooser.hasUsableStartScreenshot(delivered = false, screenshotDisabled = false))
        assertFalse(ScreenshotChooser.hasUsableStartScreenshot(delivered = false, screenshotDisabled = true))
    }

    @Test
    fun secureWindowErrorIsRecognized() {
        assertTrue(
            ScreenshotChooser.isSecureWindowError(
                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW,
            ),
        )
        assertFalse(
            ScreenshotChooser.isSecureWindowError(
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR,
            ),
        )
        assertFalse(ScreenshotChooser.isSecureWindowError(0))
    }

    @Test
    fun everyCaptureErrorShowsTheBlockedPill() {
        // Secure window (FLAG_SECURE page) is the expected case, but
        // internal errors and timeouts land in the same place: nothing
        // attaches, the pill shows, recording continues.
        assertTrue(
            ScreenshotChooser.showsBlockedPillForError(
                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW,
            ),
        )
        assertTrue(
            ScreenshotChooser.showsBlockedPillForError(
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR,
            ),
        )
        assertTrue(
            ScreenshotChooser.showsBlockedPillForError(
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT,
            ),
        )
    }
}
