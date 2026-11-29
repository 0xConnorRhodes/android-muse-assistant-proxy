package com.connor.musevoice

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/**
 * Orientation baking: a captured sensor frame (landscape pixels, the
 * shot's rotation only in EXIF) must be saved with the rotation in the
 * pixels and a normal/absent EXIF orientation, for every orientation
 * the camera can stamp. Fixtures are real JPEGs with a real EXIF tag
 * written by androidx ExifInterface, the same parser the fix uses.
 */
@RunWith(RobolectricTestRunner::class)
class PhotoOrientationTest {

    // The sensor frame: landscape, like Connor's 4000x3000 example.
    private val frameW = 40
    private val frameH = 20

    private fun jpegWithOrientation(orientation: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(120, 60, 30))
        val raw = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            out.toByteArray()
        }
        val tmp = File.createTempFile("fixture", ".jpg")
        try {
            tmp.writeBytes(raw)
            val exif = ExifInterface(tmp.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            exif.saveAttributes()
            val bytes = tmp.readBytes()
            assertEquals(orientation, PhotoOrientation.exifOrientation(bytes))
            return bytes
        } finally {
            tmp.delete()
        }
    }

    private fun bakeAndCheck(orientation: Int, expectedW: Int, expectedH: Int) {
        val bytes = jpegWithOrientation(orientation)
        val out = File.createTempFile("baked", ".jpg")
        try {
            assertTrue(bakeCapturedPhoto(bytes, out))
            val decoded = BitmapFactory.decodeFile(out.absolutePath)
            assertEquals("width for orientation $orientation", expectedW, decoded.width)
            assertEquals("height for orientation $orientation", expectedH, decoded.height)
            // Saved tag is normal (1) or absent (0/UNDEFINED): never a rotation.
            val saved = ExifInterface(out.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            assertTrue(
                "saved orientation for $orientation was $saved",
                saved == ExifInterface.ORIENTATION_NORMAL ||
                    saved == ExifInterface.ORIENTATION_UNDEFINED,
            )
        } finally {
            out.delete()
        }
    }

    @Test fun orientation1StaysLandscape() =
        bakeAndCheck(ExifInterface.ORIENTATION_NORMAL, frameW, frameH)

    @Test fun orientation3StaysLandscapeDims() =
        bakeAndCheck(ExifInterface.ORIENTATION_ROTATE_180, frameW, frameH)

    @Test fun orientation6BecomesPortrait() =
        bakeAndCheck(ExifInterface.ORIENTATION_ROTATE_90, frameH, frameW)

    @Test fun orientation8BecomesPortrait() =
        bakeAndCheck(ExifInterface.ORIENTATION_ROTATE_270, frameH, frameW)

    @Test fun outputDimensionsSwapOnlyForQuarterTurns() {
        assertEquals(4000 to 3000, PhotoOrientation.outputDimensions(4000, 3000, ExifInterface.ORIENTATION_NORMAL))
        assertEquals(4000 to 3000, PhotoOrientation.outputDimensions(4000, 3000, ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(3000 to 4000, PhotoOrientation.outputDimensions(4000, 3000, ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(3000 to 4000, PhotoOrientation.outputDimensions(4000, 3000, ExifInterface.ORIENTATION_ROTATE_270))
        assertEquals(3000 to 4000, PhotoOrientation.outputDimensions(4000, 3000, ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(3000 to 4000, PhotoOrientation.outputDimensions(4000, 3000, ExifInterface.ORIENTATION_TRANSVERSE))
        assertEquals(4000 to 3000, PhotoOrientation.outputDimensions(4000, 3000, ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
    }

    @Test fun rotationDegreesForEachOrientation() {
        assertEquals(0, PhotoOrientation.rotationDegrees(ExifInterface.ORIENTATION_NORMAL))
        assertEquals(180, PhotoOrientation.rotationDegrees(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(90, PhotoOrientation.rotationDegrees(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(270, PhotoOrientation.rotationDegrees(ExifInterface.ORIENTATION_ROTATE_270))
        assertFalse(PhotoOrientation.isFlipped(ExifInterface.ORIENTATION_ROTATE_90))
        assertTrue(PhotoOrientation.isFlipped(ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
    }

    @Test fun applySwapsBitmapDimensionsForQuarterTurns() {
        val src = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
        assertEquals(frameH, PhotoOrientation.apply(src, ExifInterface.ORIENTATION_ROTATE_90).width)
        assertEquals(frameW, PhotoOrientation.apply(src, ExifInterface.ORIENTATION_ROTATE_90).height)
        assertEquals(frameH, PhotoOrientation.apply(src, ExifInterface.ORIENTATION_ROTATE_270).width)
        assertEquals(frameW, PhotoOrientation.apply(src, ExifInterface.ORIENTATION_ROTATE_180).width)
        assertTrue(PhotoOrientation.apply(src, ExifInterface.ORIENTATION_NORMAL) === src)
    }

    @Test fun jpegWithoutExifIsWrittenUnchanged() {
        val bitmap = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
        val raw = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            out.toByteArray()
        }
        // No EXIF segment: orientation reads as NORMAL or UNDEFINED.
        assertTrue(
            PhotoOrientation.exifOrientation(raw) in listOf(
                ExifInterface.ORIENTATION_NORMAL, ExifInterface.ORIENTATION_UNDEFINED,
            ),
        )
        val dir = Files.createTempDirectory("bake").toFile()
        val out = File(dir, "plain.jpg")
        assertTrue(bakeCapturedPhoto(raw, out))
        assertTrue(raw.contentEquals(out.readBytes()))
    }
}
