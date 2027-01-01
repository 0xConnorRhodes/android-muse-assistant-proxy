package com.connor.musevoice

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * On-disk queue of recorded clips waiting to upload. A clip lives in
 * filesDir/pending/<clipId>.ogg or <clipId>.m4a (the container the device's
 * MediaRecorder actually muxed: OGG/Opus where supported, AAC in MPEG_4
 * where the OGG format is rejected, see MainActivity.startRecording) from
 * the moment recording stops until the upload worker confirms the server
 * accepted it, so a clip survives the app closing and long offline
 * stretches. The same UUID names the local file and the upload; the
 * server dedupes on it.
 */
object ClipStore {

    /** The containers a recorded clip may carry, by file extension. */
    val CLIP_EXTENSIONS = listOf("ogg", "m4a")

    fun pendingDir(context: Context): File =
        File(context.filesDir, "pending").apply { mkdirs() }

    fun newClipId(): String = UUID.randomUUID().toString()

    /** The file a NEW recording is written to, under the container that
     * recording was set up with. */
    fun fileFor(context: Context, clipId: String, extension: String): File =
        File(pendingDir(context), "$clipId.$extension")

    /** The recorded clip's file, whichever container recorded it; null
     * when nothing is on disk for the id (already uploaded and deleted). */
    fun fileFor(context: Context, clipId: String): File? =
        CLIP_EXTENSIONS.firstNotNullOfOrNull { ext ->
            File(pendingDir(context), "$clipId.$ext").takeIf { it.isFile }
        }

    fun recordedAtFile(context: Context, clipId: String): File =
        File(pendingDir(context), "$clipId.recorded_at")

    /**
     * Stamps the clip with the moment recording started (device wall
     * clock, epoch millis). Written once, at record time, and never
     * rewritten: every upload attempt — the first try and every
     * WorkManager retry — reads this same value back and sends it as
     * recorded_at_ms, so the server delivers clips in the order they
     * were recorded, not the order uploads happen to complete.
     */
    fun stampRecordedAt(context: Context, clipId: String, recordedAtMs: Long) {
        recordedAtFile(context, clipId).writeText(recordedAtMs.toString())
    }

    /** The stamp written at record time, or null for clips recorded
     * before stamps existed (their uploads omit the field and the
     * server falls back to arrival order). */
    fun recordedAtMs(context: Context, clipId: String): Long? =
        try {
            recordedAtFile(context, clipId)
                .takeIf { it.isFile }
                ?.readText()
                ?.trim()
                ?.toLongOrNull()
        } catch (e: Exception) {
            null
        }

    fun pendingClipIds(context: Context): List<String> =
        pendingDir(context).listFiles()
            ?.filter { it.isFile && it.extension in CLIP_EXTENSIONS }
            ?.map { it.nameWithoutExtension }
            ?: emptyList()
}
