package com.connor.musevoice

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/** Pen: strong red, clearly visible on photos. */
internal val AnnotationPenColor = Color(0xFFFF0000)
internal const val ANNOTATION_PEN_ARGB = 0xFFFF0000.toInt()
/** Pen width on screen, in px at draw time (scaled when flattening). */
internal const val ANNOTATION_PEN_WIDTH_PX = 10f

internal data class FitRect(val left: Float, val top: Float, val width: Float, val height: Float)

internal object AnnotationMath {
    /** Rect the image occupies when fit (letterboxed, centered) in the container. */
    fun fitRect(containerW: Float, containerH: Float, imageW: Int, imageH: Int): FitRect {
        if (containerW <= 0f || containerH <= 0f || imageW <= 0 || imageH <= 0) return FitRect(0f, 0f, 0f, 0f)
        val scale = min(containerW / imageW, containerH / imageH)
        val w = imageW * scale
        val h = imageH * scale
        return FitRect((containerW - w) / 2f, (containerH - h) / 2f, w, h)
    }
    /** Point inside the displayed rect (0,0 = rect top-left) -> image pixel coords. */
    fun viewToImage(x: Float, y: Float, rectW: Float, rectH: Float, imageW: Int, imageH: Int): Pair<Float, Float> {
        if (rectW <= 0f || rectH <= 0f) return 0f to 0f
        return x / rectW * imageW to y / rectH * imageH
    }
    fun penWidthOnImage(rectW: Float, imageW: Int): Float =
        if (rectW <= 0f) ANNOTATION_PEN_WIDTH_PX else ANNOTATION_PEN_WIDTH_PX / rectW * imageW
}

/** Draws strokes (points relative to the displayed rect) onto a copy of [source] and returns it. */
internal fun flattenAnnotation(source: Bitmap, strokes: List<List<Offset>>, rectW: Float, rectH: Float): Bitmap {
    val out = source.copy(Bitmap.Config.ARGB_8888, true)
    if (strokes.isEmpty() || rectW <= 0f || rectH <= 0f) return out
    val canvas = Canvas(out)
    val paint = Paint().apply {
        color = ANNOTATION_PEN_ARGB
        style = Paint.Style.STROKE
        strokeWidth = AnnotationMath.penWidthOnImage(rectW, source.width)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isAntiAlias = true
    }
    for (stroke in strokes) {
        if (stroke.isEmpty()) continue
        val path = Path()
        val first = AnnotationMath.viewToImage(stroke[0].x, stroke[0].y, rectW, rectH, source.width, source.height)
        path.moveTo(first.first, first.second)
        if (stroke.size == 1) path.lineTo(first.first + 0.1f, first.second + 0.1f)
        for (p in stroke.drop(1)) {
            val m = AnnotationMath.viewToImage(p.x, p.y, rectW, rectH, source.width, source.height)
            path.lineTo(m.first, m.second)
        }
        canvas.drawPath(path, paint)
    }
    return out
}

/**
 * Full-screen annotation editor for the current attachment. Drawing is
 * freehand with the finger. Done (button top-right, or system back)
 * flattens strokes onto the image and saves over the same attachment
 * file, so the existing send path uploads the annotated version and
 * the thumbnail (reloaded by the caller) shows it. Recording lives in
 * the activity, untouched by this screen.
 */
@Composable
internal fun AnnotationEditorScreen(
    file: File,
    onDone: () -> Unit,
    onFailed: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var bitmap by remember(file) { mutableStateOf<Bitmap?>(null) }
    var strokes by remember(file) { mutableStateOf<List<List<Offset>>>(emptyList()) }
    var current by remember(file) { mutableStateOf<List<Offset>>(emptyList()) }
    var rectSize by remember { mutableStateOf(Offset.Zero) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(file) {
        bitmap = withContext(Dispatchers.IO) { runCatching { android.graphics.BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() }
    }
    fun done() {
        val src = bitmap
        if (saving) return
        if (src == null || (strokes.isEmpty() && current.isEmpty())) { onDone(); return }
        saving = true
        val all = if (current.isNotEmpty()) strokes + listOf(current) else strokes
        scope.launch {
            withContext(Dispatchers.IO) {
                val flat = flattenAnnotation(src, all, rectSize.x, rectSize.y)
                saveAttachmentBitmapFile(file, flat)
            }
            android.util.Log.i("MuseVoice", "annotationSaved strokes=${all.size}")
            onDone()
        }
    }
    // Sole Back handler while the editor is open (the recording
    // screen's handler is disabled then): Back saves and closes
    // only this editor; the attachment and recording are untouched.
    BackHandler { done() }

    Box(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
        val bmp = bitmap
        if (bmp != null) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val density = LocalDensity.current
                val containerW = with(density) { maxWidth.toPx() }
                val containerH = with(density) { maxHeight.toPx() }
                val rect = AnnotationMath.fitRect(containerW, containerH, bmp.width, bmp.height)
                rectSize = Offset(rect.width, rect.height)
                Box(
                    Modifier.offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                        .size(with(density) { rect.width.toDp() }, with(density) { rect.height.toDp() })
                ) {
                    Image(bitmap = bmp.asImageBitmap(), contentDescription = "Annotate attachment", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    ComposeCanvas(
                        Modifier.fillMaxSize().pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { pos -> current = listOf(pos) },
                                onDrag = { change, _ -> change.consume(); current = current + change.position },
                                onDragEnd = { if (current.isNotEmpty()) { strokes = strokes + listOf(current); current = emptyList() } },
                                onDragCancel = { current = emptyList() },
                            )
                        }
                    ) {
                        val all = if (current.isNotEmpty()) strokes + listOf(current) else strokes
                        for (stroke in all) {
                            if (stroke.size == 1) {
                                drawCircle(AnnotationPenColor, ANNOTATION_PEN_WIDTH_PX / 2f, stroke[0])
                            } else {
                                val path = androidx.compose.ui.graphics.Path().apply {
                                    moveTo(stroke[0].x, stroke[0].y)
                                    for (p in stroke.drop(1)) lineTo(p.x, p.y)
                                }
                                drawPath(path, AnnotationPenColor, style = Stroke(width = ANNOTATION_PEN_WIDTH_PX, cap = StrokeCap.Round, join = StrokeJoin.Round))
                            }
                        }
                    }
                }
            }
        } else {
            Text("Loading", color = Color.White, modifier = Modifier.align(Alignment.Center))
        }
        // Top control bar: Undo / Clear left, Done top-right.
        Row(Modifier.align(Alignment.TopStart).padding(8.dp).background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(16.dp))) {
            TextButton(onClick = { if (current.isNotEmpty()) current = emptyList() else if (strokes.isNotEmpty()) strokes = strokes.dropLast(1) }) { Text("Undo", color = Color.White) }
            TextButton(onClick = { strokes = emptyList(); current = emptyList() }) { Text("Clear", color = Color.White) }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(8.dp).background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(16.dp))) {
            TextButton(onClick = { done() }) { Text("Done", color = Color.White) }
        }
        Spacer(Modifier.size(0.dp))
    }
}

internal fun saveAttachmentBitmapFile(file: File, bitmap: Bitmap): Boolean = try {
    file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
    true
} catch (_: Exception) { false }
