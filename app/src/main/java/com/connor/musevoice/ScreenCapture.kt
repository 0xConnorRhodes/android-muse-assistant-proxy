package com.connor.musevoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Screen capture for the Screenshot button, built on MediaProjection.
 *
 * Android 14+ (the phone and the test AVD are newer) makes the
 * screen-capture consent single-use: every MediaProjection must come
 * from its own "start recording" consent dialog, must be obtained
 * while a foreground service of type mediaProjection is running, and
 * allows exactly ONE createVirtualDisplay per projection instance (a
 * second one throws SecurityException). So: consent granted -> start
 * [CaptureService] -> getMediaProjection -> create THE session's one
 * VirtualDisplay (surface null while idle) -> hold all three for the
 * whole recording session. Each Screenshot tap swaps the reader's
 * surface in, grabs a frame, and swaps it out; when the projection is
 * stopped (user, system, or our teardown), the next tap fires the
 * consent dialog again. That is the platform-forced shape. The
 * settled UX asked for one up-front consent, which we still do on the
 * first launch after the update — this session's projection comes from
 * it, so its first Screenshot tap needs no dialog.
 *
 * The capture itself hides the app briefly: the recording window is
 * translucent (AppTheme.Recording) and draws NOTHING while captureOnce
 * runs, so the projection sees the app underneath, not Muse Voice. The
 * mic recorder keeps running throughout — the activity stays resumed,
 * so there is no background-mic muting gap in the clip.
 */
internal object ScreenCapture {

    private const val TAG = "MuseVoiceCapture"

    private val projection = AtomicReference<MediaProjection?>(null)

    // The session's ONE virtual display (Android 14+: one per
    // projection instance), created right after the projection. Its
    // surface is null while idle and swapped to a frame reader during
    // a capture.
    private var virtualDisplay: VirtualDisplay? = null

    // Handler thread for the reader callbacks; lives as long as the
    // session's display.
    private var captureThread: HandlerThread? = null

    // True while a capture is in flight (the UI guards double taps;
    // this guards the surface swap itself).
    private val capturing = AtomicBoolean(false)

    /** Longest side of a stored screenshot; keeps uploads a sane size. */
    private const val MAX_SIDE_PX = 1600

    // Completes true/false once the service's getMediaProjection attempt
    // lands (true = projection held and ready to capture).
    @Volatile
    private var readySignal: CompletableDeferred<Boolean>? = null

    // Application context, kept only from the moment consent is granted
    // until teardown (never captured across an un-granted session).
    private var appContext: Context? = null

    internal fun hasLiveProjection(): Boolean = projection.get() != null && virtualDisplay != null

    /** The result of the pending (or last) consent -> projection turn. */
    internal suspend fun onConsentGranted(
        context: Context,
        resultCode: Int,
        data: android.content.Intent,
    ): Boolean {
        if (projection.get() != null) return true
        val app = context.applicationContext
        appContext = app
        val ready = CompletableDeferred<Boolean>()
        readySignal = ready
        // The projection must be obtained by the foreground service
        // itself, AFTER startForeground (Android 14+ requirement, and
        // obtaining it from the activity races the FGS transition —
        // SecurityException). The consent intent rides as an extra.
        val intent = Intent(app, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_CONSENT_DATA, data)
        ContextCompat.startForegroundService(app, intent)
        return ready.await()
    }

