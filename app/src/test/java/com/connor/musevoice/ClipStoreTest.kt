package com.connor.musevoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** Clip file layout: pending dir, uuid naming, ogg listing (e2e relies on it). */
@RunWith(RobolectricTestRunner::class)
class ClipStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun fileLivesInPendingDirWithUuidName() {
        val clipId = ClipStore.newClipId()
        val file = ClipStore.fileFor(context, clipId)
        assertEquals("pending", file.parentFile?.name)
        assertEquals("$clipId.ogg", file.name)
        assertEquals(clipId, file.nameWithoutExtension)
    }

    @Test
    fun pendingClipIdsListsOggFilesOnly() {
        val dir = ClipStore.pendingDir(context)
        dir.listFiles()?.forEach { it.delete() }
        File(dir, "aaa.ogg").writeBytes(byteArrayOf(1))
        File(dir, "bbb.ogg").writeBytes(byteArrayOf(2))
        File(dir, "note.txt").writeBytes(byteArrayOf(3))

        val ids = ClipStore.pendingClipIds(context)
        assertTrue("aaa.ogg" in ids.map { ClipStore.fileFor(context, it).name })
        assertEquals(setOf("aaa", "bbb"), ids.toSet())
    }

    @Test
    fun recordedAtStampRoundTripsVerbatim() {
        val clipId = ClipStore.newClipId()
        val stamp = 1_764_000_000_123L
        ClipStore.stampRecordedAt(context, clipId, stamp)
        // Read back repeatedly, as the first upload attempt and every
        // retry do: the value must be the record-time stamp, unchanged.
        assertEquals(stamp, ClipStore.recordedAtMs(context, clipId))
        assertEquals(stamp, ClipStore.recordedAtMs(context, clipId))
        assertEquals("pending", ClipStore.recordedAtFile(context, clipId).parentFile?.name)
    }

    @Test
    fun recordedAtMissingStampReadsNull() {
        // Clips recorded before stamps existed have no sidecar file;
        // their uploads omit recorded_at_ms and the server falls back
        // to arrival order.
        assertNull(ClipStore.recordedAtMs(context, ClipStore.newClipId()))
    }

    @Test
    fun attachmentFileIsClipNamedJpgInThePendingDir() {
        val clipId = ClipStore.newClipId()
        val file = attachmentFile(context, clipId)
        assertEquals("pending", file.parentFile?.name)
        assertEquals("$clipId.jpg", file.name)
    }
}
