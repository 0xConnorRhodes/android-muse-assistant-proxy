package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Test

/** Reel attachment list logic: add, remove one, ordering, index reuse. */
class ReelAttachmentsTest {
    private fun name(i: Int) = ReelAttachments.fileName("clip-1", i)

    @Test fun addAppendsInPickOrder() {
        var list = emptyList<String>()
        list = ReelAttachments.add(list, name(0))
        list = ReelAttachments.add(list, name(1))
        list = ReelAttachments.add(list, name(2))
        assertEquals(listOf(name(0), name(1), name(2)), list)
    }
    @Test fun addDuplicateIsNoOp() {
        assertEquals(listOf(name(0)), ReelAttachments.add(listOf(name(0)), name(0)))
    }
    @Test fun removeDeletesOnlyThatOneAndKeepsOrder() {
        val list = listOf(name(0), name(1), name(2))
        assertEquals(listOf(name(0), name(2)), ReelAttachments.remove(list, name(1)))
        assertEquals(list, ReelAttachments.remove(list, name(9)))
    }
    @Test fun sortedOrdersByIndexNotLexicographically() {
        // Lexicographic order would put reel-10 before reel-2.
        assertEquals(listOf(name(1), name(2), name(10)), ReelAttachments.sorted(listOf(name(10), name(2), name(1))))
    }
    @Test fun nextIndexNeverReusesARemovedIndex() {
        assertEquals(0, ReelAttachments.nextIndex(emptyList()))
        assertEquals(3, ReelAttachments.nextIndex(listOf(name(0), name(2))))
        assertEquals(11, ReelAttachments.nextIndex(listOf(name(10))))
    }
    @Test fun fileNameAndIndexRoundTrip() {
        assertEquals("clip-1.reel-3.jpg", name(3))
        assertEquals(3, ReelAttachments.indexOf(name(3)))
        assertEquals(null, ReelAttachments.indexOf("clip-1.jpg"))
        assertEquals(true, ReelAttachments.isReelFile(name(1), "clip-1"))
        assertEquals(false, ReelAttachments.isReelFile(name(1), "other"))
    }
}