    /** Called by [CaptureService] once it is truly in the foreground. */
    internal fun obtainProjection(resultCode: Int, data: android.content.Intent): Boolean {
        val app = appContext ?: return false
        val manager = app.getSystemService(MediaProjectionManager::class.java)
        // The FGS app-op can propagate a beat after startForeground
        // returns; a short retry absorbs that without crashing.
        var mp: MediaProjection? = null
        for (attempt in 1..4) {
            try {
                mp = manager.getMediaProjection(resultCode, data)
                break
            } catch (e: SecurityException) {
                Log.w(TAG, "getMediaProjection attempt $attempt rejected: ${e.message}")
                if (attempt == 4) {
                    readySignal?.complete(false)
                    readySignal = null
                    return false
                }
                try {
                    Thread.sleep(150)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        val projection = mp ?: return false
        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    // User stopped the capture from the system UI, or we
                    // tore it down: the next Screenshot tap re-asks.
                    releaseDisplay()
                    this@ScreenCapture.projection.set(null)
                    stopService()
                    Log.i(TAG, "projectionStopped")
                }
            },
            Handler(Looper.getMainLooper()),
        )
        // The session's ONE display, surface idle. Android 14+ rejects
        // any second createVirtualDisplay on this projection, so every
        // capture reuses this display by swapping the surface.
        val metrics = app.getSystemService(WindowManager::class.java).maximumWindowMetrics
        val bounds = metrics.bounds
        val thread = HandlerThread("MuseVoiceCapture").also { it.start() }
        val display = try {
            projection.createVirtualDisplay(
                "MuseVoiceShot", bounds.width(), bounds.height(),
                app.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, // surface swapped in per capture
                null,
                Handler(thread.looper),
            )
        } catch (e: Exception) {
            Log.w(TAG, "createVirtualDisplay failed: $e")
            thread.quitSafely()
            readySignal?.complete(false)
            readySignal = null
            return false
        }
        captureThread = thread
        virtualDisplay = display
        this.projection.set(projection)
        readySignal?.complete(true)
        readySignal = null
        Log.i(TAG, "projectionAcquired")
        return true
    }

    private fun releaseDisplay() {
        virtualDisplay?.release()
        virtualDisplay = null
        captureThread?.quitSafely()
        captureThread = null
    }

    /** Ends the session's projection and its foreground service. */
    internal fun teardown() {
        // projection.stop() fires the callback above, which clears the
        // reference and stops the service; the display goes here too so
        // a dead projection never leaves a display behind.
        releaseDisplay()
        projection.getAndSet(null)?.stop()
    }

    private fun stopService() {
        val app = appContext ?: return
        app.stopService(Intent(app, CaptureService::class.java))
    }

    /**
     * One screenshot of the current screen, with the app's own window
     * already hidden by the caller. Returns null when no frame arrived
     * in time. A near-uniform capture means the app underneath blocks
     * capture (FLAG_SECURE); the caller checks [isBlockedCapture] and
     * shows the "Screenshot blocked" notice instead of attaching.
     */
    internal suspend fun captureOnce(context: Context, timeoutMs: Long = 900L): Bitmap? {
        if (!capturing.compareAndSet(false, true)) return null
        try {
            val app = context.applicationContext
            return withContext(Dispatchers.Main) {
                val display = virtualDisplay ?: return@withContext null
                val metrics = app.getSystemService(WindowManager::class.java)
                    .maximumWindowMetrics
                val width = metrics.bounds.width()
                val height = metrics.bounds.height()
                val handler = captureThread?.looper?.let { Handler(it) }
                    ?: return@withContext null

                val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                try {
                    // Convert INSIDE the listener and hand off bitmaps:
                    // Image objects are single-owner — holding one across
                    // threads races the next frame's close ("Image is
                    // already closed"). The reference ends up on the
                    // newest frame.
                    val latestBitmap = AtomicReference<Bitmap?>(null)
                    val got = CompletableDeferred<Unit>()
                    reader.setOnImageAvailableListener({ r ->
                        val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        try {
                            latestBitmap.getAndSet(
                                imageToBitmap(img)?.downscaleToMaxSide(),
                            )
                            got.complete(Unit)
                        } catch (e: Exception) {
                            Log.w(TAG, "captureFrameFailed: $e")
                        } finally {
                            img.close()
                        }
                    }, handler)
                    // Frames flow only while the surface is attached; the
                    // display persists across captures (one per session).
                    display.surface = reader.surface
                    // The first frames may still carry our window
                    // mid-hide; wait for one, give the compositor a
                    // moment, then take the newest.
                    withTimeoutOrNull(timeoutMs) { got.await() }
                        ?: return@withContext null.also { Log.i(TAG, "captureTimeout") }
                    delay(150)
                    val bitmap = latestBitmap.get()
                    if (bitmap == null) Log.i(TAG, "captureNoImage")
                    bitmap
                } finally {
                    display.surface = null
                    reader.close()
                }
            }
        } finally {
            capturing.set(false)
        }
    }

