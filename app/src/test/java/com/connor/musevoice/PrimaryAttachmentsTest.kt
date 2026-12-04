package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Primary attachment logic: per-attachment files, attach order, removal. */
class PrimaryAttachmentsTest {

    private val shot = PrimaryEntry.Screenshot
    private fun photo(index: Int) = PrimaryEntry.Photo(index)

    @Test fun fileNamesAreEntrySpecific() {
        // The first photo keeps the name it has always had; later
        // photos are indexed. The screenshot keeps its own name.
        assertEquals("clip-1.photo.jpg", PrimaryAttachments.fileName("clip-1", photo(0)))
        assertEquals("clip-1.photo-1.jpg", PrimaryAttachments.fileName("clip-1", photo(1)))
        assertEquals("clip-1.photo-2.jpg", PrimaryAttachments.fileName("clip-1", photo(2)))
        assertEquals("clip-1.shot.jpg", PrimaryAttachments.fileName("clip-1", shot))
        assertEquals("clip-1.attach_order", PrimaryAttachments.orderFileName("clip-1"))
    }

    @Test fun entryOfRoundTripsAndRejectsNonPrimaries() {
        assertEquals(photo(0), PrimaryAttachments.entryOf("clip-1.photo.jpg", "clip-1"))
        assertEquals(photo(3), PrimaryAttachments.entryOf("clip-1.photo-3.jpg", "clip-1"))
        assertEquals(shot, PrimaryAttachments.entryOf("clip-1.shot.jpg", "clip-1"))
        // The legacy single-attachment name is not a primary.
        assertNull(PrimaryAttachments.entryOf("clip-1.jpg", "clip-1"))
        // Reel picks are not primaries.
        assertNull(PrimaryAttachments.entryOf("clip-1.reel-0.jpg", "clip-1"))
        // Another clip's files are not this clip's primaries.
        assertNull(PrimaryAttachments.entryOf("clip-2.photo.jpg", "clip-1"))
        assertNull(PrimaryAttachments.entryOf("clip-2.photo-1.jpg", "clip-1"))
    }

    @Test fun photoIndexOfReadsPlainAndIndexedNames() {
        assertEquals(0, PrimaryAttachments.photoIndexOf("clip-1.photo.jpg", "clip-1"))
        assertEquals(2, PrimaryAttachments.photoIndexOf("clip-1.photo-2.jpg", "clip-1"))
        assertNull(PrimaryAttachments.photoIndexOf("clip-1.shot.jpg", "clip-1"))
        assertNull(PrimaryAttachments.photoIndexOf("clip-1.reel-2.jpg", "clip-1"))
        assertNull(PrimaryAttachments.photoIndexOf("clip-1.jpg", "clip-1"))
    }

    @Test fun attachOrderIsPreservedAcrossPhotosAndScreenshot() {
        var order = emptyList<PrimaryEntry>()
        order = PrimaryAttachments.addScreenshot(order)
        order = PrimaryAttachments.addPhoto(order, 0)
        order = PrimaryAttachments.addPhoto(order, 1)
        assertEquals(listOf(shot, photo(0), photo(1)), order)

        var other = emptyList<PrimaryEntry>()
        other = PrimaryAttachments.addPhoto(other, 0)
        other = PrimaryAttachments.addPhoto(other, 1)
        other = PrimaryAttachments.addScreenshot(other)
        assertEquals(listOf(photo(0), photo(1), shot), other)
    }

    @Test fun attachingTheSameAttachmentTwiceIsNoOp() {
        val order = listOf(shot, photo(0), photo(1))
        assertEquals(order, PrimaryAttachments.addScreenshot(order))
        assertEquals(order, PrimaryAttachments.addPhoto(order, 0))
        assertEquals(order, PrimaryAttachments.addPhoto(order, 1))
        // A NEW photo index always appends.
        assertEquals(order + photo(2), PrimaryAttachments.addPhoto(order, 2))
    }

    @Test fun removeOneLeavesTheOthersInPlace() {
        val order = listOf(shot, photo(0), photo(1))
        assertEquals(listOf(photo(0), photo(1)), PrimaryAttachments.remove(order, shot))
        assertEquals(listOf(shot, photo(1)), PrimaryAttachments.remove(order, photo(0)))
        assertEquals(listOf(shot, photo(0)), PrimaryAttachments.remove(order, photo(1)))
        // Removing an entry that is not attached changes nothing.
        assertEquals(listOf(photo(0)), PrimaryAttachments.remove(listOf(photo(0)), shot))
        assertEquals(listOf(photo(0)), PrimaryAttachments.remove(listOf(photo(0)), photo(1)))
    }

