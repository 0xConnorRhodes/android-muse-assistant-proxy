package com.connor.musevoice

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.connor.musevoice.remote.RemoteResults
import com.connor.musevoice.remote.SmsCommands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt
import java.io.File

/** Longest single recording; at the cap the clip auto-stops and sends. */
const val MAX_RECORD_MS = 600_000

/**
 * One MediaRecorder container/encoder combination a recording may use,
 * in the order startRecording tries them. OGG/Opus ships 32 kbps mono
 * 16 kHz as always; the AAC fallback takes 64 kbps (AAC at 16 kHz wants
 * more headroom than Opus for the same speech quality) and pins mono
 * explicitly.
 */
internal data class RecorderFormat(
    val outputFormat: Int,
    val audioEncoder: Int,
    val bitRate: Int,
    val audioChannels: Int?,
)

/** Recording screen background (the watch's red). */
internal val RecordingRed = Color(0xFF8E1F1F)

/** Recording screen background while paused: the red goes to gray. */
internal val RecordingPausedGray = Color(0xFF616161)

/** Level-meter bar count and shape. */
internal const val METER_BARS = 28
internal const val AMP_MAX = 32767

/** Where the first-launch permission flag lives. */
private const val PREFS = "muse_voice"
private const val PREF_ASKED_ATTACHMENT_PERMS = "attachment_perms_asked"

internal sealed interface UiState {
    data object NeedPermission : UiState
    data object Denied : UiState
    data object Recording : UiState
    data class Error(val message: String) : UiState
}

/**
 * The state the very first frame renders. When the mic permission is
 * already granted the first frame must be the recording screen: the
 * permission check is a synchronous package-manager lookup, so there
 * is no reason to paint "Mic permission" while an effect decides.
 * Seeding NeedPermission and correcting it from a LaunchedEffect put
 * the gray permission screen on every launch for as long as the first
 * effect took to run (the watch app's v5 lesson).
 *
 * On the first launch after the attachment update (no prefs flag yet)
 * the first frame is still the recording screen when the mic is in
 * hand; the camera/notification asks then ride over it and recording
 * starts as soon as they are answered. Later launches never ask.
 */
internal fun initialUiState(permissionGranted: Boolean): UiState =
    if (permissionGranted) UiState.Recording else UiState.NeedPermission

/** Runtime permission that covers the whole photo reel on this SDK. */
internal fun mediaImagesPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

/**
 * Content Uri of the most recently ADDED image in MediaStore — the
 * photo the reel picker shows in its first cell — or null when the
 * camera roll is empty (or the store cannot be queried). DATE_ADDED
 * is second-granular, so images added within the same second (an adb
 * seed push, a camera burst) tie on it; the _ID DESC tiebreak keeps
 * the later insert first, which is what the picker shows.
 */
internal fun latestRollImageUri(context: Context): Uri? =
    context.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.Images.Media._ID),
        null, null,
        "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC",
    )?.use(::latestImageUriFromCursor)

/** First row of a newest-first image cursor as its content Uri; null
 * when the cursor is empty (no photos on the roll). */
internal fun latestImageUriFromCursor(cursor: Cursor): Uri? {
    if (!cursor.moveToFirst()) return null
    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
    return ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
}

/** Elapsed time as m:ss (e.g. "0:42"). */
internal fun formatElapsed(ms: Long): String {
    val totalSec = ms / 1000
    return "%d:%02d".format(totalSec / 60, totalSec % 60)
}

/** Mic amplitude (0..32767) to a 0..1 meter level with an sqrt curve. */
internal fun meterLevel(amplitude: Int): Float {
    val norm = amplitude.coerceIn(0, AMP_MAX).toFloat() / AMP_MAX
    return (sqrt(norm) * 1.1f).coerceIn(0f, 1f)
}

/**
 * Audio focus for recording, the standard way (mirrors Float Dictate):
 * AUDIOFOCUS_GAIN_TRANSIENT — transient, non-ducking, so whatever is
 * playing PAUSES while Muse Assistant Proxy records and RESUMES when recording
 * ends, on every end path. The request is stateless: requesting while
 * already holding is granted again, abandoning twice is harmless, so
 * the end paths can call abandon unconditionally and nothing can leak
 * focus.
 */
internal object RecordFocus {
    private const val TAG = "MuseVoiceFocus"

    private val listener = AudioManager.OnAudioFocusChangeListener { }

    @Volatile
    private var cachedRequest: AudioFocusRequest? = null

    // Lint cannot follow SDK_INT guards across function boundaries, so
    // the API 26+ request builder is annotated at its declaration and
    // only called from inside the guards in request()/abandon().
    @RequiresApi(Build.VERSION_CODES.O)
    internal fun request26(): AudioFocusRequest {
        cachedRequest?.let { return it }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(listener)
            .build()
        cachedRequest = request
        return request
    }

    fun request(context: Context): Boolean {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val granted =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.requestAudioFocus(request26()) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    listener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        Log.i(TAG, "audio focus request granted=$granted")
        return granted
    }

    fun abandon(context: Context) {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.abandonAudioFocusRequest(request26())
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(listener)
        }
        Log.i(TAG, "audio focus abandoned")
    }
}

