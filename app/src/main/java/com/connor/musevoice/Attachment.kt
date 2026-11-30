package com.connor.musevoice

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.graphics.Bitmap
import java.io.File

/**
 * Visual attachments on a voice note.
 *
 * Primary attachment: ONE photo (rear camera) or screenshot, exactly as
 * before - pending/<clipId>.jpg, one per clip, never both.
 *
 * Reel attachments: any number of photos picked from the device photo
 * reel, IN ADDITION TO the primary. Each pick is copied at pick time to
 * pending/<clipId>.reel-<index>.jpg (index assigned in pick order and
 * never reused within a clip, so removing one never renumbers the
 * others), so a later change to the reel cannot break a queued send.
 * The upload worker sends every one of these files with the clip.
 */
internal enum class AttachmentKind { PHOTO, SCREENSHOT }

internal fun attachmentFile(context: Context, clipId: String): File =
    File(ClipStore.pendingDir(context), "$clipId.jpg")

internal fun saveAttachmentBitmap(context: Context, clipId: String, bitmap: Bitmap): Boolean =
    saveAttachmentBitmapTo(attachmentFile(context, clipId), bitmap)

internal fun saveAttachmentBitmapTo(file: File, bitmap: Bitmap): Boolean {
    return try {
        file.parentFile?.mkdirs()
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
        true
    } catch (_: Exception) { file.delete(); false }
}

/** Pure list logic for reel attachments, unit-testable without disk. */
internal object ReelAttachments {
    private val NAME = Regex("""^(.+)\.reel-(\d+)\.jpg$""")
    fun fileName(clipId: String, index: Int): String = "$clipId.reel-$index.jpg"
    fun indexOf(fileName: String): Int? = NAME.matchEntire(fileName)?.groupValues?.get(2)?.toIntOrNull()
    fun isReelFile(fileName: String, clipId: String): Boolean {
        val m = NAME.matchEntire(fileName) ?: return false
        return m.groupValues[1] == clipId
    }
    /** Next index: one past the highest in use, 0 when none. Never reuses a removed index. */
    fun nextIndex(existingNames: List<String>): Int = (existingNames.mapNotNull { indexOf(it) }.maxOrNull() ?: -1) + 1
    /** Add preserving order; a duplicate name is a no-op. */
    fun add(existing: List<String>, name: String): List<String> = if (name in existing) existing else existing + name
    /** Remove exactly one entry; others keep their order and names. */
    fun remove(existing: List<String>, name: String): List<String> = existing.filter { it != name }
    /** Sort file names by reel index (pick order), non-reel names last in name order. */
    fun sorted(names: List<String>): List<String> = names.sortedWith(compareBy({ indexOf(it) ?: Int.MAX_VALUE }, { it }))
}

internal fun reelAttachmentFile(context: Context, clipId: String, index: Int): File =
    File(ClipStore.pendingDir(context), ReelAttachments.fileName(clipId, index))

/** All reel files for a clip on disk, in pick order. */
internal fun reelAttachmentFiles(context: Context, clipId: String): List<File> {
    val dir = ClipStore.pendingDir(context)
    val names = dir.listFiles()?.map { it.name }?.filter { ReelAttachments.isReelFile(it, clipId) } ?: emptyList()
    return ReelAttachments.sorted(names).map { File(dir, it) }
}

internal fun nextReelAttachmentFile(context: Context, clipId: String): File {
    val existing = reelAttachmentFiles(context, clipId).map { it.name }
    return reelAttachmentFile(context, clipId, ReelAttachments.nextIndex(existing))
}

/** Every attachment file for a clip: primary first, then reel picks in order. */
internal fun allAttachmentFiles(context: Context, clipId: String): List<File> =
    listOf(attachmentFile(context, clipId)).filter { it.isFile } + reelAttachmentFiles(context, clipId)

internal fun deleteAllAttachments(context: Context, clipId: String) {
    attachmentFile(context, clipId).delete()
    reelAttachmentFiles(context, clipId).forEach { it.delete() }
}

/**
 * Copies one picked reel photo into [target] as JPEG with its EXIF
 * orientation baked into the pixels (reel photos are already
 * display-oriented in the picker; this keeps that orientation correct
 * after the JPEG conversion the send path uses). When the bytes cannot
 * be decoded, they are copied verbatim so a pick is never lost.
 */
internal fun importReelImage(context: Context, uri: Uri, target: File): Boolean {
    val bytes = try { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (_: Exception) { null } ?: return false
    if (bytes.isEmpty()) return false
    val orientation = PhotoOrientation.exifOrientation(bytes)
    val decoded = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } catch (_: Exception) { null }
    if (decoded == null) {
        return try { target.parentFile?.mkdirs(); target.writeBytes(bytes); true } catch (_: Exception) { false }
    }
    val oriented = PhotoOrientation.apply(decoded, orientation)
    val ok = saveAttachmentBitmapTo(target, oriented)
    if (oriented !== decoded) oriented.recycle()
    decoded.recycle()
    return ok
}
