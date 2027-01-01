package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the multipart wire format of the upload: the parts the server
 * parses (clip_id, source=phone, audio/ogg) and the image part that
 * rides along when an attachment exists. The server's wear_voice tests
 * pin the same contract from the receiving side.
 */
class UploadWorkerBodyTest {

    private fun partValues(body: String, name: String): List<String> {
        // Splits on boundaries and picks out one part's payload.
        val parts = body.split("--musevoice-boundary")
        return parts.mapNotNull { part ->
            val marker = "name=\"$name\""
            if (marker !in part) return@mapNotNull null
            // Payload is everything after the first blank line (CRLF CRLF),
            // minus the trailing CRLF.
            val payloadStart = part.indexOf("\r\n\r\n")
            if (payloadStart < 0) return@mapNotNull null
            part.substring(payloadStart + 4).removeSuffix("\r\n")
        }
    }

    /** A clip file with an exact name: the multipart filename is now
     *  the file's own name, so the assertions need it deterministic. */
    private fun clipFile(name: String, bytes: ByteArray = "AUDIO".toByteArray()): File {
        val dir = java.nio.file.Files.createTempDirectory("clipbody").toFile()
        return File(dir, name).apply { writeBytes(bytes) }
    }

    @Test
    fun audioOnlyBodyHasClipIdSourceAndAudio() {
        val audio = clipFile("clip-1.ogg")
        val body = String(
            UploadWorker.buildMultipartBody("musevoice-boundary", "clip-1", audio, null),
            Charsets.UTF_8,
        )
        assertEquals(listOf("clip-1"), partValues(body, "clip_id"))
        assertEquals(listOf("phone"), partValues(body, "source"))
        assertEquals(listOf("AUDIO"), partValues(body, "file"))
        assertTrue("filename=\"clip-1.ogg\"" in body)
        assertTrue("Content-Type: audio/ogg" in body)
        assertTrue(body.trimEnd().endsWith("--musevoice-boundary--"))
        audio.delete()
    }

    @Test
    fun aacClipTravelsUnderItsOwnExtension() {
        val audio = clipFile("clip-2.m4a")
        val body = String(
            UploadWorker.buildMultipartBody("musevoice-boundary", "clip-2", audio, null),
            Charsets.UTF_8,
        )
        // The transcription API demuxes by filename extension, so the
        // AAC container must not travel as .ogg.
        assertTrue("filename=\"clip-2.m4a\"" in body)
        assertTrue("Content-Type: audio/mp4" in body)
        assertFalse("Content-Type: audio/ogg" in body)
        audio.delete()
    }

    @Test
    fun e2eMarkerAddsTheTestField() {
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody(
                "musevoice-boundary", "clip-e2e", audio, null, e2eTest = true,
            ),
            Charsets.UTF_8,
        )
        assertEquals(listOf("true"), partValues(body, "e2e_test"))
        // Everything else unchanged.
        assertEquals(listOf("phone"), partValues(body, "source"))
        assertEquals(listOf("AUDIO"), partValues(body, "file"))
        audio.delete()
    }

    @Test
    fun unmarkedBodyOmitsTheTestField() {
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody("musevoice-boundary", "clip-x", audio, null),
            Charsets.UTF_8,
        )
        assertFalse("e2e_test" in body)
        audio.delete()
    }

    @Test
    fun e2eMarkerIsActiveOnlyWhileFresh() {
        val marker = File.createTempFile("e2e_test_mode", "")
        val now = System.currentTimeMillis()
        marker.setLastModified(now)
        assertTrue(UploadWorker.isE2eMarkerActive(marker, now))
        // Just inside the TTL.
        assertTrue(UploadWorker.isE2eMarkerActive(marker, now + UploadWorker.E2E_MARKER_TTL_MS))
        // A minute past it: inert.
        assertFalse(
            UploadWorker.isE2eMarkerActive(marker, now + UploadWorker.E2E_MARKER_TTL_MS + 60_000)
        )
        // Clock skew (marker stamped "in the future") is inert, not active.
        assertFalse(UploadWorker.isE2eMarkerActive(marker, now - 1_000))
        marker.delete()
    }

    @Test
    fun missingMarkerFileIsInactive() {
        val missing = File("/nonexistent/e2e_test_mode-${System.nanoTime()}")
        assertFalse(UploadWorker.isE2eMarkerActive(missing, System.currentTimeMillis()))
    }

    @Test
    fun recordedAtStampRidesTheBodyVerbatim() {
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val stamp = 1_764_000_000_123L
        val body = String(
            UploadWorker.buildMultipartBody("musevoice-boundary", "clip-9", audio, null, stamp),
            Charsets.UTF_8,
        )
        assertEquals(listOf(stamp.toString()), partValues(body, "recorded_at_ms"))
        audio.delete()
    }

    @Test
    fun noStampOmitsTheField() {
        // Pre-stamp clips (and any caller without a stamp) must produce
        // exactly the old wire format: the server treats a missing
        // recorded_at_ms as arrival order.
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody("musevoice-boundary", "clip-10", audio, null),
            Charsets.UTF_8,
        )
        assertFalse("recorded_at_ms" in body)
        audio.delete()
    }

    @Test
    fun imageRidesTheBodyWhenPresent() {
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val image = File.createTempFile("clip", ".jpg").apply { writeBytes("JPGDATA".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody("musevoice-boundary", "clip-2", audio, image),
            Charsets.UTF_8,
        )
        assertEquals(listOf("JPGDATA"), partValues(body, "image"))
        assertTrue("name=\"image\"" in body)
        assertTrue("Content-Type: image/jpeg" in body)
        // Audio still intact alongside.
        assertEquals(listOf("AUDIO"), partValues(body, "file"))
        audio.delete()
        image.delete()
    }


    @Test
    fun multipleImagesRideInOrderFirstOnLegacyPart() {
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val one = File.createTempFile("oneA", ".jpg").apply { writeBytes("ONE".toByteArray()) }
        val two = File.createTempFile("twoB", ".jpg").apply { writeBytes("TWO".toByteArray()) }
        val three = File.createTempFile("threeC", ".jpg").apply { writeBytes("THREE".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody("musevoice-boundary", "clip-4", audio, listOf(one, two, three)),
            Charsets.UTF_8,
        )
        assertEquals(listOf("ONE"), partValues(body, "image"))
        assertEquals(listOf("TWO", "THREE"), partValues(body, "images"))
        assertEquals(listOf("AUDIO"), partValues(body, "file"))
        audio.delete(); one.delete(); two.delete(); three.delete()
    }

    @Test
    fun binaryAudioBytesSurviveVerbatim() {
        val raw = ByteArray(256) { (it % 251 + 1).toByte() } // no CRLF bytes
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes(raw) }
        val bytes = UploadWorker.buildMultipartBody("musevoice-boundary", "clip-3", audio, null)
        // ISO-8859-1 maps bytes 1:1 to chars, so string offsets are byte
        // offsets. Find the payload between the file part's blank line
        // and the next boundary; compare byte-for-byte.
        val text = String(bytes, Charsets.ISO_8859_1)
        val fileHeader = text.indexOf("name=\"file\"")
        val headerEnd = text.indexOf("\r\n\r\n", fileHeader)
        val boundaryStart = text.lastIndexOf("--musevoice-boundary")
        val payload = bytes.copyOfRange(headerEnd + 4, boundaryStart - 2) // minus CRLF
        assertTrue("audio payload altered", payload.contentEquals(raw))
        audio.delete()
    }
}