/**
 * One job: record a voice message and hand it to the upload queue —
 * the phone equivalent of the watch app. Launching (launcher tap, or
 * the system assist trigger once Connor selects this app as the
 * default digital assistant) starts recording as soon as the mic
 * permission is in hand; tapping anywhere stops, queues the upload,
 * and immediately finishes so the app Connor came from is back. The
 * back gesture discards: recorder stopped, clip file deleted, nothing
 * enqueued. The queue runs on with no UI: WorkManager owns the clip
 * from the moment it is enqueued.
 *
 * Attachments (the 2026-11 photo/screenshot update, extended
 * 2026-12): rear-camera photos from the full-screen viewfinder (any
 * number) AND a screenshot of the page Connor was on can ride the
 * same recording, in attach order, plus any number of reel picks. The
 * queue carries the images with the audio; see UploadWorker and
 * ScreenshotCapture for the screenshot sources (session-start
 * screenshot first, accessibility fallback second, no consent UI).
 */
class MainActivity : ComponentActivity() {

    private var recorder: MediaRecorder? = null
    private var currentClipId: String? = null
    private var currentFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The screen must not sleep mid-recording.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Every screen in this app is dark (recording red or dark gray),
        // so the system bars always draw white icons over the app's own
        // background (edge-to-edge is enforced on targetSdk 35; without
        // this the icons can land white-on-white in light themes).
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        // Ship any SMS result docs queued while offline and expire any
        // due pending confirmation sends (cheap, idempotent sweeps on
        // every app open).
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { RemoteResults.flushPending(applicationContext) }
            // Re-enqueue any voice clips still waiting to upload: a
            // clip recorded before the voice server was configured has
            // only this sweep to send it. The server dedupes on the
            // clip id, so re-enqueueing a queued clip is harmless.
            runCatching {
                ClipStore.pendingClipIds(applicationContext).forEach { clipId ->
                    UploadWorker.enqueue(applicationContext, clipId)
                }
            }
            runCatching { SmsCommands.sweepExpired(applicationContext) }
        }
        setContent { MuseVoiceScreen(activity = this) }
    }

    override fun onDestroy() {
        recorder?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        recorder = null
        // Catch-all: if anything tears the activity down mid-recording,
        // the focus goes back so paused media resumes.
        RecordFocus.abandon(this)
        // The held session-start screenshot belongs to this recording:
        // when the activity is finishing for real, drop it so it can
        // never attach to a later voice note. A recreation (fold /
        // unfold) keeps it — the recording continues across postures.
        if (isFinishing) StartScreenshot.clear()
        super.onDestroy()
    }

    /**
     * Starts the recorder; returns the clip id when it is actually
     * running (the attachment, if any, is keyed to it), null otherwise.
     */
    fun startRecording(onError: (String) -> Unit): String? {
        val clipId = ClipStore.newClipId()
        // The clip's record-time stamp: captured once, at the moment
        // recording starts, persisted with the clip, and sent on every
        // upload attempt so the server can deliver in record order.
        var recordedAtMs = 0L
        var running: MediaRecorder? = null
        var recordedFile: File? = null
        var failure: Exception? = null
        // OGG/Opus first (the container the phone and the watch send);
        // some OEM Android 7 media frameworks reject the OGG output
        // format outright (the tablet: "Invalid output format" from
        // setOutputFormat), so fall back to AAC in MPEG_4 (.m4a), which
        // every API 24+ encoder supports and the transcription endpoint
        // accepts by its file extension. The fallback reuses the same
        // recorder flow; nothing is relaxed about the encoding.
        val formats = listOf(
            "ogg" to RecorderFormat(
                MediaRecorder.OutputFormat.OGG, MediaRecorder.AudioEncoder.OPUS,
                32_000, null,
            ),
            "m4a" to RecorderFormat(
                MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.AudioEncoder.AAC,
                64_000, 1,
            ),
        )
        for ((extension, format) in formats) {
            val file = ClipStore.fileFor(this, clipId, extension)
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            try {
                rec.setAudioSource(MediaRecorder.AudioSource.MIC)
                rec.setOutputFormat(format.outputFormat)
                rec.setAudioEncoder(format.audioEncoder)
                rec.setAudioEncodingBitRate(format.bitRate)
                rec.setAudioSamplingRate(16_000)
                if (format.audioChannels != null) rec.setAudioChannels(format.audioChannels)
                rec.setMaxDuration(MAX_RECORD_MS)
                rec.setOutputFile(file.absolutePath)
                rec.prepare()
                // Take audio focus so playing media pauses while recording
                // (Float Dictate's pattern); if the start fails below, the
                // catch gives it straight back.
                RecordFocus.request(this)
                recordedAtMs = System.currentTimeMillis()
                rec.start()
                running = rec
                recordedFile = file
                break
            } catch (e: Exception) {
                rec.release()
                file.delete()
                RecordFocus.abandon(this)
                failure = e
            }
        }
        if (running == null || recordedFile == null) {
            Log.e("MuseVoice", "startRecordingFailed", failure)
            onError("Could not start recording")
            return null
        }
        recorder = running
        currentClipId = clipId
        currentFile = recordedFile
        ClipStore.stampRecordedAt(this, clipId, recordedAtMs)
        // Ready cue: the recorder is actually running, so Connor can
        // start dictating without looking. This is the one place
        // recording starts, so every entry point gets the cue: the
        // launcher tap and the assist-gesture launch (the session
        // starts this activity) alike.
        Haptics.recordingStarted(this)
        return clipId
    }

    /**
     * Stops the recorder and queues the clip for upload. The enqueue
     * completes before this returns, so the caller can finish the
     * activity right away and leave the upload to WorkManager. Any
     * attachment stays on disk: the queue carries it with the clip and
     * deletes both only when the server accepts.
     */
    fun stopAndSend() {
        val rec = recorder ?: return
        recorder = null
        val clipId = currentClipId
        val file = currentFile
        currentClipId = null
        currentFile = null
        // Recording is over (tap to send, or the 10-minute cap): give
        // the focus straight back so paused media resumes.
        RecordFocus.abandon(this)
        try {
            rec.stop()
        } catch (e: Exception) {
            // Too short to be a valid clip; drop it.
            file?.delete()
            clipId?.let {
                deleteAllAttachments(this, it)
                ClipStore.recordedAtFile(this, it).delete()
            }
            rec.release()
            throw e
        }
        rec.release()
        if (clipId != null && file != null && file.length() > 0) {
            UploadWorker.enqueue(this, clipId)
        }
    }

    /**
     * Stops the recorder and deletes the clip (and any attachment)
     * WITHOUT queueing an upload. This is the back-gesture path: a
     * discarded recording must never be sent.
     */
    fun discardRecording() {
        val rec = recorder ?: return
        recorder = null
        val clipId = currentClipId
        val file = currentFile
        currentClipId = null
        currentFile = null
        RecordFocus.abandon(this)
        try {
            rec.stop()
        } catch (_: Exception) {
            // A clip too short to stop cleanly is deleted anyway.
        }
        rec.release()
        file?.delete()
        clipId?.let {
            deleteAllAttachments(this, it)
            ClipStore.recordedAtFile(this, it).delete()
        }
        Log.i("MuseVoice", "recordingDiscarded: clip file deleted, upload not enqueued")
    }

    fun setMaxDurationListener(listener: () -> Unit) {
        recorder?.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                listener()
            }
        }
    }

    /**
     * Pauses the recorder for real: capture stops and the paused span
     * never reaches the clip (MediaRecorder.pause; minSdk 30 is well
     * past its API 24 floor). Audio focus stays held: the recording
     * session continues, so whatever was playing stays paused and the
     * resume is instant. Returns false when there is no live recorder
     * to pause, or the recorder refused.
     */
    fun pauseRecording(): Boolean {
        val rec = recorder ?: return false
        return try {
            rec.pause()
            Log.i("MuseVoice", "recordingPaused")
            true
        } catch (e: Exception) {
            Log.i("MuseVoice", "pauseFailed: $e")
            false
        }
    }

    /** Resumes a paused recorder; the clip continues seamlessly. */
    fun resumeRecording(): Boolean {
        val rec = recorder ?: return false
        return try {
            rec.resume()
            Log.i("MuseVoice", "recordingResumed")
            true
        } catch (e: Exception) {
            Log.i("MuseVoice", "resumeFailed: $e")
            false
        }
    }

    /** Max amplitude since the previous call, for the level meter. */
    fun lastAmplitude(): Int = try {
        recorder?.maxAmplitude ?: 0
    } catch (_: IllegalStateException) {
        0
    }
}