    @Test fun serializeParseRoundTrips() {
        for (order in listOf(
            emptyList(),
            listOf(photo(0)),
            listOf(shot),
            listOf(shot, photo(0)),
            listOf(photo(0), shot),
            listOf(photo(0), photo(1), shot),
            listOf(photo(0), shot, photo(2)),
        )) {
            assertEquals(order, PrimaryAttachments.parse(PrimaryAttachments.serialize(order)))
        }
        // The tokens on disk: first photo is the legacy PHOTO token.
        assertEquals(
            "PHOTO,PHOTO-2,SCREENSHOT",
            PrimaryAttachments.serialize(listOf(photo(0), photo(2), shot)),
        )
    }

    @Test fun parseAcceptsLegacySidecars() {
        // Sidecars written when one photo was the limit.
        assertEquals(listOf(shot, photo(0)), PrimaryAttachments.parse("SCREENSHOT,PHOTO"))
        assertEquals(listOf(photo(0), shot), PrimaryAttachments.parse("PHOTO,SCREENSHOT"))
        assertEquals(listOf(photo(0)), PrimaryAttachments.parse("PHOTO"))
    }

    @Test fun parseDropsJunkAndDuplicates() {
        assertEquals(emptyList<PrimaryEntry>(), PrimaryAttachments.parse(null))
        assertEquals(emptyList<PrimaryEntry>(), PrimaryAttachments.parse(""))
        assertEquals(emptyList<PrimaryEntry>(), PrimaryAttachments.parse("  "))
        assertEquals(
            listOf(shot, photo(0)),
            PrimaryAttachments.parse("SCREENSHOT,BOGUS,PHOTO,SCREENSHOT"),
        )
        assertEquals(
            listOf(photo(0), photo(1)),
            PrimaryAttachments.parse("PHOTO,PHOTO-1,PHOTO,PHOTO-1"),
        )
        assertEquals(listOf(photo(0)), PrimaryAttachments.parse(" photo "))
        // PHOTO-0 is the first photo under its indexed spelling.
        assertEquals(listOf(photo(0)), PrimaryAttachments.parse("PHOTO-0"))
    }

    @Test fun inOrderDropsEntriesWhoseFileIsGone() {
        // Recorded order says screenshot, photo, photo — but the
        // first photo's file was deleted: the rest keep their places.
        assertEquals(
            listOf(shot, photo(1)),
            PrimaryAttachments.inOrder(listOf(shot, photo(0), photo(1)), setOf(shot, photo(1))),
        )
        assertEquals(
            emptyList<PrimaryEntry>(),
            PrimaryAttachments.inOrder(listOf(shot, photo(0)), emptySet()),
        )
    }

    @Test fun inOrderAppendsUnrecordedPresentEntries() {
        // No sidecar at all: photos in index order, screenshot last
        // (the old kind order).
        assertEquals(
            listOf(photo(0), photo(1), shot),
            PrimaryAttachments.inOrder(emptyList(), setOf(shot, photo(1), photo(0))),
        )
        // Sidecar recorded only the screenshot; photo files are also
        // present (sidecar lost a write): they are not left behind.
        assertEquals(
            listOf(shot, photo(0), photo(1)),
            PrimaryAttachments.inOrder(listOf(shot), setOf(shot, photo(0), photo(1))),
        )
    }

    @Test fun nextPhotoIndexNeverReusesALiveIndex() {
        val clip = "clip-1"
        assertEquals(0, PrimaryAttachments.nextPhotoIndex(emptyList(), clip))
        assertEquals(1, PrimaryAttachments.nextPhotoIndex(listOf("clip-1.photo.jpg"), clip))
        assertEquals(
            3,
            PrimaryAttachments.nextPhotoIndex(
                listOf("clip-1.photo.jpg", "clip-1.photo-2.jpg"), clip,
            ),
        )
        // Other names in the dir do not move the counter.
        assertEquals(
            1,
            PrimaryAttachments.nextPhotoIndex(
                listOf(
                    "clip-1.photo.jpg", "clip-1.shot.jpg", "clip-1.reel-4.jpg",
                    "clip-2.photo-9.jpg", "clip-1.jpg",
                ),
                clip,
            ),
        )
    }
}
