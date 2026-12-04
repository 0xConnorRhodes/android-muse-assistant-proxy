package com.connor.musevoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The on-disk primary-attachment layout the upload worker reads:
 * per-attachment files, the attach-order sidecar, and how
 * [allAttachmentFiles] orders primaries ahead of reel picks.
 */
@RunWith(RobolectricTestRunner::class)
class PrimaryAttachmentsDiskTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun touch(clipId: String, name: String) {
        File(ClipStore.pendingDir(context), name).writeBytes(byteArrayOf(1))
    }

    private fun names(files: List<File>): List<String> = files.map { it.name }

    private fun shot(clipId: String) = PrimaryAttachments.fileName(clipId, PrimaryEntry.Screenshot)
    private fun photo(clipId: String, index: Int) =
        PrimaryAttachments.fileName(clipId, PrimaryEntry.Photo(index))

    @Test fun screenshotThenPhotoUploadsInAttachOrder() {
        val clipId = "clip-shot-first"
        deleteAllAttachments(context, clipId)
        touch(clipId, shot(clipId))
        touch(clipId, photo(clipId, 0))
        writePrimaryOrder(
            context, clipId,
            listOf(PrimaryEntry.Screenshot, PrimaryEntry.Photo(0)),
        )
        assertEquals(
            listOf("$clipId.shot.jpg", "$clipId.photo.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun photoThenScreenshotUploadsInAttachOrder() {
        val clipId = "clip-photo-first"
        deleteAllAttachments(context, clipId)
        touch(clipId, photo(clipId, 0))
        touch(clipId, shot(clipId))
        writePrimaryOrder(
            context, clipId,
            listOf(PrimaryEntry.Photo(0), PrimaryEntry.Screenshot),
        )
        assertEquals(
            listOf("$clipId.photo.jpg", "$clipId.shot.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun multiplePhotosUploadInAttachOrder() {
        val clipId = "clip-many-photos"
        deleteAllAttachments(context, clipId)
        touch(clipId, photo(clipId, 0))
        touch(clipId, shot(clipId))
        touch(clipId, photo(clipId, 1))
        touch(clipId, photo(clipId, 2))
        // Attached: photo, screenshot, photo, photo.
        writePrimaryOrder(
            context, clipId,
            listOf(
                PrimaryEntry.Photo(0), PrimaryEntry.Screenshot,
                PrimaryEntry.Photo(1), PrimaryEntry.Photo(2),
            ),
        )
        assertEquals(
            listOf(
                "$clipId.photo.jpg", "$clipId.shot.jpg",
                "$clipId.photo-1.jpg", "$clipId.photo-2.jpg",
            ),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun removingOnePrimaryLeavesTheOtherForUpload() {
        val clipId = "clip-remove-one"
        deleteAllAttachments(context, clipId)
        touch(clipId, shot(clipId))
        touch(clipId, photo(clipId, 0))
        writePrimaryOrder(
            context, clipId,
            listOf(PrimaryEntry.Screenshot, PrimaryEntry.Photo(0)),
        )
        // The UI's delete: file gone, entry out of the sidecar.
        primaryAttachmentFile(context, clipId, PrimaryEntry.Screenshot).delete()
        writePrimaryOrder(context, clipId, listOf(PrimaryEntry.Photo(0)))
        assertEquals(
            listOf("$clipId.photo.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun removingOnePhotoLeavesTheOtherPhotosForUpload() {
        val clipId = "clip-remove-photo"
        deleteAllAttachments(context, clipId)
        touch(clipId, photo(clipId, 0))
        touch(clipId, photo(clipId, 1))
        touch(clipId, shot(clipId))
        writePrimaryOrder(
            context, clipId,
            listOf(PrimaryEntry.Photo(0), PrimaryEntry.Photo(1), PrimaryEntry.Screenshot),
        )
        // Delete the FIRST photo via its own X: file gone, entry out
        // of the sidecar; the second photo keeps its name and place.
        primaryAttachmentFile(context, clipId, PrimaryEntry.Photo(0)).delete()
        writePrimaryOrder(
            context, clipId,
            listOf(PrimaryEntry.Photo(1), PrimaryEntry.Screenshot),
        )
        assertEquals(
            listOf("$clipId.photo-1.jpg", "$clipId.shot.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun nextPhotoFileSkipsAttachedPhotos() {
        val clipId = "clip-next-photo"
        deleteAllAttachments(context, clipId)
        assertEquals("$clipId.photo.jpg", nextPhotoAttachmentFile(context, clipId).name)
        touch(clipId, photo(clipId, 0))
        assertEquals("$clipId.photo-1.jpg", nextPhotoAttachmentFile(context, clipId).name)
        touch(clipId, photo(clipId, 1))
        touch(clipId, shot(clipId))
        assertEquals("$clipId.photo-2.jpg", nextPhotoAttachmentFile(context, clipId).name)
        deleteAllAttachments(context, clipId)
    }

    @Test fun reelPicksStillFollowBothPrimaries() {
        val clipId = "clip-with-reel"
        deleteAllAttachments(context, clipId)
        touch(clipId, photo(clipId, 0))
        touch(clipId, shot(clipId))
        writePrimaryOrder(
            context, clipId,
            listOf(PrimaryEntry.Photo(0), PrimaryEntry.Screenshot),
        )
        touch(clipId, ReelAttachments.fileName(clipId, 0))
        touch(clipId, ReelAttachments.fileName(clipId, 1))
        assertEquals(
            listOf(
                "$clipId.photo.jpg", "$clipId.shot.jpg",
                "$clipId.reel-0.jpg", "$clipId.reel-1.jpg",
            ),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun legacySingleAttachmentStillUploadsFirst() {
        val clipId = "clip-legacy"
        deleteAllAttachments(context, clipId)
        touch(clipId, "$clipId.jpg")
        assertEquals(
            listOf("$clipId.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun missingSidecarFallsBackToIndexThenScreenshot() {
        val clipId = "clip-no-sidecar"
        deleteAllAttachments(context, clipId)
        touch(clipId, shot(clipId))
        touch(clipId, photo(clipId, 1))
        touch(clipId, photo(clipId, 0))
        // No writePrimaryOrder: every file still uploads, photos in
        // index order and the screenshot last.
        assertEquals(
            listOf("$clipId.photo.jpg", "$clipId.photo-1.jpg", "$clipId.shot.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun emptyOrderRemovesTheSidecar() {
        val clipId = "clip-empty-order"
        writePrimaryOrder(context, clipId, listOf(PrimaryEntry.Photo(0)))
        assertTrue(attachmentOrderFile(context, clipId).isFile)
        writePrimaryOrder(context, clipId, emptyList())
        assertFalse(attachmentOrderFile(context, clipId).isFile)
    }

    @Test fun deleteAllAttachmentsClearsPrimariesAndSidecar() {
        val clipId = "clip-delete-all"
        touch(clipId, "$clipId.jpg")
        touch(clipId, photo(clipId, 0))
        touch(clipId, photo(clipId, 3))
        touch(clipId, shot(clipId))
        touch(clipId, ReelAttachments.fileName(clipId, 0))
        writePrimaryOrder(
            context, clipId,
            listOf(PrimaryEntry.Photo(0), PrimaryEntry.Photo(3), PrimaryEntry.Screenshot),
        )
        deleteAllAttachments(context, clipId)
        assertEquals(emptyList<String>(), names(allAttachmentFiles(context, clipId)))
        assertFalse(attachmentOrderFile(context, clipId).isFile)
        assertFalse(attachmentFile(context, clipId).isFile)
        assertFalse(File(ClipStore.pendingDir(context), photo(clipId, 3)).isFile)
    }
}