@Composable
private fun MuseVoiceScreen(activity: MainActivity) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    // Read the permission synchronously so the first frame is already
    // the right screen (see initialUiState). checkSelfPermission is a
    // local lookup, cheap enough to run during the first composition.
    val permissionGranted = remember {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
    var state by remember { mutableStateOf(initialUiState(permissionGranted)) }
    var started by remember { mutableStateOf(false) }
    // True once the recorder is actually running. The first frame can
    // already show Recording (permission pre-granted) a moment before
    // the recorder starts; this keeps a tap landing in that gap from
    // finishing the activity with nothing recorded.
    var recorderLive by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableLongStateOf(0L) }
    // Rolling window of meter levels, newest last.
    var levels by remember { mutableStateOf(List(METER_BARS) { 0f }) }
    val currentState by rememberUpdatedState(state)
    val currentRecorderLive by rememberUpdatedState(recorderLive)
    // The pause-aware clock: elapsedMs is read off it on every tick,
    // so a pause freezes the on-screen timer exactly where it stopped,
    // and the timer counts only the spans the recorder captured.
    val recordTimer = remember { RecordTimer() }
    var paused by remember { mutableStateOf(false) }
    val currentPaused by rememberUpdatedState(paused)

    // --- attachment state ------------------------------------------------
    // The clip id the attachment is keyed to (null until recording runs).
    var clipId by remember { mutableStateOf<String?>(null) }
    // Primary attachments in attach order: any number of camera
    // photos and one screenshot can ride the note.
    var primaries by remember { mutableStateOf<List<PrimaryEntry>>(emptyList()) }
    // The file the open viewfinder writes: the next photo's file,
    // chosen when the Photo button is tapped (a fresh index, so the
    // new photo never overwrites an attached one).
    var cameraTarget by remember { mutableStateOf<File?>(null) }
    // Reel picks, in pick order; extra attachments on top of the primary.
    var reelFiles by remember { mutableStateOf<List<File>>(emptyList()) }
    // File the annotation editor is open on (primary or one reel pick).
    var annotateTarget by remember { mutableStateOf<File?>(null) }
    var cameraActive by remember { mutableStateOf(false) }
    var annotateActive by remember { mutableStateOf(false) }
    var thumbVersion by remember { mutableStateOf(0) }
    // While true the app draws NOTHING: the translucent window lets the
    // accessibility fallback capture the app underneath, not us.
    var captureHiding by remember { mutableStateOf(false) }
    // The "Screenshot blocked" / "Camera blocked" pill; fades on its own.
    var blockedNotice by remember { mutableStateOf<String?>(null) }
    // Each attached primary's file, in attach order (thumbnail bars).
    val primaryThumbs: List<Pair<PrimaryEntry, File>> =
        primaries.mapNotNull { entry ->
            clipId?.let { entry to primaryAttachmentFile(appContext, it, entry) }
        }

    // --- first-launch permission flow ------------------------------------
    // Set while the up-front asks are outstanding: recording starts only
    // after they are answered (with no extra tap).
    var waitingToBegin by remember { mutableStateOf(false) }

    fun showBlocked(message: String) {
        blockedNotice = message
    }

    fun finishRecording(fromTap: Boolean) {
        // Stopped cue (tap only): vibrate first, so the feedback says
        // the tap registered even if the clip then turns out too
        // short to send. The 10-minute cap reaches this through the
        // same function but is not a tap, so it does not fire it.
        if (fromTap) {
            Haptics.recordingStopped(context)
        }
        // Stop and send: hand the clip to the upload queue, then close
        // immediately so the previous app is back while the upload
        // runs in the background. A clip too short to encode drops
        // silently; the queue owns whatever did enqueue.
        try {
            activity.stopAndSend()
        } catch (_: Exception) {
        }
        activity.finish()
    }

    fun beginRecording() {
        elapsedMs = 0
        recordTimer.start(SystemClock.uptimeMillis())
        paused = false
        levels = List(METER_BARS) { 0f }
        clipId = activity.startRecording { msg -> state = UiState.Error(msg) }
        // Only a live recorder turns the screen into the recording
        // state: the onError callback has already set Error when the
        // start failed, and overwriting it here would sit forever on a
        // frozen Recording screen (the v58 tablet bug).
        recorderLive = clipId != null
        if (clipId != null) state = UiState.Recording
        activity.setMaxDurationListener {
            // Cap reached: send what we have, without the tap cue.
            finishRecording(fromTap = false)
        }
    }

    /**
     * The two-finger tap: pause, or resume when already paused. The
     * recorder pauses for real and the RecordTimer freezes with it,
     * so the on-screen clock and the clip agree. The state flips
     * only when the recorder accepted the call; a refused pause
     * leaves everything running.
     */
    fun togglePause() {
        if (!currentRecorderLive) return
        val now = SystemClock.uptimeMillis()
        if (currentPaused) {
            if (activity.resumeRecording()) {
                recordTimer.resume(now)
                paused = false
                Haptics.recordingResumed(context)
            }
        } else {
            if (activity.pauseRecording()) {
                recordTimer.pause(now)
                paused = true
                Haptics.recordingPaused(context)
            }
        }
    }

    fun discardAndFinish() {
        if (currentState is UiState.Recording && currentRecorderLive) {
            activity.discardRecording()
        }
        activity.finish()
    }

    /**
     * Attaches a captured screenshot bitmap to the current clip, or
     * shows the blocked pill when the capture is a FLAG_SECURE black
     * frame (or cannot be saved). Shared by both screenshot sources.
     */
    fun attachScreenshotBitmap(rawBitmap: android.graphics.Bitmap, id: String) {
        val bitmap = ScreenshotPixels.downscaleToMaxSide(rawBitmap)
        if (ScreenshotPixels.isBlockedCapture(bitmap)) {
            Log.i("MuseVoice", "screenshotBlocked: capture empty or uniform")
            showBlocked("Screenshot blocked")
        } else if (saveAttachmentBitmap(appContext, id, PrimaryEntry.Screenshot, bitmap)) {
            primaries = PrimaryAttachments.addScreenshot(primaries)
            writePrimaryOrder(appContext, id, primaries)
            Haptics.attachTick(context)
            // A screenshot opens its annotation editor at once; the
            // thumbnail tap stays available for re-editing later.
            annotateTarget = primaryAttachmentFile(appContext, id, PrimaryEntry.Screenshot)
            annotateActive = true
        } else {
            Log.i("MuseVoice", "screenshotSaveFailed")
            showBlocked("Screenshot blocked")
        }
    }

    /**
     * The Screenshot button: ONE tap, no dialogs, ever (v7). The
     * session-start screenshot the system handed the assistant session
     * is the page Connor was on before he opened the assistant, so it
     * attaches as-is. Only when no start screenshot was delivered does
     * the accessibility fallback run: hide for a beat, capture the
     * page underneath, return. With neither available the page is
     * treated as blocked: the pill shows and recording continues.
     */
    fun onScreenshotTap() {
        if (!currentRecorderLive) return
        val id = clipId ?: return
        when (ScreenshotChooser.route(StartScreenshot.has(), A11yScreenshot.isEnabled())) {
            ScreenshotRoute.START_SCREENSHOT -> {
                val bitmap = StartScreenshot.take()
                if (bitmap == null) {
                    Log.i("MuseVoice", "screenshotBlocked: start screenshot vanished")
                    showBlocked("Screenshot blocked")
                } else {
                    Log.i("MuseVoice", "screenshotAttached: session-start screenshot")
                    attachScreenshotBitmap(bitmap, id)
                }
            }
            ScreenshotRoute.ACCESSIBILITY -> {
                captureHiding = true
                scope.launch {
                    // Let the empty composition paint and the display
                    // composite, so the capture sees the app underneath.
                    delay(350)
                    // Capture from a display that is ON: on the
                    // foldable, the default display is the inner
                    // screen, which is off (and captures black) while
                    // folded — the page is on the cover then. And a
                    // capture that lands before the compositor has
                    // presented the hidden window still shows our own
                    // window (uniform red, which reads as blocked),
                    // while an accessibility rebind can drop a capture
                    // outright. So try each live display, twice each,
                    // before believing a blocked result: a genuinely
                    // secure page stays blocked on every attempt, so
                    // the pill is only delayed a second or two there.
                    val displayIds = A11yScreenshot.captureDisplayIds(appContext)
                    Log.i("MuseVoice", "a11yCaptureDisplays: $displayIds")
                    var bitmap: android.graphics.Bitmap? = null
                    var usedDisplay = -1
                    outer@ for (displayId in displayIds) {
                        for (attempt in 0 until 2) {
                            val shot = A11yScreenshot.capture(displayId)
                            Log.i(
                                "MuseVoice",
                                "a11yCaptureTry display=$displayId attempt=$attempt" +
                                    " result=${shot?.let { "${it.width}x${it.height}" } ?: "null"}" +
                                    " error=${A11yScreenshot.lastErrorCode}" +
                                    " blocked=${shot?.let { ScreenshotPixels.isBlockedCapture(it) }}",
                            )
                            if (shot != null && !ScreenshotPixels.isBlockedCapture(shot)) {
                                bitmap = shot
                                usedDisplay = displayId
                                break@outer
                            }
                            if (bitmap == null) bitmap = shot
                            delay(450)
                        }
                    }
                    captureHiding = false
                    if (bitmap == null) {
                        Log.i(
                            "MuseVoice",
                            "screenshotBlocked: a11y capture failed" +
                                " error=${A11yScreenshot.lastErrorCode}",
                        )
                        showBlocked("Screenshot blocked")
                    } else {
                        if (usedDisplay >= 0) {
                            Log.i(
                                "MuseVoice",
                                "screenshotAttached: accessibility capture display=$usedDisplay",
                            )
                        }
                        attachScreenshotBitmap(bitmap, id)
                    }
                }
            }
            ScreenshotRoute.BLOCKED -> {
                Log.i("MuseVoice", "screenshotBlocked: no start screenshot, a11y service off")
                showBlocked("Screenshot blocked")
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        // POST_NOTIFICATIONS rides along on first open (one dialog) so
        // the failed-send notification can post; CAMERA rides along on
        // the first launch after the attachment update. Only the mic
        // gates the flow: when RECORD_AUDIO was not part of this ask
        // (it was already granted), its absence from the result map is
        // not a denial.
        val micOk = grants[Manifest.permission.RECORD_AUDIO]
            ?: (ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED)
        waitingToBegin = false
        if (micOk) {
            beginRecording()
        } else {
            state = UiState.Denied
        }
    }

    // --- reel picker -------------------------------------------------------
    val reelPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(10)
    ) { uris: List<Uri> ->
        val id = clipId
        if (uris.isEmpty() || id == null) return@rememberLauncherForActivityResult
        scope.launch {
            val added = withContext(Dispatchers.IO) {
                uris.count { uri ->
                    importReelImage(appContext, uri, nextReelAttachmentFile(appContext, id))
                }
            }
            if (added > 0) {
                reelFiles = reelAttachmentFiles(appContext, id)
                thumbVersion++
                Haptics.attachTick(context)
                Log.i("MuseVoice", "reelAttached: $added photo(s)")
            }
        }
    }
    val reelPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            reelPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            Log.i("MuseVoice", "reelBlocked: media permission not granted")
            showBlocked("Photos blocked")
        }
    }
    fun onReelTap() {
        if (!currentRecorderLive) return
        val granted = ContextCompat.checkSelfPermission(context, mediaImagesPermission()) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            reelPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            reelPermissionLauncher.launch(mediaImagesPermission())
        }
    }

    // --- latest camera-roll photo -----------------------------------------
    // One tap attaches the most recent image in MediaStore, no picker.
    // It flows through the SAME reel-import path as a picker pick: one
    // more extra attachment (clipId.reel-<index>.jpg), the same haptic
    // tick and thumbnail refresh.
    fun attachLatestRollPhoto() {
        val id = clipId ?: return
        scope.launch {
            val uri = withContext(Dispatchers.IO) { latestRollImageUri(appContext) }
            if (uri == null) {
                Log.i("MuseVoice", "latestPhotoBlocked: camera roll empty")
                showBlocked("No photos")
                return@launch
            }
            val added = withContext(Dispatchers.IO) {
                importReelImage(appContext, uri, nextReelAttachmentFile(appContext, id))
            }
            if (added) {
                reelFiles = reelAttachmentFiles(appContext, id)
                thumbVersion++
                Haptics.attachTick(context)
                Log.i("MuseVoice", "latestPhotoAttached: $uri")
            } else {
                Log.i("MuseVoice", "latestPhotoFailed: import of $uri failed")
            }
        }
    }
    val latestPhotoPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            // Grant answers straight into the attach; the picker never opens.
            attachLatestRollPhoto()
        } else {
            Log.i("MuseVoice", "latestPhotoBlocked: media permission not granted")
            showBlocked("Photos blocked")
        }
    }
    fun onLatestPhotoTap() {
        if (!currentRecorderLive) return
        val granted = ContextCompat.checkSelfPermission(context, mediaImagesPermission()) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            attachLatestRollPhoto()
        } else {
            latestPhotoPermissionLauncher.launch(mediaImagesPermission())
        }
    }

    fun onPhotoTap() {
        val cameraGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (cameraGranted) {
            cameraTarget = clipId?.let { nextPhotoAttachmentFile(appContext, it) }
            cameraActive = true
        } else {
            Log.i("MuseVoice", "photoBlocked: CAMERA not granted")
            showBlocked("Camera blocked")
        }
    }

    LaunchedEffect(Unit) {
        if (started) return@LaunchedEffect
        started = true
        val firstLaunch = !prefs.getBoolean(PREF_ASKED_ATTACHMENT_PERMS, false)
        val cameraGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (firstLaunch) {
            // One-time ask, BEFORE recording starts: camera and
            // notifications (plus the mic if it is missing). There is
            // NO screen-capture ask at any point (v7): the screenshot
            // comes from the assistant session's start screenshot or
            // the accessibility fallback, neither of which has a
            // consent dialog. After Connor answers, recording starts
            // with no extra tap.
            prefs.edit().putBoolean(PREF_ASKED_ATTACHMENT_PERMS, true).apply()
            val notificationsGranted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            val mediaGranted = ContextCompat.checkSelfPermission(
                context, mediaImagesPermission()
            ) == PackageManager.PERMISSION_GRANTED
            val toRequest = buildList {
                if (!permissionGranted) add(Manifest.permission.RECORD_AUDIO)
                if (!cameraGranted) add(Manifest.permission.CAMERA)
                if (!notificationsGranted) add(Manifest.permission.POST_NOTIFICATIONS)
                if (!mediaGranted) add(mediaImagesPermission())
            }.toTypedArray()
            if (toRequest.isEmpty()) {
                beginRecording()
            } else {
                waitingToBegin = true
                permissionLauncher.launch(toRequest)
            }
        } else if (permissionGranted) {
            beginRecording()
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            )
        }
    }

    // Elapsed timer while recording: read off the RecordTimer,
    // which counts only unpaused spans, so the display freezes for
    // the length of a pause and resumes where it left off.
    LaunchedEffect(recorderLive) {
        if (recorderLive) {
            while (true) {
                delay(200)
                elapsedMs = recordTimer.elapsedMs(SystemClock.uptimeMillis())
                if (currentState !is UiState.Recording) break
            }
        }
    }

    // Level meter: poll the recorder amplitude ~10x/s and shift the
    // rolling window. While paused the waveform is hidden and the
    // window freezes with the timer: nothing is sampled off a paused
    // recorder, so the pre-pause shape is still there on resume.
    LaunchedEffect(recorderLive) {
        if (recorderLive) {
            while (currentState is UiState.Recording) {
                if (waveformVisible(currentPaused)) {
                    val level = meterLevel(activity.lastAmplitude())
                    levels = levels.drop(1) + level
                }
                delay(100)
            }
        }
    }

    // The blocked pill fades on its own; no tap to dismiss.
    LaunchedEffect(blockedNotice) {
        if (blockedNotice != null) {
            delay(2600)
            blockedNotice = null
        }
    }

    // Back gesture: in the camera viewfinder it returns to the
    // recording screen (the recording is NOT cancelled, no photo);
    // on the recording screen it discards the recording AND any
    // attachment and sends nothing. While the annotation editor is
    // open this handler is disabled: the editor's own BackHandler is
    // the only one live, so the first Back closes just the editor
    // (saving any strokes) and the recording keeps running.
    BackHandler(enabled = !annotateActive) {
        if (cameraActive) {
            cameraActive = false
            cameraTarget = null
            return@BackHandler
        }
        if (currentState is UiState.Recording && currentRecorderLive) {
            activity.discardRecording()
        }
        activity.finish()
    }

    Box(Modifier.fillMaxSize()) {
        when {
            // Accessibility screenshot in flight: draw nothing, so the
            // capture sees the app underneath. Recording keeps running.
            captureHiding -> Box(Modifier.fillMaxSize())
            annotateActive && clipId != null -> AnnotationEditorScreen(
                file = annotateTarget ?: primaryAttachmentFile(appContext, clipId!!, PrimaryEntry.Screenshot),
                onDone = {
                    annotateActive = false
                    annotateTarget = null
                    thumbVersion++
                },
                onFailed = { showBlocked("Screenshot blocked") },
            )
            cameraActive && clipId != null && cameraTarget != null -> CameraCaptureScreen(
                elapsedMs = elapsedMs,
                outputFile = cameraTarget!!,
                onPhotoTaken = {
                    cameraActive = false
                    val takenIndex =
                        PrimaryAttachments.photoIndexOf(cameraTarget!!.name, clipId!!)
                    cameraTarget = null
                    if (takenIndex != null) {
                        primaries = PrimaryAttachments.addPhoto(primaries, takenIndex)
                        writePrimaryOrder(appContext, clipId!!, primaries)
                    }
                    Haptics.attachTick(context)
                },
                onCaptureFailed = {
                    // Stay in the viewfinder so the next tap can retry;
                    // the recording was never touched.
                    showBlocked("Camera blocked")
                },
            )
            else -> when (val s = state) {
                UiState.Recording -> RecordingScreen(
                    elapsedMs = elapsedMs,
                    paused = paused,
                    levels = levels,
                    primaries = primaries,
                    primaryThumbs = primaryThumbs,
                    onTap = {
                        if (currentRecorderLive) finishRecording(fromTap = true)
                    },
                    onTwoFingerTap = { togglePause() },
                    onPhoto = { onPhotoTap() },
                    onScreenshot = { onScreenshotTap() },
                    onDeletePrimary = { entry ->
                        clipId?.let { id ->
                            primaryAttachmentFile(appContext, id, entry).delete()
                            primaries = PrimaryAttachments.remove(primaries, entry)
                            writePrimaryOrder(appContext, id, primaries)
                        }
                    },
                    reelFiles = reelFiles,
                    onReel = { onReelTap() },
                    onLatestPhoto = { onLatestPhotoTap() },
                    onDeleteReel = { f ->
                        f.delete()
                        clipId?.let { reelFiles = reelAttachmentFiles(appContext, it) }
                        thumbVersion++
                    },
                    onAnnotatePrimary = { entry ->
                        annotateTarget = clipId?.let {
                            primaryAttachmentFile(appContext, it, entry)
                        }
                        annotateActive = true
                    },
                    onAnnotateFile = { f -> annotateTarget = f; annotateActive = true },
                    thumbVersion = thumbVersion,
                )
                UiState.NeedPermission -> MessageScreen(
                    headline = "Mic permission",
                    subline = "Allow the microphone to record voice messages.",
                )
                UiState.Denied -> MessageScreen(
                    headline = "Permission denied",
                    subline = "Grant the microphone permission in Settings, then open Muse Assistant Proxy again.",
                )
                is UiState.Error -> MessageScreen(headline = "Problem", subline = s.message)
            }
        }
        BlockedNotice(blockedNotice, Modifier.align(Alignment.Center))
    }
}

