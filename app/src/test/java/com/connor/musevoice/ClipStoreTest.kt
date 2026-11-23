package com.connor.musevoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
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
    fun attachmentFileIsClipNamedJpgInThePendingDir() {
        val clipId = ClipStore.newClipId()
        val file = attachmentFile(context, clipId)
        assertEquals("pending", file.parentFile?.name)
        assertEquals("$clipId.jpg", file.name)
    }
}
