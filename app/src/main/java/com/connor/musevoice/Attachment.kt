package com.connor.musevoice

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.graphics.Bitmap
import java.io.File

/**
 * Visual attachments on a voice note.
 *
 * Primary attachments: ONE camera photo and ONE screenshot can ride
 * the same clip (2026-12; before that the primary was one or the
 * other, never both). Each kind has its own file —
 * pending/<clipId>.photo.jpg and pending/<clipId>.shot.jpg — and a
 * sidecar (pending/<clipId>.attach_order, the recorded-at stamp's
 * pattern) records the order they were attached in, so the upload
 * sends them in that order even though the worker never sees the
 * recording UI's state. Clips recorded before the split carry the
 * single legacy file pending/<clipId>.jpg; it still uploads, ahead
 * of any kind-specific files.
 *
 * Reel attachments: any number of photos picked from the device photo
 * reel, IN ADDITION TO the primaries. Each pick is copied at pick time to
 * pending/<clipId>.reel-<index>.jpg (index assigned in pick order and
 * never reused within a clip, so removing one never renumbers the
 * others), so a later change to the reel cannot break a queued send.
 * The upload worker sends every one of these files with the clip.
 */
internal enum class AttachmentKind { PHOTO, SCREENSHOT }

internal fun attachmentFile(context: Context, clipId: String): File =
    File(ClipStore.pendingDir(context), "$clipId.jpg")

internal fun saveAttachmentBitmap(context: Context, clipId: String, kind: AttachmentKind, bitmap: Bitmap): Boolean =
    saveAttachmentBitmapTo(primaryAttachmentFile(context, clipId, kind), bitmap)

internal fun saveAttachmentBitmapTo(file: File, bitmap: Bitmap): Boolean {
    return try {
        file.parentFile?.mkdirs()
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
        true
    } catch (_: Exception) { file.delete(); false }
}

/** Pure naming and ordering logic for the two primary attachments. */
internal object PrimaryAttachments {
    fun fileName(clipId: String, kind: AttachmentKind): String = when (kind) {
        AttachmentKind.PHOTO -> "$clipId.photo.jpg"
        AttachmentKind.SCREENSHOT -> "$clipId.shot.jpg"
    }

    fun orderFileName(clipId: String): String = "$clipId.attach_order"

    /** The kind a file name holds for [clipId], or null: the legacy
     * single-attachment name and the reel names are not primaries. */
    fun kindOf(fileName: String, clipId: String): AttachmentKind? =
        AttachmentKind.entries.firstOrNull { fileName(clipId, it) == fileName }

    /** Attach a kind: appended, so the list stays in attach order.
     * Attaching a kind that is already attached is a no-op (its file
     * is simply rewritten). */
    fun add(order: List<AttachmentKind>, kind: AttachmentKind): List<AttachmentKind> =
        if (kind in order) order else order + kind

    /** Detach a kind; the other keeps its place. */
    fun remove(order: List<AttachmentKind>, kind: AttachmentKind): List<AttachmentKind> =
        order.filter { it != kind }

    fun serialize(order: List<AttachmentKind>): String = order.joinToString(",") { it.name }

    /** Parse a sidecar body; unknown tokens and duplicates drop out. */
    fun parse(text: String?): List<AttachmentKind> {
        if (text.isNullOrBlank()) return emptyList()
        return text.split(",").mapNotNull { token ->
            AttachmentKind.entries.firstOrNull { it.name.equals(token.trim(), ignoreCase = true) }
        }.distinct()
    }

    /**
     * The send order for the primaries on disk: the recorded attach
     * order first (kinds whose file is gone drop out), then any
     * present kind the sidecar never recorded (sidecar lost, UI state
     * rebuilt) in enum order, so a present file is never left behind.
     */
    fun inOrder(recorded: List<AttachmentKind>, present: Collection<AttachmentKind>): List<AttachmentKind> {
        val presentSet = present.toSet()
        val head = recorded.filter { it in presentSet }.distinct()
        val tail = AttachmentKind.entries.filter { it in presentSet && it !in head }
        return head + tail
    }
}

internal fun primaryAttachmentFile(context: Context, clipId: String, kind: AttachmentKind): File =
    File(ClipStore.pendingDir(context), PrimaryAttachments.fileName(clipId, kind))

internal fun attachmentOrderFile(context: Context, clipId: String): File =
    File(ClipStore.pendingDir(context), PrimaryAttachments.orderFileName(clipId))

/** The attached primaries in send order, from disk alone. */
internal fun readPrimaryOrder(context: Context, clipId: String): List<AttachmentKind> {
    val present = AttachmentKind.entries.filter {
        primaryAttachmentFile(context, clipId, it).isFile
    }
    val recorded = try {
        PrimaryAttachments.parse(
            attachmentOrderFile(context, clipId).takeIf { it.isFile }?.readText(),
        )
    } catch (_: Exception) {
        emptyList()
    }
    return PrimaryAttachments.inOrder(recorded, present)
}

/** Persist the attach order next to the files; an empty order
 * removes the sidecar. A failed write only degrades the order (see
 * [readPrimaryOrder]'s fallback), never the send. */
internal fun writePrimaryOrder(context: Context, clipId: String, order: List<AttachmentKind>) {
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
    AttachmentKind.entries.forEach { primaryAttachmentFile(context, clipId, it).delete() }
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
