package com.gphoto

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.ByteArrayOutputStream

/** Receives only a bounded, already fetched video rendition. */
internal fun videoPoster(bytes: ByteArray, limit: Int): ByteArray? {
    val source = object : MediaDataSource() {
        override fun getSize() = bytes.size.toLong()
        override fun close() = Unit

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position < 0 || position >= bytes.size) return -1
            val start = position.toInt()
            val count = minOf(size, bytes.size - start)
            bytes.copyInto(buffer, offset, start, start + count)
            return count
        }
    }
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(source)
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
        return try {
            ByteArrayOutputStream().use { image ->
                if (frame.compress(Bitmap.CompressFormat.JPEG, 85, image)) image.toByteArray() else null
            }
        } finally {
            frame.recycle()
        }
    } catch (_: RuntimeException) {
        return null
    } finally {
        retriever.release()
    }
}