@Composable
private fun RecordingScreen(
    elapsedMs: Long,
    paused: Boolean,
    levels: List<Float>,
    primaries: List<PrimaryEntry>,
    primaryThumbs: List<Pair<PrimaryEntry, File>>,
    onTap: () -> Unit,
    onTwoFingerTap: () -> Unit,
    onPhoto: () -> Unit,
    onScreenshot: () -> Unit,
    onDeletePrimary: (PrimaryEntry) -> Unit,
    onAnnotatePrimary: (PrimaryEntry) -> Unit = {},
    reelFiles: List<File> = emptyList(),
    onReel: () -> Unit = {},
    onLatestPhoto: () -> Unit = {},
    onDeleteReel: (File) -> Unit = {},
    onAnnotateFile: (File) -> Unit = {},
    thumbVersion: Int = 0,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (paused) RecordingPausedGray else RecordingRed)
            .pointerInput(Unit) {
                // One detector for both taps on the empty screen: a
                // one-finger tap stops and sends (unchanged), a
                // two-finger tap toggles the pause. A press a child
                // control already consumed (the button stack, the
                // attachment bar) or one the system cancelled is
                // spoiled and fires neither, as the old
                // detectTapGestures(onTap) behaved.
                awaitPointerEventScope {
                    while (true) {
                        var event = awaitPointerEvent()
                        while (event.changes.none { it.changedToDown() }) {
                            event = awaitPointerEvent()
                        }
                        val slop = viewConfiguration.touchSlop
                        val origins = mutableMapOf<PointerId, Offset>()
                        var maxPointers = 0
                        var moved = false
                        var spoiled = false
                        var startMs = Long.MAX_VALUE
                        var endMs = 0L
                        fun consider(e: PointerEvent) {
                            maxPointers = maxOf(
                                maxPointers,
                                e.changes.count { it.pressed },
                            )
                            for (c in e.changes) {
                                if (c.isConsumed) spoiled = true
                                if (!c.pressed && c.previousPressed &&
                                    !c.changedToUp()
                                ) {
                                    // A system cancel, not a lift.
                                    spoiled = true
                                }
                                startMs = minOf(startMs, c.uptimeMillis)
                                endMs = maxOf(endMs, c.uptimeMillis)
                                val origin = origins.getOrPut(c.id) { c.position }
                                if ((c.position - origin).getDistance() > slop) {
                                    moved = true
                                }
                            }
                        }
                        consider(event)
                        while (event.changes.any { it.pressed }) {
                            event = awaitPointerEvent()
                            consider(event)
                        }
                        when (classifyRecordGesture(
                            maxPointers, moved, endMs - startMs, spoiled,
                        )) {
                            RecordGesture.SINGLE_TAP -> onTap()
                            RecordGesture.TWO_FINGER_TAP -> onTwoFingerTap()
                            null -> {}
                        }
                    }
                }
            }
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(1f))
            Text(
                text = "Recording",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White.copy(alpha = 0.85f),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = formatElapsed(elapsedMs),
                style = MaterialTheme.typography.displayLarge,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(32.dp))
            if (waveformVisible(paused)) {
                LevelMeter(
                    levels = levels,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 32.dp)
                        .height(120.dp),
                )
            } else {
                // Paused: the waveform is live audio feedback, so it
                // is hidden entirely. An equal-size spacer keeps the
                // rest of the screen exactly where it was.
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 32.dp)
                        .height(120.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = "Tap to stop and send",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.7f),
                textAlign = TextAlign.Center,
                // Lift the hint above the attachment bar; the bar owns
                // the bottom edge while an attachment is on the note.
                modifier = Modifier.padding(bottom = if (primaries.isEmpty() && reelFiles.isEmpty()) 32.dp else 128.dp),
            )
        }
        // Button stack, right side, thumb arc: Photo upper, Screenshot
        // below it, Reel below that, Latest-roll photo at the bottom.
        // The Photo button always stays (another camera photo can
        // always be added); the Screenshot button hides while the
        // screenshot is attached (only one rides the note); the Reel
        // and Latest buttons always stay, because both add extra
        // attachments on top.
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AttachButton(
                painter = painterResource(R.drawable.ic_btn_camera),
                description = "Attach photo",
                onClick = onPhoto,
            )
            Spacer(Modifier.height(14.dp))
            if (PrimaryEntry.Screenshot !in primaries) {
                AttachButton(
                    painter = painterResource(R.drawable.ic_btn_screenshot),
                    description = "Attach screenshot",
                    onClick = onScreenshot,
                )
                Spacer(Modifier.height(14.dp))
            }
            AttachButton(
                painter = painterResource(R.drawable.ic_btn_reel),
                description = "Attach photos from reel",
                onClick = onReel,
            )
            Spacer(Modifier.height(14.dp))
            AttachButton(
                painter = painterResource(R.drawable.ic_btn_latest),
                description = "Attach latest photo",
                onClick = onLatestPhoto,
            )
        }
        if (primaries.isNotEmpty() || reelFiles.isNotEmpty()) {
            // Every attachment as its own thumbnail + large X, in a
            // horizontally scrollable bar clear of the button stack.
            // Primaries come first, in attach order, then reel picks.
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 18.dp, end = 100.dp, bottom = 18.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                primaryThumbs.forEach { (entry, file) ->
                    AttachmentBar(
                        description = if (entry is PrimaryEntry.Screenshot) {
                            "Attached screenshot"
                        } else {
                            "Attached photo"
                        },
                        thumb = rememberAttachmentThumb(file, thumbVersion),
                        onDelete = { onDeletePrimary(entry) },
                        onAnnotate = { onAnnotatePrimary(entry) },
                    )
                }
                reelFiles.forEach { f ->
                    AttachmentBar(
                        description = "Attached photo",
                        thumb = rememberAttachmentThumb(f, thumbVersion),
                        onDelete = { onDeleteReel(f) },
                        onAnnotate = { onAnnotateFile(f) },
                    )
                }
            }
        }
    }
}

