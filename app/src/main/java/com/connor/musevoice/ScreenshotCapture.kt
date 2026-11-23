package com.connor.musevoice

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.coroutines.resume

/**
 * Screenshot capture for the Screenshot button, v7: ONE tap, no
 * consent UI, ever. Two sources, in priority order:
 *
 * 1. PRIMARY — the assistant session-start screenshot. This app is the
 *    default digital assistant; when the system shows a
 *    VoiceInteractionSession with SHOW_WITH_SCREENSHOT, it hands the
 *    session a screenshot of the currently focused activity via
 *    onHandleScreenshot (see AssistantServices). That is exactly the
 *    product spec: the screenshot Connor wants is "the page I was on
 *    before I opened the assistant", and the recording UI is
 *    full-screen, so the underlying page cannot change during a
 *    session. The bitmap is held in memory only ([StartScreenshot])
 *    and written to disk only when he taps Screenshot and it becomes
 *    the clip's attachment.
 *
 * 2. FALLBACK — AccessibilityService.takeScreenshot(), used only when
 *    no start screenshot was delivered (the session was not started
 *    with one, or it was disabled/null). Requires Connor to enable
 *    [MuseScreenshotAccessibilityService] once (Settings or
 *    `settings put secure enabled_accessibility_services` over ADB).
 *    On tap the recording window hides for a beat (it draws nothing,
 *    same trick as v6) and the service captures the page underneath.
 *
 * There is deliberately NO MediaProjection path: Android 14+ made its
 * consent single-use per session (the "entire screen or a single app"
 * dialog on every session's first tap), which is the multi-tap flow
 * Connor rejected. v6's projection code, its foreground service, and
 * the first-launch consent ask are gone.
 */

/** Which source a Screenshot tap uses; pure logic, unit-tested. */
internal enum class ScreenshotRoute {
    START_SCREENSHOT,
    ACCESSIBILITY,
    BLOCKED,
}

internal object ScreenshotChooser {

    /**
     * A start screenshot is usable only when the system actually
     * delivered one AND the show context was not disabled for it
     * (user-disabled or system-disabled SHOW_WITH_SCREENSHOT both
     * arrive as "no bitmap"; the session folds that into [delivered]).
     */
    fun hasUsableStartScreenshot(delivered: Boolean, screenshotDisabled: Boolean): Boolean =
        delivered && !screenshotDisabled

    fun route(hasStartScreenshot: Boolean, accessibilityEnabled: Boolean): ScreenshotRoute =
        when {
            hasStartScreenshot -> ScreenshotRoute.START_SCREENSHOT
            accessibilityEnabled -> ScreenshotRoute.ACCESSIBILITY
            else -> ScreenshotRoute.BLOCKED
        }

    /** The FLAG_SECURE failure: the focused window forbids capture. */
    fun isSecureWindowError(errorCode: Int): Boolean =
        errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW

    /**
     * Every takeScreenshot failure (secure window, internal error,
     * timeout, ...) maps to the same user outcome: nothing attaches
     * and the "Screenshot blocked" pill shows. There is no retry UI
     * and no consent to fall back to.
     */
    fun showsBlockedPillForError(errorCode: Int): Boolean = true
}

/**
 * The session-start screenshot, held in memory only. Written by the
 * voice interaction session (onHandleScreenshot), read by
 * MainActivity when Screenshot is tapped. Never written to disk here;
 * it reaches disk only as the clip's attachment at tap time, and it is
 * dropped on the next session's show and when the recording activity
 * finishes, so a stale page can never attach to a later voice note.
 */
internal object StartScreenshot {

    private const val TAG = "MuseVoiceShot"

    private val held = AtomicReference<Bitmap?>(null)

    /** A new session starts: any previous session's bitmap is stale. */
    fun beginSession() {
        held.getAndSet(null)
        Log.i(TAG, "startScreenshotCleared")
    }

    fun store(bitmap: Bitmap) {
        held.getAndSet(bitmap)
        Log.i(TAG, "startScreenshotStored ${bitmap.width}x${bitmap.height}")
    }

    fun has(): Boolean = held.get() != null

    /** Removes and returns the held bitmap (attach consumes it). */
    fun take(): Bitmap? = held.getAndSet(null)

    fun clear() {
        held.getAndSet(null)
    }
}

/**
 * The blocked-capture pixel heuristic (unchanged from v6): a capture
 * of a FLAG_SECURE page comes back (near-)uniformly black, and a
 * capture that failed to composite can come back uniform too. Dense
 * sampling and tight thresholds, so a real dark-mode screen (text,
 * icons, gradients) never trips it.
 */
internal object ScreenshotPixels {

    /** Longest side of a stored screenshot; keeps uploads a sane size. */
    private const val MAX_SIDE_PX = 1600