    /** RGBA_8888 Image to ARGB_8888 Bitmap (handles padded row stride). */
    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowPixels = plane.rowStride / plane.pixelStride
        if (rowPixels < image.width) return null
        val full = Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        full.copyPixelsFromBuffer(buffer)
        return if (rowPixels == image.width) full
        else Bitmap.createBitmap(full, 0, 0, image.width, image.height)
    }

    private fun Bitmap.downscaleToMaxSide(): Bitmap {
        val longSide = max(width, height)
        if (longSide <= MAX_SIDE_PX) return this
        val scale = MAX_SIDE_PX.toFloat() / longSide
        return Bitmap.createScaledBitmap(
            this,
            (width * scale).toInt().coerceAtLeast(1),
            (height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }

    /**
     * True when the capture is useless as context: (near-)uniformly one
     * color. FLAG_SECURE apps project black; a capture that failed to
     * composite can come back uniform too. Dense sampling and tight
     * thresholds, so a real dark-mode screen (text, icons, gradients)
     * never trips it.
     */
    internal fun isBlockedCapture(bitmap: Bitmap): Boolean =
        isBlockedSamples(sampledPixels(bitmap))

    /** Dense grid of pixels, small stride, plenty of samples. */
    internal fun sampledPixels(bitmap: Bitmap): IntArray {
        val stepX = max(1, bitmap.width / 96)
        val stepY = max(1, bitmap.height / 96)
        val samples = ArrayList<Int>(96 * 96)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                samples.add(bitmap.getPixel(x, y))
                x += stepX
            }
            y += stepY
        }
        return samples.toIntArray()
    }

    /** The decision on a set of samples: uniform, or >99.7% near-black. */
    internal fun isBlockedSamples(samples: IntArray): Boolean {
        if (samples.isEmpty()) return true
        val first = samples[0]
        var uniform = true
        var dark = 0
        for (p in samples) {
            if (p != first) uniform = false
            if (isNearBlack(p)) dark++
        }
        if (uniform) return true
        return dark.toFloat() / samples.size > 0.997f
    }

    private fun isNearBlack(p: Int): Boolean =
        (p and 0xFF) < 20 && ((p shr 8) and 0xFF) < 20 && ((p shr 16) and 0xFF) < 20
}

/**
 * The foreground service Android 14+ requires before
 * getMediaProjection(). It exists only to be in the foreground: the
 * projection itself lives in [ScreenCapture], and the service stops
 * itself when started with no projection to serve.
 */
internal class CaptureService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_capture"
        private const val NOTIFICATION_ID = 42

        internal const val EXTRA_RESULT_CODE = "result_code"
        internal const val EXTRA_CONSENT_DATA = "consent_data"

        private fun notification(context: Context): Notification {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "Screen capture",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply { setSound(null, null) },
                )
            }
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mic)
                .setContentTitle("Screen capture ready")
                .setContentText("Muse Assistant can screenshot while you record.")
                .setOngoing(true)
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIFICATION_ID, notification(this),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
        val consentData = intent?.getParcelableExtra<android.content.Intent>(EXTRA_CONSENT_DATA)
        if (resultCode == null || resultCode == Int.MIN_VALUE || consentData == null) {
            // No consent to turn into a projection (a stray restart): go
            // away unless a live projection still needs the foreground.
            if (!ScreenCapture.hasLiveProjection()) stopSelf()
            return START_NOT_STICKY
        }
        // On a worker thread: the FGS start has been posted by
        // startForeground above; obtainProjection retries through the
        // app-op propagation window.
        Thread {
            val ok = ScreenCapture.obtainProjection(resultCode, consentData)
            if (!ok && !ScreenCapture.hasLiveProjection()) {
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }
}
