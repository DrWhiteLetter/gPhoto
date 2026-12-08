package com.gphoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class PreviewCache(maxBytes: Int = 32 * 1024 * 1024) {
    // A refreshed listing creates new photo instances, even when stable asset IDs match.
    private data class Key(val library: PhotoLibrary, val photo: Photo, val size: PreviewSize)

    private val entries = object : LruCache<Key, Bitmap>(maxBytes) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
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
            synchronized(entries) {
                if (current != generation) return null
                entries.get(key)?.let { return it }
            }
            val bytes = library.preview(photo, size) ?: return null
            val bitmap = withContext(Dispatchers.Default) { decode(bytes, size) } ?: return null
            synchronized(entries) {
                if (current != generation) return null
                entries.put(key, bitmap)
            }
            bitmap
        }
    }

    fun remove(library: PhotoLibrary, photo: Photo) = synchronized(entries) {
        generation++
        PreviewSize.entries.forEach { entries.remove(Key(library, photo, it)) }
    }

    fun clear() = synchronized(entries) {
        generation++
        entries.evictAll()
    }

    private fun decode(bytes: ByteArray, size: PreviewSize): Bitmap? {
        val limit = if (size == PreviewSize.Thumbnail) 480 else 1600
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > limit) sample *= 2
        options.inSampleSize = sample
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
