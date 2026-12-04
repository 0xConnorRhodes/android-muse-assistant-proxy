package com.connor.musevoice

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.graphics.Bitmap
import java.io.File

/**
 * Visual attachments on a voice note.
 *
 * Primary attachments: any number of camera photos and ONE screenshot
 * can ride the same clip (2026-12; before that the primary was one
 * image, then one photo and one screenshot). Each camera photo has its
 * own file — pending/<clipId>.photo.jpg for the first, then
 * pending/<clipId>.photo-<index>.jpg (index assigned in take order and
 * never reused within a clip while its file exists, so removing one
 * never renumbers the others) — and the screenshot has
 * pending/<clipId>.shot.jpg. A sidecar (pending/<clipId>.attach_order,
 * the recorded-at stamp's pattern) records the order the primaries
 * were attached in, one token per attachment (PHOTO for the first
 * photo, PHOTO-<index> for later ones, SCREENSHOT), so the upload
 * sends them in that order even though the worker never sees the
 * recording UI's state. Sidecars written when only one photo could
 * attach hold plain PHOTO/SCREENSHOT tokens and parse unchanged.
 * Clips recorded before the split carry the single legacy file
 * pending/<clipId>.jpg; it still uploads, ahead of any kind-specific
 * files.
 *
 * Reel attachments: any number of photos picked from the device photo
 * reel, IN ADDITION TO the primaries. Each pick is copied at pick time to
 * pending/<clipId>.reel-<index>.jpg (index assigned in pick order and
 * never reused within a clip, so removing one never renumbers the
 * others), so a later change to the reel cannot break a queued send.
 * The upload worker sends every one of these files with the clip.
 */

/** One primary attachment on a clip: a camera photo (identified by
 * its never-reused index) or the screenshot. */
internal sealed interface PrimaryEntry {
    data class Photo(val index: Int) : PrimaryEntry
    data object Screenshot : PrimaryEntry
}

internal fun attachmentFile(context: Context, clipId: String): File =
    File(ClipStore.pendingDir(context), "$clipId.jpg")

internal fun saveAttachmentBitmap(context: Context, clipId: String, entry: PrimaryEntry, bitmap: Bitmap): Boolean =
    saveAttachmentBitmapTo(primaryAttachmentFile(context, clipId, entry), bitmap)

internal fun saveAttachmentBitmapTo(file: File, bitmap: Bitmap): Boolean {
    return try {
        file.parentFile?.mkdirs()
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
        true
    } catch (_: Exception) { file.delete(); false }
}

/** Pure naming and ordering logic for the primary attachments. */
internal object PrimaryAttachments {
    fun photoFileName(clipId: String, index: Int): String =
        if (index == 0) "$clipId.photo.jpg" else "$clipId.photo-$index.jpg"

    fun screenshotFileName(clipId: String): String = "$clipId.shot.jpg"

    fun fileName(clipId: String, entry: PrimaryEntry): String = when (entry) {
        is PrimaryEntry.Photo -> photoFileName(clipId, entry.index)
        PrimaryEntry.Screenshot -> screenshotFileName(clipId)
    }

    fun orderFileName(clipId: String): String = "$clipId.attach_order"

    private fun photoRegex(clipId: String): Regex =
        Regex("""^${Regex.escape(clipId)}\.photo(?:-(\d+))?\.jpg$""")

    /** The photo index a file name holds for [clipId], or null: the
     * legacy single-attachment name, the screenshot, the reel names,
     * and other clips' files are not camera photos of this clip. */
    fun photoIndexOf(fileName: String, clipId: String): Int? {
        val match = photoRegex(clipId).matchEntire(fileName) ?: return null
        val digits = match.groupValues[1]
        return if (digits.isEmpty()) 0 else digits.toIntOrNull()
    }

    /** The entry a file name holds for [clipId], or null: the legacy
     * single-attachment name and the reel names are not primaries. */
    fun entryOf(fileName: String, clipId: String): PrimaryEntry? {
        photoIndexOf(fileName, clipId)?.let { return PrimaryEntry.Photo(it) }
        return if (fileName == screenshotFileName(clipId)) PrimaryEntry.Screenshot else null
    }

    /** The sidecar token for an entry. The first photo keeps the
     * legacy PHOTO token, so a sidecar written by an older build and
     * one written now mean the same thing for the single-photo case. */
    fun token(entry: PrimaryEntry): String = when (entry) {
        is PrimaryEntry.Photo -> if (entry.index == 0) "PHOTO" else "PHOTO-${entry.index}"
        PrimaryEntry.Screenshot -> "SCREENSHOT"
    }

    /** Parse one sidecar token; unknown tokens drop out. */
    fun entryForToken(raw: String): PrimaryEntry? {
        val token = raw.trim().uppercase()
        return when {
            token == "PHOTO" -> PrimaryEntry.Photo(0)
            token == "SCREENSHOT" -> PrimaryEntry.Screenshot
            token.startsWith("PHOTO-") ->
                token.removePrefix("PHOTO-").toIntOrNull()
                    ?.takeIf { it >= 0 }
                    ?.let { PrimaryEntry.Photo(it) }
            else -> null
        }
    }

    /** Attach a camera photo: appended, so the list stays in attach
     * order. Attaching an index that is already attached is a no-op
     * (its file is simply rewritten). */
    fun addPhoto(order: List<PrimaryEntry>, index: Int): List<PrimaryEntry> {
        val entry = PrimaryEntry.Photo(index)
        return if (entry in order) order else order + entry
    }

