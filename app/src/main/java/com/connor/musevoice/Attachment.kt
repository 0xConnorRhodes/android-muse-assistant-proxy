package com.connor.musevoice

import android.content.Context
import android.graphics.Bitmap
import java.io.File

/**
 * The one optional visual attachment on a voice note: a photo (rear
 * camera) or a screenshot (session-start screenshot, or the
 * accessibility fallback capture). One attachment per clip,
 * never both — the recording screen hides both buttons while one is
 * attached, and switching types means deleting first.
 *
 * Storage: app-private only, keyed to the clip (pending/<clipId>.jpg)
 * next to the audio, so the upload queue carries both through retries
 * and process death. Never written to the gallery; the worker deletes
 * the file only after the server accepts the upload.
 */
internal enum class AttachmentKind {
    PHOTO,
    SCREENSHOT,
}

/** The file the attachment lives at while the clip is queued. */
internal fun attachmentFile(context: Context, clipId: String): File =
    File(ClipStore.pendingDir(context), "$clipId.jpg")

/** Saves the bitmap as the clip's attachment; true when written. */
internal fun saveAttachmentBitmap(context: Context, clipId: String, bitmap: Bitmap): Boolean {
    val file = attachmentFile(context, clipId)
    return try {
        file.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
        true
    } catch (_: Exception) {
        file.delete()
        false
    }
}
