package com.connor.musevoice

import android.content.Context
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The full-screen rear-camera viewfinder for the Photo button. The
 * voice recording keeps running behind it (the activity owns the
 * recorder, this composable only draws): a small red indicator and the
 * elapsed timer sit at the top and nothing else is on screen — no
 * shutter button, no hint text. Tapping anywhere takes the picture and
 * returns to the recording screen with the photo attached; Back
 * returns without a photo and without cancelling the recording.
 */
@Composable
internal fun CameraCaptureScreen(
    elapsedMs: Long,
    outputFile: File,
    onPhotoTaken: () -> Unit,
    onCaptureFailed: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            // Show the whole capture frame, letterboxed on the black
            // background; the default FILL_CENTER crops it to fill the
            // tall screen, which reads as a zoomed-in viewfinder.
            scaleType = CameraFraming.PREVIEW_SCALE_TYPE
        }
    }
    val imageCapture = remember {
        CameraFraming.imageCaptureBuilder()
            // Still shot: flash mode is never set, so the flash is off.
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
    }
    var taking = remember { false }
    // Transient failures (a tap landing while the camera is still
    // warming up) retry a couple of times before the blocked pill.
    var attemptsLeft = remember { 2 }
    val scope = rememberCoroutineScope()

    fun capture() {
        if (taking) return
        taking = true
        imageCapture.targetRotation = previewView.display?.rotation
            ?: imageCapture.targetRotation
        imageCapture.takePicture(
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val ok = try {
                        val buf = image.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        // Bake the EXIF orientation into the pixels:
                        // the raw frame is the sensor's landscape image
                        // with the rotation only in EXIF, which the
                        // annotation editor, thumbnail and most other
                        // consumers ignore, showing the photo sideways.
                        bakeCapturedPhoto(bytes, outputFile)
                    } catch (_: Exception) {
                        false
                    } finally {
                        image.close()
                    }
                    taking = false
                    if (ok) {
                        onPhotoTaken()
                    } else {
                        onCaptureFailed()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    taking = false
                    if (attemptsLeft > 0) {
                        attemptsLeft--
                        scope.launch {
                            delay(500)
                            capture()
                        }
                    } else {
                        onCaptureFailed()
                    }
                }
            },
        )
    }

    LaunchedEffect(Unit) {
        val provider = ProcessCameraProvider.getInstance(context).await(context)
        provider.unbindAll()
        val preview = CameraFraming.previewBuilder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        provider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA, // rear only, by design
            preview,
            imageCapture,
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                ProcessCameraProvider.getInstance(context).get().unbindAll()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(onTap = { capture() })
            },
    ) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        // The only overlays: a short top scrim (the preview is arbitrary
        // brightness; without it the white status-bar icons can land on
        // a white sky) and, on that scrim, live proof the recording
        // never stopped — the red dot + elapsed timer.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.55f),
                        1f to Color.Transparent,
                    )
                ),
        )
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(RecordingRed, CircleShape),
            )
            Text(
                text = formatElapsed(elapsedMs),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                modifier = Modifier.padding(start = 10.dp),
            )
        }
    }
}

/**
 * Viewfinder framing: the preview shows exactly what a capture will
 * contain, the same field of view and the same center.
 *
 * Both use cases are pinned to one aspect ratio so CameraX resolves
 * the same sensor frame for the preview stream and the still capture.
 * Unpinned, the two use cases pick their resolutions independently
 * and can land on different crops of the sensor. 4:3 is the frame the
 * capture already resolves to (4000x3000), so pinning it does not
 * change the captured photo; it only makes the preview match it.
 *
 * The PreviewView scale type is FIT_CENTER, which letterboxes the
 * whole frame inside the full-screen view. The PreviewView default,
 * FILL_CENTER, scales the frame up until the tall screen is covered
 * and crops away the sides, so the preview looks zoomed in compared
 * to the photo that gets saved and the frame the user composes
 * against is not the frame that is captured.
 */
internal object CameraFraming {
    val ASPECT_RATIO: Int = AspectRatio.RATIO_4_3
    val PREVIEW_SCALE_TYPE: PreviewView.ScaleType =
        PreviewView.ScaleType.FIT_CENTER

    fun previewBuilder(): Preview.Builder =
        Preview.Builder().setTargetAspectRatio(ASPECT_RATIO)

    fun imageCaptureBuilder(): ImageCapture.Builder =
        ImageCapture.Builder().setTargetAspectRatio(ASPECT_RATIO)
}

/** ListenableFuture.await() without pulling in the futures-ktx artifact. */
private suspend fun <T> ListenableFuture<T>.await(context: Context): T =
    suspendCancellableCoroutine { cont ->
        addListener(
            {
                try {
                    cont.resume(get())
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }
