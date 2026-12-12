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
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class PreviewCache(
    private val cacheDir: File? = null,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    maxBytes: Int = previewBudget() * 2 / 3,
    encodedMaxBytes: Int = previewBudget() * 2 / 3,
    private val diskMaxBytes: Long = 128L * 1024 * 1024,
    private val persistent: (PhotoLibrary) -> GalleryDiskCache.Account? = { null },
) {
    private data class Revision(val id: String, val revision: String, val account: GalleryDiskCache.Account?)
    private data class Key(
        val library: PhotoLibrary, val identity: Any, val size: PreviewSize, val smallThumbnail: Boolean = false,
    )

    private fun key(library: PhotoLibrary, photo: Photo, size: PreviewSize, smallThumbnail: Boolean = false): Key =
        Key(library, photo.previewRevision?.let { Revision(photo.id, it, persistent(library)) } ?: photo, size, smallThumbnail)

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
    private val downloadSlots = Semaphore(4)
    private val decodeSlots = Semaphore(4)
    private val posterSlot = Semaphore(1)
    private data class DiskEntry(val file: File, val bytes: Long)

    // The index belongs to the active gallery. No photo IDs or filenames are written to disk.
    private val diskEntries = LinkedHashMap<Key, DiskEntry>(16, 0.75f, true)
    private var diskBytes = 0L

    fun cached(library: PhotoLibrary, photo: Photo, size: PreviewSize, smallThumbnail: Boolean = false): Bitmap? =
        pool(size).bitmaps.get(key(library, photo, size, smallThumbnail))

    suspend fun warmThumbnail(library: PhotoLibrary, photo: Photo) = withContext(Dispatchers.IO) {
        val account = persistent(library) ?: return@withContext
        val key = key(library, photo, PreviewSize.Thumbnail)
        if (thumbnails.bitmaps.get(key) != null) return@withContext
        val bytes = account.readThumbnail(photo) ?: return@withContext
        val bitmap = decodePreview(bytes, THUMBNAIL_SIZE) ?: return@withContext
        currentCoroutineContext().ensureActive()
        thumbnails.encoded.put(key, bytes)
        thumbnails.bitmaps.put(key, bitmap)
    }

    suspend fun load(
        library: PhotoLibrary, photo: Photo, size: PreviewSize, smallThumbnail: Boolean = false,
    ): Bitmap? {
        val key = key(library, photo, size, smallThumbnail)
        val account = if (size == PreviewSize.Thumbnail && photo.previewRevision != null) persistent(library) else null
        val pool = pool(size)
        val flight = synchronized(lock) {
            pool.bitmaps.get(key)?.let { return it }
            flights.getOrPut(key) {
                val entry = Flight()
                entry.task = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        Result.success(fetch(key, photo, pool, entry, account))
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

    fun remove(library: PhotoLibrary, photo: Photo) {
        val files = synchronized(lock) {
            val thumbnail = key(library, photo, PreviewSize.Thumbnail)
            val detail = key(library, photo, PreviewSize.Detail)
            thumbnails.encoded.remove(thumbnail)
            details.encoded.remove(detail)
            listOf(thumbnail, thumbnail.copy(smallThumbnail = true), detail).forEach { key ->
                flights.remove(key)?.task?.cancel()
                pool(key.size).bitmaps.remove(key)
            }
            listOfNotNull(forgetDiskEntry(thumbnail))
        }
        deleteFiles(files)
    }

    fun clear() {
        val files = synchronized(lock) {
            val tasks = flights.values.map(Flight::task)
            flights.clear()
            tasks.forEach { it.cancel() }
            listOf(thumbnails, details).forEach {
                it.bitmaps.evictAll()
                it.encoded.evictAll()
            }
            diskEntries.values.map(DiskEntry::file).also {
                diskEntries.clear()
                diskBytes = 0
            }
        }
        deleteFiles(files)
    }

    private fun deleteFiles(files: List<File>) {
        if (files.isEmpty()) return
        // Cache cleanup must still finish after its ViewModel has been cleared.
        scope.launch(Dispatchers.IO + NonCancellable) { files.forEach(File::delete) }
    }

    private fun pool(size: PreviewSize) = if (size == PreviewSize.Thumbnail) thumbnails else details

    private suspend fun fetch(
        key: Key, photo: Photo, pool: Pool, flight: Flight, account: GalleryDiskCache.Account?,
    ): Bitmap? {
        val (library, _, size, smallThumbnail) = key
        val sourceKey = key.copy(smallThumbnail = false)
        val limit = when {
            smallThumbnail -> 96
            size == PreviewSize.Thumbnail -> THUMBNAIL_SIZE
            else -> 1600
        }
        val stored = pool.encoded.get(sourceKey)
        val persistentBytes = if (stored == null) account?.readThumbnail(photo) else null
        val diskEntry = if (stored == null && account == null && size == PreviewSize.Thumbnail) {
            synchronized(lock) { diskEntries[sourceKey] }
        } else null
        val localBytes = stored ?: persistentBytes ?: diskEntry?.let { readThumbnail(it.file) }
        val localBitmap = localBytes?.let { decodePreview(it, limit) }
        if (persistentBytes != null && localBitmap == null) account?.removeThumbnail(photo)
        if (diskEntry != null && localBitmap == null) {
            synchronized(lock) {
                if (diskEntries[sourceKey] === diskEntry) forgetDiskEntry(sourceKey) else null
            }?.delete()
        }
        val fetched = if (localBitmap == null) downloadSlots.withPermit {
            val bytes = try {
                library.preview(photo, size)
            } catch (failure: AppleFailure) {
                if (!photo.isVideo || failure.phase != ApplePhase.Media) throw failure
                null
            }
            bytes?.let { it to decodePreview(it, limit) }
        } else null
        val bytes = if (localBitmap != null) localBytes else fetched?.first
        val poster = if (localBitmap == null && fetched == null && photo.isVideo && library is VideoLibrary && cacheDir != null) {
            posterSlot.withPermit { loadPoster(library, photo, limit, cacheDir) }
        } else null
        val bitmap = localBitmap ?: fetched?.second ?: poster
        currentCoroutineContext().ensureActive()
        if (bitmap == null) return null

        val shouldSave = size == PreviewSize.Thumbnail && localBitmap == null &&
            (!smallThumbnail || (bytes != null && bytes.size <= MAX_THUMBNAIL_BYTES))
        if (account != null && shouldSave) {
            val encoded = bytes?.takeIf { it.size <= GalleryDiskCache.MAX_BYTES } ?: encodeThumbnail(bitmap)
            if (encoded != null && synchronized(lock) { flights[key] === flight }) {
                account.writeThumbnail(photo, encoded)
            }
        }
        val staged = if (account == null && size == PreviewSize.Thumbnail &&
            (shouldSave || diskEntry == null && stored != null && !smallThumbnail)
        ) {
            stageThumbnail(bytes, bitmap)
        } else null
        var committed = false
        try {
            currentCoroutineContext().ensureActive()
            val obsolete = synchronized(lock) {
                if (flights[key] !== flight) return null
                if (bytes != null && bytes.size <= pool.encoded.maxSize()) pool.encoded.put(sourceKey, bytes)
                pool.bitmaps.put(key, bitmap)
                if (staged == null) emptyList() else {
                    val evicted = storeDiskEntry(sourceKey, staged)
                    committed = true
                    evicted
                }
            }
            obsolete.forEach(File::delete)
            return bitmap
        } finally {
            if (!committed) staged?.file?.delete()
        }
    }

    private fun readThumbnail(file: File): ByteArray? = try {
        file.readBytes()
    } catch (_: IOException) {
        null
    }

    private fun encodeThumbnail(bitmap: Bitmap): ByteArray? {
        val output = java.io.ByteArrayOutputStream()
        val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        return if (bitmap.compress(format, 85, output)) output.toByteArray() else null
    }

    private fun stageThumbnail(bytes: ByteArray?, bitmap: Bitmap): DiskEntry? {
        val directory = cacheDir ?: return null
        if (diskMaxBytes == 0L) return null
        var staged: File? = null
        var retained = false
        try {
            val file = File.createTempFile(THUMBNAIL_PREFIX, ".cache", directory).also { staged = it }
            val saved = file.outputStream().buffered().use { output ->
                if (bytes != null && bytes.size <= MAX_THUMBNAIL_BYTES) {
                    output.write(bytes)
                    true
                } else {
                    val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                    bitmap.compress(format, 85, output)
                }
            }
            val length = file.length()
            if (!saved || length !in 1..minOf(MAX_THUMBNAIL_BYTES.toLong(), diskMaxBytes)) return null
            retained = true
            return DiskEntry(file, length)
        } catch (_: IOException) {
            return null
        } finally {
            if (!retained) staged?.delete()
        }
    }

    // Access and accounting stay under the preview lock. Disk I/O stays outside it.
    private fun forgetDiskEntry(key: Key): File? = diskEntries.remove(key)?.let { entry ->
        diskBytes -= entry.bytes
        entry.file
    }

    private fun storeDiskEntry(key: Key, entry: DiskEntry): List<File> = buildList {
        forgetDiskEntry(key)?.let(::add)
        diskEntries[key] = entry
        diskBytes += entry.bytes
        val entries = diskEntries.values.iterator()
        while (diskBytes > diskMaxBytes || diskEntries.size > MAX_DISK_ENTRIES) {
            val oldest = entries.next()
            entries.remove()
            diskBytes -= oldest.bytes
            add(oldest.file)
        }
    }

    private suspend fun decodePreview(bytes: ByteArray, limit: Int): Bitmap? =
        decodeSlots.withPermit { withContext(Dispatchers.Default) { decode(bytes, limit) } }

    private suspend fun loadPoster(library: VideoLibrary, photo: Photo, limit: Int, directory: File): Bitmap? {
        val clip = File.createTempFile("gphoto-poster-", ".mp4", directory)
        try {
            if (!clip.outputStream().buffered().use { library.video(photo, VideoPurpose.Poster, it) }) return null
            currentCoroutineContext().ensureActive()
            return videoPoster(clip, limit)
        } catch (_: VideoLimitExceeded) {
            return null
        } finally {
            clip.delete()
        }
    }

    private fun decode(bytes: ByteArray, limit: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > limit) sample *= 2
        options.inSampleSize = sample
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    companion object {
        const val THUMBNAIL_PREFIX = "gphoto-thumb-"
        private const val THUMBNAIL_SIZE = 320
        private const val MAX_THUMBNAIL_BYTES = 256 * 1024
        private const val MAX_DISK_ENTRIES = 2_500
    }
}

private fun previewBudget(): Int =
    (Runtime.getRuntime().maxMemory() / 8).coerceIn(3L * 1024 * 1024, 32L * 1024 * 1024).toInt()
