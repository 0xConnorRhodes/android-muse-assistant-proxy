package com.connor.musevoice

import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The focus request itself is pinned: AUDIOFOCUS_GAIN_TRANSIENT —
 * transient and NON-ducking, so playing media pauses (not ducks) while
 * recording and resumes when it ends. Must stay GAIN_TRANSIENT; the
 * ducking variant (GAIN_TRANSIENT_MAY_DUCK) would only lower the
 * volume instead of pausing.
 *
 * The API 26+ request object is pinned directly; the pre-26 fallback
 * pins the same hint at its call site in RecordFocus (both branches
 * pass AUDIOFOCUS_GAIN_TRANSIENT, non-ducking by definition).
 */
@RunWith(RobolectricTestRunner::class)
class RecordFocusTest {

    @Test
    fun requestIsTransientAndNonDucking() {
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, RecordFocus.request26().focusGain)
    }

    @Test
    fun requestAndAbandonAreRepeatable() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals(true, RecordFocus.request(context))
        RecordFocus.abandon(context)
        assertEquals(true, RecordFocus.request(context))
        RecordFocus.abandon(context)
    }
}
