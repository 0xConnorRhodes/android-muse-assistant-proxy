package com.connor.musevoice

import androidx.camera.core.AspectRatio
import androidx.camera.core.impl.Config
import androidx.camera.core.impl.ImageOutputConfig
import androidx.camera.view.PreviewView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Viewfinder framing: the preview must show exactly what a capture
 * will contain. The regression this guards: the preview and capture
 * use cases picked their framing independently, and the PreviewView
 * used its default FILL_CENTER scale, so on a tall screen the
 * preview showed a cropped, zoomed-in slice of the frame the
 * capture actually saved, and what was centered in the preview was
 * not centered in the photo.
 */
@RunWith(RobolectricTestRunner::class)
class CameraFramingTest {

    private fun targetAspectRatio(config: Config): Int {
        assertTrue(
            "a target aspect ratio must be pinned",
            config.containsOption(ImageOutputConfig.OPTION_TARGET_ASPECT_RATIO),
        )
        return config.retrieveOption(ImageOutputConfig.OPTION_TARGET_ASPECT_RATIO) ?: -1
    }

    @Test
    fun previewAndCaptureShareOneAspectRatio() {
        val previewRatio =
            targetAspectRatio(CameraFraming.previewBuilder().build().currentConfig)
        val captureRatio =
            targetAspectRatio(CameraFraming.imageCaptureBuilder().build().currentConfig)
        assertEquals(previewRatio, captureRatio)
        assertEquals(CameraFraming.ASPECT_RATIO, previewRatio)
        // 4:3 is the frame the capture already resolves to (4000x3000);
        // pinning it must not change the captured photo's framing.
        assertEquals(AspectRatio.RATIO_4_3, captureRatio)
    }

    @Test
    fun previewShowsTheWholeFrame() {
        // FIT_CENTER letterboxes the entire capture frame inside the
        // view; FILL_CENTER, the PreviewView default, crops it to
        // cover the screen.
        assertEquals(PreviewView.ScaleType.FIT_CENTER, CameraFraming.PREVIEW_SCALE_TYPE)
    }
}
