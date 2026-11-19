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
 */
@RunWith(RobolectricTestRunner::class)
class RecordFocusTest {

    @Test
    fun requestIsTransientAndNonDucking() {
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, RecordFocus.request.focusGain)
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
