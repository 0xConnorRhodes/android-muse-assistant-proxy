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
 * per-kind files, the attach-order sidecar, and how
 * [allAttachmentFiles] orders primaries ahead of reel picks.
 */
@RunWith(RobolectricTestRunner::class)
class PrimaryAttachmentsDiskTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun touch(clipId: String, name: String) {
        File(ClipStore.pendingDir(context), name).writeBytes(byteArrayOf(1))
    }

    private fun names(files: List<File>): List<String> = files.map { it.name }

    @Test fun screenshotThenPhotoUploadsInAttachOrder() {
        val clipId = "clip-shot-first"
        deleteAllAttachments(context, clipId)
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.SCREENSHOT))
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.PHOTO))
        writePrimaryOrder(
            context, clipId,
            listOf(AttachmentKind.SCREENSHOT, AttachmentKind.PHOTO),
        )
        assertEquals(
            listOf("$clipId.shot.jpg", "$clipId.photo.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun photoThenScreenshotUploadsInAttachOrder() {
        val clipId = "clip-photo-first"
        deleteAllAttachments(context, clipId)
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.PHOTO))
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.SCREENSHOT))
        writePrimaryOrder(
            context, clipId,
            listOf(AttachmentKind.PHOTO, AttachmentKind.SCREENSHOT),
        )
        assertEquals(
            listOf("$clipId.photo.jpg", "$clipId.shot.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun removingOnePrimaryLeavesTheOtherForUpload() {
        val clipId = "clip-remove-one"
        deleteAllAttachments(context, clipId)
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.SCREENSHOT))
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.PHOTO))
        writePrimaryOrder(
            context, clipId,
            listOf(AttachmentKind.SCREENSHOT, AttachmentKind.PHOTO),
        )
        // The UI's delete: file gone, kind out of the sidecar.
        primaryAttachmentFile(context, clipId, AttachmentKind.SCREENSHOT).delete()
        writePrimaryOrder(context, clipId, listOf(AttachmentKind.PHOTO))
        assertEquals(
            listOf("$clipId.photo.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun reelPicksStillFollowBothPrimaries() {
        val clipId = "clip-with-reel"
        deleteAllAttachments(context, clipId)
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.PHOTO))
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.SCREENSHOT))
        writePrimaryOrder(
            context, clipId,
            listOf(AttachmentKind.PHOTO, AttachmentKind.SCREENSHOT),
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

    @Test fun missingSidecarFallsBackToKindOrder() {
        val clipId = "clip-no-sidecar"
        deleteAllAttachments(context, clipId)
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.SCREENSHOT))
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.PHOTO))
        // No writePrimaryOrder: both files still upload, enum order.
        assertEquals(
            listOf("$clipId.photo.jpg", "$clipId.shot.jpg"),
            names(allAttachmentFiles(context, clipId)),
        )
    }

    @Test fun emptyOrderRemovesTheSidecar() {
        val clipId = "clip-empty-order"
        writePrimaryOrder(context, clipId, listOf(AttachmentKind.PHOTO))
        assertTrue(attachmentOrderFile(context, clipId).isFile)
        writePrimaryOrder(context, clipId, emptyList())
        assertFalse(attachmentOrderFile(context, clipId).isFile)
    }

    @Test fun deleteAllAttachmentsClearsPrimariesAndSidecar() {
        val clipId = "clip-delete-all"
        touch(clipId, "$clipId.jpg")
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.PHOTO))
        touch(clipId, PrimaryAttachments.fileName(clipId, AttachmentKind.SCREENSHOT))
        touch(clipId, ReelAttachments.fileName(clipId, 0))
        writePrimaryOrder(
            context, clipId,
            listOf(AttachmentKind.PHOTO, AttachmentKind.SCREENSHOT),
        )
        deleteAllAttachments(context, clipId)
        assertEquals(emptyList<String>(), names(allAttachmentFiles(context, clipId)))
        assertFalse(attachmentOrderFile(context, clipId).isFile)
        assertFalse(attachmentFile(context, clipId).isFile)
    }
}