    fun downscaleToMaxSide(bitmap: Bitmap): Bitmap {
        val longSide = max(bitmap.width, bitmap.height)
        if (longSide <= MAX_SIDE_PX) return bitmap
        val scale = MAX_SIDE_PX.toFloat() / longSide
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }

    /** True when the capture is useless as context: see class doc. */
    fun isBlockedCapture(bitmap: Bitmap): Boolean =
        isBlockedSamples(sampledPixels(bitmap))

    /** Dense grid of pixels, small stride, plenty of samples. */
    fun sampledPixels(bitmap: Bitmap): IntArray {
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
    fun isBlockedSamples(samples: IntArray): Boolean {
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
 * The fallback screenshot source. The service does nothing but hold
 * itself available for takeScreenshot: its config asks for no window
 * content (canRetrieveWindowContent=false) and the narrowest event
 * subscription the platform accepts. It exists only while Connor has
 * it enabled in accessibility settings (one-time, or over ADB).
 */
class MuseScreenshotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        A11yScreenshot.attach(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        A11yScreenshot.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        A11yScreenshot.detach(this)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event handling: the service is a screenshot source only.
    }

    override fun onInterrupt() {}
}

internal object A11yScreenshot {

    private const val TAG = "MuseVoiceShot"

    @Volatile
    private var service: MuseScreenshotAccessibilityService? = null

    /** The error code of the most recent failed capture, for logging/tests. */
    @Volatile
    var lastErrorCode: Int? = null
        private set

    fun attach(instance: MuseScreenshotAccessibilityService) {
        service = instance
        Log.i(TAG, "a11yScreenshotServiceConnected")
    }

    fun detach(instance: MuseScreenshotAccessibilityService) {
        if (service === instance) service = null
    }

    /** True only while the service is enabled and bound by the system. */
    fun isEnabled(): Boolean = service != null

    /**
     * The displays worth capturing, best first. On a foldable the
     * DEFAULT display is the inner screen — which is OFF while the
     * phone is folded, and capturing it returns black. The page
     * Connor is looking at is on a display that is ON (the cover
     * when folded, the inner when unfolded), so: displays that are
     * ON, default first when it is among them; if nothing reports
     * ON, just the default.
     */
    fun captureDisplayIds(context: Context): List<Int> {
        val manager = context.getSystemService(android.hardware.display.DisplayManager::class.java)
            ?: return listOf(Display.DEFAULT_DISPLAY)
        val displays = manager.displays.toList()
        val on = displays.filter { it.state == Display.STATE_ON }
        val pool = if (on.isNotEmpty()) on else displays
        return pool.map { it.displayId }
            .sortedBy { if (it == Display.DEFAULT_DISPLAY) 0 else 1 }
    }

    /**
     * One screenshot of [displayId]. The caller hides the recording
     * window first (it draws nothing for the beat), so the capture is
     * the page underneath. Returns null on any failure;
     * [lastErrorCode] says why (ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
     * for FLAG_SECURE pages). The hardware buffer is copied to a
     * software bitmap before the buffer closes, so the result is safe
     * to keep, downscale, and JPEG-compress.
     */
    /**
     * The currently bound service, waiting briefly for a rebind if
     * none is bound right now. The system can unbind and rebind an
     * accessibility service at any time (a UiAutomation session
     * starting is one trigger — the e2e harness's dump polling does
     * it every few seconds), and a capture attempted inside that
     * ~1s window would otherwise fail spuriously. A genuinely
     * disabled service never binds, so the wait just times out.
     */
    private suspend fun awaitService(timeoutMs: Long = 2500): MuseScreenshotAccessibilityService? {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            service?.let { return it }
            if (android.os.SystemClock.uptimeMillis() >= deadline) return null
            kotlinx.coroutines.delay(100)
        }
    }

    suspend fun capture(displayId: Int): Bitmap? {
        val svc = awaitService() ?: return null
        // Bitmap.wrapHardwareBuffer (the only way to materialize a
        // ScreenshotResult) is API 31+; the phone and AVD are newer.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        lastErrorCode = null
        return suspendCancellableCoroutine { cont ->
            svc.takeScreenshot(
                displayId,
                ContextCompat.getMainExecutor(svc),
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val bitmap = try {
                            val hw = Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer, result.colorSpace,
                            )
                            val copy = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            copy
                        } catch (e: Exception) {
                            Log.w(TAG, "a11yScreenshotConvertFailed: $e")
                            null
                        } finally {
                            result.hardwareBuffer.close()
                        }
                        if (cont.isActive) cont.resume(bitmap)
                    }

                    override fun onFailure(errorCode: Int) {
                        lastErrorCode = errorCode
                        Log.i(
                            TAG,
                            "a11yScreenshotFailed errorCode=$errorCode" +
                                " secure=${ScreenshotChooser.isSecureWindowError(errorCode)}",
                        )
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        }
    }
}
