package com.connor.musevoice

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Uploads one queued clip to POST /wear/voice on the middleware —
 * the same endpoint the watch app uses, same token. The clip id goes
 * up with the audio; the server dedupes on it, so a retry after an
 * ambiguous failure can never post the same message twice. When the
 * recording carries attachments (see Attachment.kt for the pending/
 * file layout, written while the clip was still being recorded), the
 * images ride the same multipart upload, so every retry still sends
 * them all.
 *
 * Every attempt also sends the clip's record-time stamp
 * (ClipStore.recordedAtMs, captured once when recording started) as
 * the recorded_at_ms form field; the server delivers clips in that
 * order, so a retry keeps the clip's original place in the sequence.
 *
 * Result policy: 2xx deletes the clip AND its attachment (done). 4xx
 * is permanent (bad token, oversized upload): fail without retrying.
 * 5xx and network errors retry with backoff, capped at [MAX_ATTEMPTS];
 * the network constraint means WorkManager only runs an attempt when a
 * network path exists.
 *
 * Failure UX (the one difference from the watch): every terminal
 * failure — a 4xx or the retry cap — posts exactly ONE notification
 * saying the voice message could not be sent. The clip and its
 * attachment stay on disk for diagnosis. Successful and merely-queued
 * sends are silent.
 */
class UploadWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val clipId = inputData.getString(KEY_CLIP_ID) ?: return Result.failure()
        val file = ClipStore.fileFor(applicationContext, clipId)
        if (!file.isFile) return Result.success() // already uploaded and deleted

        val code = try {
            postClip(applicationContext, clipId, file)
        } catch (e: Exception) {
            null
        }
        val decision = terminalResult(code, runAttemptCount + 1)
        when (decision) {
            Outcome.SUCCESS -> {
                file.delete()
                // Every attachment lived only until the send succeeded.
                deleteAllAttachments(applicationContext, clipId)
                ClipStore.recordedAtFile(applicationContext, clipId).delete()
            }
            Outcome.FAILED -> SendFailureNotifier.notifySendFailed(applicationContext)
            Outcome.RETRY -> Unit
        }
        return when (decision) {
            Outcome.SUCCESS -> Result.success()
            Outcome.FAILED -> Result.failure()
            Outcome.RETRY -> Result.retry()
        }
    }

    private fun postClip(context: Context, clipId: String, file: File): Int {
        val boundary = "musevoice-${System.currentTimeMillis()}"
        val url = URL("${BuildConfig.API_BASE_URL}/wear/voice")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("x-wear-token", BuildConfig.WEAR_VOICE_TOKEN)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        val images = allAttachmentFiles(context, clipId)
        // Read the stamp fresh on every attempt: it is the value
        // written once at record time, so a retry sends it verbatim.
        val recordedAtMs = ClipStore.recordedAtMs(context, clipId)
        conn.outputStream.use { out ->
            out.write(buildMultipartBody(boundary, clipId, file, images, recordedAtMs))
        }
        return conn.responseCode
    }

    companion object {
        const val KEY_CLIP_ID = "clip_id"
        const val TAG = "muse-voice-upload"

        /** Total attempts (first try + retries) before giving up. */
        const val MAX_ATTEMPTS = 6

        internal enum class Outcome { SUCCESS, FAILED, RETRY }

        /**
         * The one decision the worker makes, as a pure function so unit
         * tests can pin it: null (network/IO error) retries until the
         * cap; 2xx succeeds; 4xx fails outright; 5xx retries until the
         * cap; anything past the cap fails (and notifies).
         */
        internal fun terminalResult(code: Int?, attempt: Int): Outcome = when {
            code in 200..299 -> Outcome.SUCCESS
            code in 400..499 -> Outcome.FAILED
            attempt >= MAX_ATTEMPTS -> Outcome.FAILED
            else -> Outcome.RETRY
        }

        /**
         * The exact multipart body POSTed to /wear/voice: clip_id,
         * source=phone, the audio, and — when one exists — the
         * attachment image. Extracted as a pure function so tests can
         * pin the wire format the server and the watch share.
         */
        internal fun buildMultipartBody(
            boundary: String,
            clipId: String,
            audio: File,
            image: File?,
            recordedAtMs: Long? = null,
        ): ByteArray = buildMultipartBody(
            boundary, clipId, audio, listOfNotNull(image), recordedAtMs,
        )

        /**
         * Multi-image body: the first image rides the legacy "image"
         * part (the original server contract), every further image
         * rides its own "images" part, in list order (primary first,
         * then reel picks in pick order).
         */
        internal fun buildMultipartBody(
            boundary: String,
            clipId: String,
            audio: File,
            images: List<File>,
            recordedAtMs: Long? = null,
        ): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            fun line(s: String) = out.write("$s\r\n".toByteArray(Charsets.UTF_8))
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"clip_id\"")
            line("")
            line(clipId)
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"source\"")
            line("")
            line("phone")
            if (recordedAtMs != null) {
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"recorded_at_ms\"")
                line("")
                line(recordedAtMs.toString())
            }
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"file\"; filename=\"$clipId.ogg\"")
            line("Content-Type: audio/ogg")
            line("")
            audio.inputStream().use { it.copyTo(out) }
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            images.forEachIndexed { i, image ->
                val part = if (i == 0) "image" else "images"
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"" + part + "\"; filename=\"" + image.name + "\"")
                line("Content-Type: image/jpeg")
                line("")
                image.inputStream().use { it.copyTo(out) }
                out.write("\r\n".toByteArray(Charsets.UTF_8))
            }
            line("--$boundary--")
            return out.toByteArray()
        }

        fun enqueue(context: Context, clipId: String) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(constraints)
                .setInputData(Data.Builder().putString(KEY_CLIP_ID, clipId).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .addTag("$TAG-$clipId")
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
