package com.connor.musevoice

import android.database.MatrixCursor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Latest-camera-roll-photo selection: the first row of a
 * newest-first MediaStore cursor becomes the content Uri the reel
 * import path reads, and an empty or missing result set maps to the
 * no-photos outcome instead of an attach. (The newest-first ordering
 * itself is the query's ORDER BY, asserted live by the
 * latest-photo e2e scenario.)
 */
@RunWith(RobolectricTestRunner::class)
class LatestRollImageTest {

    private fun idCursor(vararg ids: Long) =
        MatrixCursor(arrayOf(MediaStore.Images.Media._ID)).apply {
            ids.forEach { addRow(listOf(it)) }
        }

    @Test
    fun emptyCursorMapsToNoPhoto() {
        idCursor().use { assertNull(latestImageUriFromCursor(it)) }
    }

    @Test
    fun firstRowBecomesContentUri() {
        idCursor(42L).use {
            assertEquals(
                "content://media/external/images/media/42",
                latestImageUriFromCursor(it).toString(),
            )
        }
    }

    @Test
    fun onlyTheFirstRowIsRead() {
        idCursor(42L, 7L).use {
            assertEquals(
                "content://media/external/images/media/42",
                latestImageUriFromCursor(it).toString(),
            )
        }
    }

    @Test
    fun missingMediaStoreMapsToNoPhoto() {
        // Robolectric registers no MediaStore provider, so the query
        // comes back null (as it can on a missing volume): that is
        // the same no-photos outcome, never an attach or a crash.
        assertNull(latestRollImageUri(ApplicationProvider.getApplicationContext()))
    }
}
