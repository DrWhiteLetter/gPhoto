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
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class PreviewCache(
    private val cacheDir: File? = null,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    maxBytes: Int = previewBudget() * 2 / 3,
    encodedMaxBytes: Int = previewBudget() * 2 / 3,
) {
    // A refreshed listing creates new photo instances, even when stable asset IDs match.
    private data class Key(val library: PhotoLibrary, val photo: Photo, val size: PreviewSize)

    private class Pool(bitmapBudget: Int, encodedBudget: Int) {
        val bitmaps = object : LruCache<Key, Bitmap>(bitmapBudget) {
            override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
        }
        val encoded = object : LruCache<Key, ByteArray>(encodedBudget) {
            override fun sizeOf(key: Key, value: ByteArray) = value.size
        }
    }

    private class Flight {
        lateinit var task: Deferred<Result<Bitmap?>>
        var readers = 0
    }

    private val thumbnails = Pool(maxBytes, encodedMaxBytes)
    private val details = Pool(previewBudget() / 3, previewBudget() / 3)
    private val lock = Any()
    private val flights = mutableMapOf<Key, Flight>()
    private val loadSlots = Semaphore(4)
    private val posterSlot = Semaphore(1)

    fun cached(library: PhotoLibrary, photo: Photo, size: PreviewSize): Bitmap? =
        pool(size).bitmaps.get(Key(library, photo, size))

    suspend fun load(library: PhotoLibrary, photo: Photo, size: PreviewSize): Bitmap? {
        val key = Key(library, photo, size)
        val pool = pool(size)
        val flight = synchronized(lock) {
            pool.bitmaps.get(key)?.let { return it }
            flights.getOrPut(key) {
                val entry = Flight()
                entry.task = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        Result.success(loadSlots.withPermit { fetch(key, pool, entry) })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                }
                entry
            }.also { it.readers++ }
        }
        return try {
            flight.task.await().getOrThrow()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (synchronized(lock) { flights[key] === flight }) throw cancelled
            null
        } finally {
            synchronized(lock) {
                if (--flight.readers == 0 && flights[key] === flight) {
                    flights.remove(key)
                    flight.task.cancel()
                }
            }
        }
    }

    fun remove(library: PhotoLibrary, photo: Photo) = synchronized(lock) {
        PreviewSize.entries.forEach { size ->
            val key = Key(library, photo, size)
            flights.remove(key)?.task?.cancel()
            pool(size).apply {
                bitmaps.remove(key)
                encoded.remove(key)
            }
        }
    }

    fun clear() = synchronized(lock) {
        val tasks = flights.values.map(Flight::task)
        flights.clear()
        tasks.forEach { it.cancel() }
        listOf(thumbnails, details).forEach {
            it.bitmaps.evictAll()
            it.encoded.evictAll()
        }
    }

    private fun pool(size: PreviewSize) = if (size == PreviewSize.Thumbnail) thumbnails else details

    private suspend fun fetch(key: Key, pool: Pool, flight: Flight): Bitmap? {
        val (library, photo, size) = key
        val stored = pool.encoded.get(key)
        val bytes = stored ?: try {
            library.preview(photo, size)
        } catch (failure: AppleFailure) {
            if (!photo.isVideo || failure.phase != ApplePhase.Media) throw failure
            null
        }
        val bitmap = if (bytes != null) {
            withContext(Dispatchers.Default) { decode(bytes, size) }
        } else if (photo.isVideo && library is VideoLibrary && cacheDir != null) {
            posterSlot.withPermit { loadPoster(library, photo, size, cacheDir) }
        } else null
        currentCoroutineContext().ensureActive()
        return synchronized(lock) {
            if (flights[key] !== flight || bitmap == null) return@synchronized null
            if (stored == null && bytes != null) pool.encoded.put(key, bytes)
            pool.bitmaps.put(key, bitmap)
            bitmap
        }
    }

    private suspend fun loadPoster(library: VideoLibrary, photo: Photo, size: PreviewSize, directory: File): Bitmap? {
        val clip = File.createTempFile("gphoto-poster-", ".mp4", directory)
        try {
            if (!clip.outputStream().buffered().use { library.video(photo, VideoPurpose.Poster, it) }) return null
            currentCoroutineContext().ensureActive()
            return videoPoster(clip, previewLimit(size))
        } catch (_: VideoLimitExceeded) {
            return null
        } finally {
            clip.delete()
        }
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

private fun previewBudget(): Int =
    (Runtime.getRuntime().maxMemory() / 8).coerceIn(3L * 1024 * 1024, 32L * 1024 * 1024).toInt()
