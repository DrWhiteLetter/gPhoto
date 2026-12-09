package com.gphoto

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.core.graphics.scale
import java.io.File

/** Receives only a bounded, already fetched video rendition. */
internal fun videoPoster(file: File, limit: Int): Bitmap? = file.inputStream().use { input ->
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(input.fd)
        val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
        val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
        if (width <= 0 || height <= 0) return null
        val scale = minOf(1.0, limit.toDouble() / maxOf(width, height))
        val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        val frame = if (Build.VERSION.SDK_INT >= 27) {
            retriever.getScaledFrameAtTime(-1, option, (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1))
        } else {
            if (width.toLong() * height > 8_000_000) return null
            retriever.getFrameAtTime(-1, option)
        } ?: return null
        if (maxOf(frame.width, frame.height) <= limit) frame else {
            val ratio = limit.toFloat() / maxOf(frame.width, frame.height)
            frame.scale(
                (frame.width * ratio).toInt().coerceAtLeast(1),
                (frame.height * ratio).toInt().coerceAtLeast(1),
            ).also { frame.recycle() }
        }
    } catch (_: RuntimeException) {
        return null
    } finally {
        retriever.release()
    }
}