/** A large round icon-only button on the recording screen. */
@Composable
private fun AttachButton(painter: Painter, description: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(64.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.16f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painter,
            contentDescription = description,
            tint = Color.White,
            modifier = Modifier.size(30.dp),
        )
    }
}

/**
 * The attachment bar along the bottom: thumbnail left, big X right.
 * Tapping the X deletes immediately (buttons come back); tapping the
 * thumbnail opens the annotation editor; tapping the bar itself does
 * nothing, not delete, not send.
 */
@Composable
private fun AttachmentBar(
    description: String,
    thumb: ImageBitmap?,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    onAnnotate: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(24.dp))
            // Swallow taps on the bar itself: a stray tap must not send.
            .clickable(onClick = {})
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (thumb != null) {
            Image(
                bitmap = thumb,
                contentDescription = description,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { onAnnotate() })
                    },
                contentScale = ContentScale.Crop,
            )
        } else {
            // Decoding: hold the slot so the bar does not jump.
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.12f)),
            )
        }
        Spacer(Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.18f))
                .clickable(onClick = onDelete),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Delete attachment",
                tint = Color.White,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

/** Decodes the attachment file small, off the main thread, once. */
@Composable
private fun rememberAttachmentThumb(file: File?, version: Int = 0): ImageBitmap? {
    var bitmap by remember(file, version) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(file, version) {
        if (file == null || !file.isFile) {
            bitmap = null
            return@LaunchedEffect
        }
        bitmap = withContext(Dispatchers.IO) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            var longSide = maxOf(bounds.outWidth, bounds.outHeight)
            while (longSide > 512) {
                sample *= 2
                longSide /= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
        }
    }
    return bitmap
}