    /** Attach the screenshot: appended; a second attach is a no-op
     * (only one screenshot rides a clip). */
    fun addScreenshot(order: List<PrimaryEntry>): List<PrimaryEntry> =
        if (PrimaryEntry.Screenshot in order) order else order + PrimaryEntry.Screenshot

    /** Detach an entry; the others keep their places. */
    fun remove(order: List<PrimaryEntry>, entry: PrimaryEntry): List<PrimaryEntry> =
        order.filter { it != entry }

    fun serialize(order: List<PrimaryEntry>): String = order.joinToString(",") { token(it) }

    /** Parse a sidecar body; unknown tokens and duplicates drop out. */
    fun parse(text: String?): List<PrimaryEntry> {
        if (text.isNullOrBlank()) return emptyList()
        return text.split(",").mapNotNull { entryForToken(it) }.distinct()
    }

    /**
     * The send order for the primaries on disk: the recorded attach
     * order first (entries whose file is gone drop out), then any
     * present entry the sidecar never recorded (sidecar lost, UI state
     * rebuilt) — photos in index order, the screenshot last, matching
     * the old kind order — so a present file is never left behind.
     */
    fun inOrder(recorded: List<PrimaryEntry>, present: Collection<PrimaryEntry>): List<PrimaryEntry> {
        val presentSet = present.toSet()
        val head = recorded.filter { it in presentSet }.distinct()
        val tail = presentSet.filter { it !in head }.sortedWith(
            compareBy { entry -> if (entry is PrimaryEntry.Photo) entry.index else Int.MAX_VALUE },
        )
        return head + tail
    }

    /** Next photo index: one past the highest in use among [existingNames]
     * (the first photo's plain name counts as index 0), 0 when none.
     * Mirrors the reel rule: an index is never reused while its file
     * exists. */
    fun nextPhotoIndex(existingNames: List<String>, clipId: String): Int =
        (existingNames.mapNotNull { photoIndexOf(it, clipId) }.maxOrNull() ?: -1) + 1
}

internal fun primaryAttachmentFile(context: Context, clipId: String, entry: PrimaryEntry): File =
    File(ClipStore.pendingDir(context), PrimaryAttachments.fileName(clipId, entry))

internal fun photoAttachmentFile(context: Context, clipId: String, index: Int): File =
    primaryAttachmentFile(context, clipId, PrimaryEntry.Photo(index))

internal fun attachmentOrderFile(context: Context, clipId: String): File =
    File(ClipStore.pendingDir(context), PrimaryAttachments.orderFileName(clipId))

/** Every primary entry whose file is on disk for [clipId]: all camera
 * photos plus the screenshot when its file exists. */
internal fun presentPrimaryEntries(context: Context, clipId: String): List<PrimaryEntry> {
    val dir = ClipStore.pendingDir(context)
    val names = dir.listFiles()?.map { it.name } ?: return emptyList()
    val photos = names.mapNotNull { PrimaryAttachments.photoIndexOf(it, clipId) }
        .map { PrimaryEntry.Photo(it) }
    val screenshot = if (File(dir, PrimaryAttachments.screenshotFileName(clipId)).isFile) {
        listOf(PrimaryEntry.Screenshot)
    } else {
        emptyList()
    }
    return photos + screenshot
}

/** The file the next camera photo for [clipId] goes to: a fresh,
 * never-used index, so the new photo never overwrites an attached one. */
internal fun nextPhotoAttachmentFile(context: Context, clipId: String): File {
    val names = ClipStore.pendingDir(context).listFiles()?.map { it.name } ?: emptyList()
    return photoAttachmentFile(context, clipId, PrimaryAttachments.nextPhotoIndex(names, clipId))
}

/** The attached primaries in send order, from disk alone. */
internal fun readPrimaryOrder(context: Context, clipId: String): List<PrimaryEntry> {
    val recorded = try {
        PrimaryAttachments.parse(
            attachmentOrderFile(context, clipId).takeIf { it.isFile }?.readText(),
        )
    } catch (_: Exception) {
        emptyList()
    }
    return PrimaryAttachments.inOrder(recorded, presentPrimaryEntries(context, clipId))
}

/** Persist the attach order next to the files; an empty order
 * removes the sidecar. A failed write only degrades the order (see
 * [readPrimaryOrder]'s fallback), never the send. */
internal fun writePrimaryOrder(context: Context, clipId: String, order: List<PrimaryEntry>) {
    val file = attachmentOrderFile(context, clipId)
    try {
        if (order.isEmpty()) file.delete() else file.writeText(PrimaryAttachments.serialize(order))
    } catch (_: Exception) {
    }
}

internal fun primaryAttachmentFiles(context: Context, clipId: String): List<File> =
    readPrimaryOrder(context, clipId).map { primaryAttachmentFile(context, clipId, it) }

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

/** Every attachment file for a clip: the legacy single attachment
 * (pre-split clips) first, then the primaries in attach order, then
 * reel picks in pick order. */
internal fun allAttachmentFiles(context: Context, clipId: String): List<File> =
    listOf(attachmentFile(context, clipId)).filter { it.isFile } +
        primaryAttachmentFiles(context, clipId) +
        reelAttachmentFiles(context, clipId)

internal fun deleteAllAttachments(context: Context, clipId: String) {
    attachmentFile(context, clipId).delete()
    presentPrimaryEntries(context, clipId).forEach { primaryAttachmentFile(context, clipId, it).delete() }
    attachmentOrderFile(context, clipId).delete()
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
