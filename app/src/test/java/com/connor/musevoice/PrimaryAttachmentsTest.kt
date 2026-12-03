package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Primary attachment logic: per-kind files, attach order, removal. */
class PrimaryAttachmentsTest {

    private val shot = AttachmentKind.SCREENSHOT
    private val photo = AttachmentKind.PHOTO

    @Test fun fileNamesAreKindSpecific() {
        assertEquals("clip-1.photo.jpg", PrimaryAttachments.fileName("clip-1", photo))
        assertEquals("clip-1.shot.jpg", PrimaryAttachments.fileName("clip-1", shot))
        assertEquals("clip-1.attach_order", PrimaryAttachments.orderFileName("clip-1"))
    }

    @Test fun kindOfRoundTripsAndRejectsNonPrimaries() {
        assertEquals(photo, PrimaryAttachments.kindOf("clip-1.photo.jpg", "clip-1"))
        assertEquals(shot, PrimaryAttachments.kindOf("clip-1.shot.jpg", "clip-1"))
        // The legacy single-attachment name is not a primary.
        assertNull(PrimaryAttachments.kindOf("clip-1.jpg", "clip-1"))
        // Reel picks are not primaries.
        assertNull(PrimaryAttachments.kindOf("clip-1.reel-0.jpg", "clip-1"))
        // Another clip's files are not this clip's primaries.
        assertNull(PrimaryAttachments.kindOf("clip-2.photo.jpg", "clip-1"))
    }

    @Test fun screenshotThenPhotoKeepsAttachOrder() {
        var order = emptyList<AttachmentKind>()
        order = PrimaryAttachments.add(order, shot)
        order = PrimaryAttachments.add(order, photo)
        assertEquals(listOf(shot, photo), order)
    }

    @Test fun photoThenScreenshotKeepsAttachOrder() {
        var order = emptyList<AttachmentKind>()
        order = PrimaryAttachments.add(order, photo)
        order = PrimaryAttachments.add(order, shot)
        assertEquals(listOf(photo, shot), order)
    }

    @Test fun attachingAnAttachedKindIsNoOp() {
        val order = listOf(shot, photo)
        assertEquals(order, PrimaryAttachments.add(order, shot))
        assertEquals(order, PrimaryAttachments.add(order, photo))
    }

    @Test fun removeOneOfTwoKeepsTheOther() {
        val order = listOf(shot, photo)
        assertEquals(listOf(photo), PrimaryAttachments.remove(order, shot))
        assertEquals(listOf(shot), PrimaryAttachments.remove(order, photo))
        // Removing a kind that is not attached changes nothing.
        assertEquals(listOf(photo), PrimaryAttachments.remove(listOf(photo), shot))
    }

    @Test fun serializeParseRoundTrips() {
        for (order in listOf(
            emptyList(),
            listOf(photo),
            listOf(shot),
            listOf(shot, photo),
            listOf(photo, shot),
        )) {
            assertEquals(order, PrimaryAttachments.parse(PrimaryAttachments.serialize(order)))
        }
    }

    @Test fun parseDropsJunkAndDuplicates() {
        assertEquals(emptyList<AttachmentKind>(), PrimaryAttachments.parse(null))
        assertEquals(emptyList<AttachmentKind>(), PrimaryAttachments.parse(""))
        assertEquals(emptyList<AttachmentKind>(), PrimaryAttachments.parse("  "))
        assertEquals(
            listOf(shot, photo),
            PrimaryAttachments.parse("SCREENSHOT,BOGUS,PHOTO,SCREENSHOT"),
        )
        assertEquals(listOf(photo), PrimaryAttachments.parse(" photo "))
    }

    @Test fun inOrderDropsKindsWhoseFileIsGone() {
        // Recorded order says screenshot then photo, but the photo
        // file was deleted: only the screenshot remains, in place.
        assertEquals(
            listOf(shot),
            PrimaryAttachments.inOrder(listOf(shot, photo), setOf(shot)),
        )
        assertEquals(
            emptyList<AttachmentKind>(),
            PrimaryAttachments.inOrder(listOf(shot, photo), emptySet()),
        )
    }

    @Test fun inOrderAppendsUnrecordedPresentKinds() {
        // No sidecar at all: present kinds come out in enum order.
        assertEquals(
            listOf(photo, shot),
            PrimaryAttachments.inOrder(emptyList(), setOf(shot, photo)),
        )
        // Sidecar recorded only the photo; a screenshot file is also
        // present (sidecar lost a write): it is not left behind.
        assertEquals(
            listOf(photo, shot),
            PrimaryAttachments.inOrder(listOf(photo), setOf(shot, photo)),
        )
    }
}
