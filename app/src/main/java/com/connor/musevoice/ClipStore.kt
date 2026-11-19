package com.connor.musevoice

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * On-disk queue of recorded clips waiting to upload. A clip lives in
 * filesDir/pending/<clipId>.ogg from the moment recording stops until
 * the upload worker confirms the server accepted it, so a clip survives
 * the app closing and long offline stretches. The same UUID names the
 * local file and the upload; the server dedupes on it.
 */
object ClipStore {
    fun pendingDir(context: Context): File =
        File(context.filesDir, "pending").apply { mkdirs() }

    fun newClipId(): String = UUID.randomUUID().toString()

    fun fileFor(context: Context, clipId: String): File =
        File(pendingDir(context), "$clipId.ogg")

    fun pendingClipIds(context: Context): List<String> =
        pendingDir(context).listFiles()
            ?.filter { it.isFile && it.extension == "ogg" }
            ?.map { it.nameWithoutExtension }
            ?: emptyList()
}
