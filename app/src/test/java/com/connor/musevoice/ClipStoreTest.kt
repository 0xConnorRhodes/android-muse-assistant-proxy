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

/** Clip file layout: pending dir, uuid naming, clip-container listing (e2e relies on it). */
@RunWith(RobolectricTestRunner::class)
class ClipStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun fileLivesInPendingDirWithUuidName() {
        val clipId = ClipStore.newClipId()
        val file = ClipStore.fileFor(context, clipId, "ogg")
        assertEquals("pending", file.parentFile?.name)
        assertEquals("$clipId.ogg", file.name)
        assertEquals(clipId, file.nameWithoutExtension)
    }

    @Test
    fun fileForFindsTheContainerThatRecordedTheClip() {
        val clipId = ClipStore.newClipId()
        ClipStore.fileFor(context, clipId, "m4a").writeBytes(byteArrayOf(1))
        assertEquals("$clipId.m4a", ClipStore.fileFor(context, clipId)?.name)
        // No file on disk for the id: the reader form returns null.
        assertNull(ClipStore.fileFor(context, ClipStore.newClipId()))
    }

    @Test
    fun pendingClipIdsListsClipContainerFilesOnly() {
        val dir = ClipStore.pendingDir(context)
        dir.listFiles()?.forEach { it.delete() }
        File(dir, "aaa.ogg").writeBytes(byteArrayOf(1))
        File(dir, "bbb.m4a").writeBytes(byteArrayOf(2))
        File(dir, "note.txt").writeBytes(byteArrayOf(3))

        val ids = ClipStore.pendingClipIds(context)
        assertEquals(setOf("aaa", "bbb"), ids.toSet())
        assertEquals("aaa.ogg", ClipStore.fileFor(context, "aaa")?.name)
        assertEquals("bbb.m4a", ClipStore.fileFor(context, "bbb")?.name)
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