/** Transient pill ("Screenshot blocked"); fades, no tap needed. */
@Composable
private fun BlockedNotice(message: String?, modifier: Modifier = Modifier) {
    // Keep the text through the fade-out.
    var lastMessage by remember { mutableStateOf<String?>(null) }
    if (message != null) lastMessage = message
    AnimatedVisibility(
        visible = message != null,
        modifier = modifier,
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        Text(
            text = lastMessage.orEmpty(),
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(24.dp))
                .padding(horizontal = 24.dp, vertical = 14.dp),
        )
    }
}

/** Rolling bar meter: one bar per recent sample, newest at the right. */
@Composable
private fun LevelMeter(levels: List<Float>, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val n = levels.size.coerceAtLeast(1)
        val gap = size.width * 0.01f
        val barWidth = (size.width - gap * (n - 1)) / n
        val corner = CornerRadius(barWidth / 2f, barWidth / 2f)
        levels.forEachIndexed { i, level ->
            val h = (size.height * level.coerceIn(0.05f, 1f))
            drawRoundRect(
                color = Color.White.copy(alpha = 0.9f),
                topLeft = Offset(i * (barWidth + gap), size.height - h),
                size = Size(barWidth, h),
                cornerRadius = corner,
            )
        }
    }
}

@Composable
private fun MessageScreen(headline: String, subline: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF202124))
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = headline,
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = subline,
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp),
            )
        }
    }
}
