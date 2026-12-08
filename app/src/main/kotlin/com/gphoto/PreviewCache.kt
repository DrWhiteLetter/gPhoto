package com.gphoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.gphoto.core.AppleFailure
import com.gphoto.core.ApplePhase
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import com.gphoto.core.VideoLibrary
import com.gphoto.core.VideoLimitExceeded
import com.gphoto.core.VideoPurpose
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class PreviewCache(maxBytes: Int = 32 * 1024 * 1024, encodedMaxBytes: Int = 32 * 1024 * 1024) {
    // A refreshed listing creates new photo instances, even when stable asset IDs match.
    private data class Key(val library: PhotoLibrary, val photo: Photo, val size: PreviewSize)

    private val entries = object : LruCache<Key, Bitmap>(maxBytes) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    private val encoded = object : LruCache<Key, ByteArray>(encodedMaxBytes) {
        override fun sizeOf(key: Key, value: ByteArray) = value.size
    }
    private val loadSlots = Semaphore(4)
    private var generation = 0L

    fun cached(library: PhotoLibrary, photo: Photo, size: PreviewSize): Bitmap? =
        entries.get(Key(library, photo, size))

    suspend fun load(library: PhotoLibrary, photo: Photo, size: PreviewSize): Bitmap? {
        val key = Key(library, photo, size)
        val current = synchronized(entries) {
            entries.get(key)?.let { return it }
            generation
        }
        return loadSlots.withPermit {
            val stored = synchronized(entries) {
                if (current != generation) return null
                entries.get(key)?.let { return it }
                encoded.get(key)
            }
            val bytes = stored ?: loadBytes(library, photo, size) ?: return null
            val bitmap = withContext(Dispatchers.Default) { decode(bytes, size) } ?: return null
            synchronized(entries) {
                if (current != generation) return null
                if (stored == null) encoded.put(key, bytes)
                entries.put(key, bitmap)
            }
            bitmap
        }
    }

    fun remove(library: PhotoLibrary, photo: Photo) = synchronized(entries) {
        generation++
        PreviewSize.entries.forEach {
            val key = Key(library, photo, it)
            entries.remove(key)
            encoded.remove(key)
        }
    }

    fun clear() = synchronized(entries) {
        generation++
        entries.evictAll()
        encoded.evictAll()
    }

    private suspend fun loadBytes(library: PhotoLibrary, photo: Photo, size: PreviewSize): ByteArray? {
        val still = try {
            library.preview(photo, size)
        } catch (failure: AppleFailure) {
            if (!photo.isVideo || failure.phase != ApplePhase.Media) throw failure
            null
        }
        if (still != null || !photo.isVideo || library !is VideoLibrary) return still
        val clip = ByteArrayOutputStream()
        val available = try {
            library.video(photo, VideoPurpose.Poster, clip)
        } catch (_: VideoLimitExceeded) {
            false
        }
        return if (available) withContext(Dispatchers.Default) { videoPoster(clip.toByteArray(), previewLimit(size)) } else null
    }

    private fun previewLimit(size: PreviewSize) = if (size == PreviewSize.Thumbnail) 320 else 1600

    private fun decode(bytes: ByteArray, size: PreviewSize): Bitmap? {
        val limit = previewLimit(size)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > limit) sample *= 2
        options.inSampleSize = sample
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
