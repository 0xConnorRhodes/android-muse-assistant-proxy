package com.connor.musevoice

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Baking camera orientation into pixels.
 *
 * A CameraX still capture arrives as the sensor's landscape frame, a
 * JPEG whose only record of the shot's orientation is the EXIF
 * orientation tag (6 for a portrait shot on the rear camera). Any
 * consumer that decodes pixels without applying EXIF - the annotation
 * editor, the thumbnail decoder, most upload viewers - then shows the
 * photo sideways. So at capture time the rotation is applied to the
 * pixels themselves and the file is re-saved with no orientation tag
 * (Bitmap.compress writes no EXIF), and every consumer sees the photo
 * exactly as shot with no per-consumer handling.
 */
internal object PhotoOrientation {

    /** True for the orientations that transpose width and height. */
    fun swapsDimensions(orientation: Int): Boolean =
        orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270

    /** Pixel dimensions of the image after [orientation] is baked in. */
    fun outputDimensions(width: Int, height: Int, orientation: Int): Pair<Int, Int> =
        if (swapsDimensions(orientation)) height to width else width to height

    fun rotationDegrees(orientation: Int): Int = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180,
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }

    fun isFlipped(orientation: Int): Boolean = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
        ExifInterface.ORIENTATION_FLIP_VERTICAL,
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_TRANSVERSE -> true
        else -> false
    }

    fun matrixFor(orientation: Int): Matrix {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.postRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> Unit // NORMAL / UNDEFINED: nothing to bake
        }
        return matrix
    }

    /**
     * A copy of [source] with [orientation] applied to the pixels.
     * Returns [source] itself when there is nothing to do.
     */
    fun apply(source: Bitmap, orientation: Int): Bitmap {
        if (orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED
        ) {
            return source
        }
        return Bitmap.createBitmap(
            source, 0, 0, source.width, source.height, matrixFor(orientation), true,
        )
    }

    /** The EXIF orientation recorded in a JPEG, NORMAL when absent/unreadable. */
    fun exifOrientation(jpegBytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(jpegBytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }
}

/**
 * Saves a captured camera JPEG to [outputFile] with its EXIF
 * orientation baked into the pixels. A capture already in display
 * orientation (tag 1 or absent) is written byte for byte. A rotated
 * capture is decoded, rotated, and re-encoded as JPEG, which carries
 * no EXIF orientation tag. True when the file was written; on a decode
 * failure the raw bytes are written instead, so a photo is never lost
 * over a rotation failure.
 */
internal fun bakeCapturedPhoto(jpegBytes: ByteArray, outputFile: File): Boolean {
    val orientation = PhotoOrientation.exifOrientation(jpegBytes)
    if (orientation == ExifInterface.ORIENTATION_NORMAL ||
        orientation == ExifInterface.ORIENTATION_UNDEFINED
    ) {
        return writeBytes(outputFile, jpegBytes)
    }
    val decoded = try {
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
    } catch (_: Exception) {
        null
    } ?: return writeBytes(outputFile, jpegBytes)
    val rotated = PhotoOrientation.apply(decoded, orientation)
    return try {
        outputFile.parentFile?.mkdirs()
        outputFile.outputStream().use { out ->
            rotated.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        true
    } catch (_: Exception) {
        writeBytes(outputFile, jpegBytes)
    } finally {
        if (rotated !== decoded) rotated.recycle()
        decoded.recycle()
    }
}

private fun writeBytes(file: File, bytes: ByteArray): Boolean = try {
    file.parentFile?.mkdirs()
    file.writeBytes(bytes)
    true
} catch (_: Exception) {
    false
}
