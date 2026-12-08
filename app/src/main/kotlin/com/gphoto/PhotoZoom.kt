package com.gphoto

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize

@Stable
internal class PhotoZoom {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    val isZoomed get() = scale > 1f

    fun transform(
        viewport: IntSize, image: IntSize, focus: Offset, pan: Offset, factor: Float,
    ) {
        if (viewport.width == 0 || viewport.height == 0 || !factor.isFinite() || factor <= 0f) return
        val next = (scale * factor).coerceIn(1f, 5f)
        if (next == 1f) {
            offset = Offset.Zero
        } else {
            val fit = minOf(viewport.width.toFloat() / image.width, viewport.height.toFloat() / image.height)
            val limitX = ((image.width * fit * next - viewport.width) / 2f).coerceAtLeast(0f)
            val limitY = ((image.height * fit * next - viewport.height) / 2f).coerceAtLeast(0f)
            val anchor = focus - Offset(viewport.width / 2f, viewport.height / 2f)
            val moved = anchor + (offset - anchor) * (next / scale) + pan
            offset = Offset(moved.x.coerceIn(-limitX, limitX), moved.y.coerceIn(-limitY, limitY))
        }
        scale = next
    }
}

@Composable
internal fun ZoomablePhoto(bitmap: Bitmap, description: String?, zoom: PhotoZoom) {
    val image = IntSize(bitmap.width, bitmap.height)
    Box(
        Modifier.fillMaxSize().clipToBounds().pointerInput(zoom, image) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var transforming = zoom.isZoomed
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    transforming = transforming || event.changes.count { it.pressed } > 1
                    if (transforming) {
                        val focus = event.calculateCentroid(useCurrent = false)
                        if (focus != Offset.Unspecified) {
                            zoom.transform(size, image, focus, event.calculatePan(), event.calculateZoom())
                        }
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            }
        },
    ) {
        Image(
            bitmap.asImageBitmap(), description,
            Modifier.fillMaxSize().graphicsLayer {
                scaleX = zoom.scale
                scaleY = zoom.scale
                translationX = zoom.offset.x
                translationY = zoom.offset.y
            },
            contentScale = ContentScale.Fit,
        )
    }
}
