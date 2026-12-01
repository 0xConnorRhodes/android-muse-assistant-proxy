package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v18 diagnostic recording: newest first, capped at 10, and the
 * SharedPreferences encoding round-trips (including the combined
 * gesture+push-to-talk source string).
 */
class ShowInvocationLogTest {

    private fun entry(ts: Long, flags: Int = 7, decision: ShowDecision = ShowDecision.DISMISS) =
        ShowInvocation(ts, flags, "SHOW_SOURCE_ASSIST_GESTURE", decision)

    @Test
    fun addPutsNewestFirst() {
        val out = ShowInvocationLog.add(listOf(entry(1)), entry(2))
        assertEquals(listOf(2L, 1L), out.map { it.timestampMs })
    }

    @Test
    fun addCapsAtTenDroppingOldest() {
        var entries = emptyList<ShowInvocation>()
        for (ts in 1L..12L) entries = ShowInvocationLog.add(entries, entry(ts))
        assertEquals(10, entries.size)
        assertEquals(12L, entries.first().timestampMs)
        assertEquals(3L, entries.last().timestampMs)
    }

    @Test
    fun encodeDecodeRoundTrips() {
        val entries = listOf(
            ShowInvocation(
                1_700_000_000_000L, 7,
                "SHOW_SOURCE_ASSIST_GESTURE+SHOW_SOURCE_PUSH_TO_TALK",
                ShowDecision.PROCEED,
            ),
            ShowInvocation(1_699_999_999_000L, 0, "none", ShowDecision.PROCEED),
        )
        assertEquals(entries, ShowInvocationLog.decode(ShowInvocationLog.encode(entries)))
    }

    @Test
    fun flagNamesDecodesEveryBit() {
        assertEquals("none", ShowInvocationLog.flagNames(0))
        // The Pixel power hold: 263 = 1 + 2 + 4 + 256.
        assertEquals(
            "SHOW_WITH_ASSIST+SHOW_WITH_SCREENSHOT+" +
                "SHOW_SOURCE_ASSIST_GESTURE+UNKNOWN_BIT_256",
            ShowInvocationLog.flagNames(263),
        )
        assertEquals(
            "SHOW_SOURCE_PUSH_TO_TALK",
            ShowInvocationLog.flagNames(32),
        )
        assertEquals(
            "SHOW_SOURCE_APPLICATION+SHOW_SOURCE_ACTIVITY+" +
                "SHOW_SOURCE_NOTIFICATION+SHOW_SOURCE_AUTOMOTIVE_SYSTEM_UI",
            ShowInvocationLog.flagNames(8 + 16 + 64 + 128),
        )
        assertEquals(
            "SHOW_WITH_ASSIST+UNKNOWN_BIT_512",
            ShowInvocationLog.flagNames(1 + 512),
        )
    }

    @Test
    fun renderEntriesRendersValuesReadably() {
        assertEquals("(empty bundle)", ShowInvocationLog.renderEntries(emptyList()))
        assertEquals(
            "count=3; enabled=true; missing=null; ids=[1, 2]",
            ShowInvocationLog.renderEntries(
                listOf(
                    "count" to 3,
                    "enabled" to true,
                    "missing" to null,
                    "ids" to intArrayOf(1, 2),
                )
            ),
        )
        assertEquals(
            "note=line1\\nline2",
            ShowInvocationLog.renderEntries(listOf("note" to "line1\nline2")),
        )
    }

    @Test
    fun encodeDecodeRoundTripsBundleWithSeparators() {
        val entries = listOf(
            ShowInvocation(
                1_700_000_000_000L, 263,
                "SHOW_WITH_ASSIST+UNKNOWN_BIT_256",
                ShowDecision.DISMISS,
                bundleText = "path=a|b; home=C:\\tmp",
            ),
        )
        assertEquals(entries, ShowInvocationLog.decode(ShowInvocationLog.encode(entries)))
    }

    @Test
    fun decodeOfEmptyIsEmpty() {
        assertTrue(ShowInvocationLog.decode(null).isEmpty())
        assertTrue(ShowInvocationLog.decode("").isEmpty())
        assertTrue(ShowInvocationLog.decode("garbage line").isEmpty())
    }
}
