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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Screen capture for the Screenshot button, built on MediaProjection.
 *
 * Android 14+ (the phone and the test AVD are newer) makes the
 * screen-capture consent single-use: every MediaProjection must come
 * from its own "start recording" consent dialog, and must be obtained
 * while a foreground service of type mediaProjection is running. So:
 * consent granted -> start [CaptureService] -> getMediaProjection ->
 * hold the projection for the whole recording session. While it is
 * held, every Screenshot tap captures instantly with no dialog; when
 * it is stopped (user, system, or our teardown), the next tap fires
 * the consent dialog again. That is the platform-forced shape. The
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

    /** Longest side of a stored screenshot; keeps uploads a sane size. */
    private const val MAX_SIDE_PX = 1600

    private val projection = AtomicReference<MediaProjection?>(null)

    // Application context, kept only from the moment consent is granted
    // until teardown (never captured across an un-granted session).
    private var appContext: Context? = null

    internal fun hasLiveProjection(): Boolean = projection.get() != null

    /**
     * Turns a consent-dialog result into a held MediaProjection. Must
     * run in a coroutine: the foreground service has to be IN the
     * foreground before getMediaProjection (Android 14+), and
     * startForegroundService is asynchronous.
     */
    internal suspend fun onConsentGranted(
        context: Context,
        resultCode: Int,
        data: android.content.Intent,
    ) {
        if (projection.get() != null) return
        val app = context.applicationContext
        appContext = app
        CaptureService.awaitForeground(app)
        val manager = app.getSystemService(MediaProjectionManager::class.java)
        val mp = manager.getMediaProjection(resultCode, data)
        mp.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    // User stopped the capture from the system UI, or we
                    // tore it down: the next Screenshot tap re-asks.
                    projection.set(null)
                    stopService()
                    Log.i(TAG, "projectionStopped")
                }
            },
            Handler(Looper.getMainLooper()),
        )
        projection.set(mp)
        Log.i(TAG, "projectionAcquired")
    }

    /** Ends the session's projection and its foreground service. */
    internal fun teardown() {
        // projection.stop() fires the callback above, which clears the
        // reference and stops the service.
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
        val mp = projection.get() ?: return null
        val app = context.applicationContext
        return withContext(Dispatchers.Main) {
            val metrics = app.getSystemService(WindowManager::class.java)
                .maximumWindowMetrics
            val width = metrics.bounds.width()
            val height = metrics.bounds.height()
            val dpi = app.resources.displayMetrics.densityDpi

            val thread = HandlerThread("MuseVoiceCapture")
            thread.start()
            val handler = Handler(thread.looper)
            var display: VirtualDisplay? = null
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            try {
                val firstImage = AtomicReference<Image?>(null)
                val got = CompletableDeferred<Unit>()
                reader.setOnImageAvailableListener({
                    val img = it.acquireLatestImage()
                    if (img != null) {
                        firstImage.getAndSet(img)?.close()
                        got.complete(Unit)
                    }
                }, handler)
                display = mp.createVirtualDisplay(
                    "MuseVoiceShot", width, height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface, null, handler,
                )
                // The first frames after the virtual display attaches
                // may still carry our window mid-hide; wait for one,
                // give the compositor a moment, then take the newest.
                withTimeoutOrNull(timeoutMs) { got.await() }
                    ?: return@withContext null.also { Log.i(TAG, "captureTimeout") }
                delay(150)
                val latest = reader.acquireLatestImage() ?: firstImage.get()
                val bitmap = latest?.let { imageToBitmap(it) }
                latest?.close()
                if (bitmap == null) Log.i(TAG, "captureNoImage")
                bitmap?.downscaleToMaxSide()
            } finally {
                display?.release()
                reader.close()
                thread.quitSafely()
            }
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

        private var foregroundEntered: CompletableDeferred<Unit>? = null

        /** Starts the service and suspends until it is truly foreground. */
        internal suspend fun awaitForeground(context: Context) {
            val deferred = CompletableDeferred<Unit>()
            foregroundEntered = deferred
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context.applicationContext, CaptureService::class.java),
            )
            deferred.await()
        }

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
        foregroundEntered?.complete(Unit)
        if (!ScreenCapture.hasLiveProjection()) {
            // Started with nothing to serve (a stop raced the start):
            // go away quietly.
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
