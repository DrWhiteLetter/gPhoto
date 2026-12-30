package com.gphoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.core.graphics.scale
import com.gphoto.core.AppleFailure
import com.gphoto.core.ApplePhase
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PhotoThumbnail
import com.gphoto.core.PreviewSize
import com.gphoto.core.SizedPhotoThumbnails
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The visible tile owns the retry delay. Offscreen prefetch and detail requests stay single-shot. */
internal suspend fun <T> retryGalleryPreview(
    pause: suspend (Long) -> Unit = { delay(it) }, load: suspend () -> T,
): T {
    var retries = 0
    while (true) {
        try {
            return load()
        } catch (failure: AppleFailure) {
            val transient = when (failure.reason) {
                FailureReason.Network -> failure.httpStatus == null
                FailureReason.ServiceUnavailable -> failure.httpStatus in 500..599
                else -> false
            }
            if (!transient || retries == 3) throw failure
            pause(500L shl retries++)
            currentCoroutineContext().ensureActive()
        }
    }
}

internal enum class ThumbnailSize(val pixels: Int) {
    Compact(96), Small(192), Standard(320), Large(480);

    companion object {
        fun forEdge(pixels: Int): ThumbnailSize = entries.firstOrNull { it.pixels >= pixels } ?: Large
    }
}

internal data class ThumbnailRequest(val photo: Photo, val size: ThumbnailSize)

internal class PreviewCache(
    private val cacheDir: File? = null,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    maxBytes: Int = bitmapBudget(),
    encodedMaxBytes: Int = previewBudget() * 2 / 3,
    private val diskMaxBytes: Long = 128L * 1024 * 1024,
    private val persistent: (PhotoLibrary) -> GalleryDiskCache.Account? = { null },
) {
    private data class Revision(val id: String, val revision: String, val account: GalleryDiskCache.Account?)
    private data class Key(
        val library: PhotoLibrary, val identity: Any, val size: PreviewSize, val thumbnail: ThumbnailSize?,
    )

    private fun key(
        library: PhotoLibrary, photo: Photo, size: PreviewSize, thumbnail: ThumbnailSize = ThumbnailSize.Standard,
    ): Key = Key(
        library, photo.previewRevision?.let { Revision(photo.id, it, persistent(library)) } ?: photo, size,
        thumbnail.takeIf { size == PreviewSize.Thumbnail },
    )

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
        @Volatile var lookahead = false
        var readers = 0
    }

    private val thumbnails = Pool(maxBytes, encodedMaxBytes)
    private val details = Pool(previewBudget() / 3, previewBudget() / 3)
    private val lock = Any()
    private val switchBitmaps = object : LruCache<Key, Bitmap>((maxBytes / 4).coerceIn(1, 8 * 1024 * 1024)) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    private var switchKeys = emptySet<Key>()
    private val flights = mutableMapOf<Key, Flight>()
    // One writer, bounded backlog. Avoid holding the preview lock for compression or disk I/O.
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private val writeSlots = Semaphore(12)
    private val writes = mutableMapOf<Job, Key>()
    // Tiles that just became visible go first. Older requests have often left the screen by now.
    private val pendingDecodes = LatestFirstGate(12)
    private val downloadSlots = LatestFirstGate(DOWNLOAD_SLOTS)
    private val decodeSlots = Semaphore(4)
    private val posterSlot = Semaphore(1)
    private val preheatSlot = Semaphore(1)
    private class DiskEntry(val file: File, val bytes: Long, var access: Long)

    // The index belongs to the active gallery. No photo IDs or filenames are written to disk.
    private val diskEntries = mutableMapOf<Key, DiskEntry>()
    // Asynchronous writes can finish after a more recent read. Order by access, not completion.
    private val diskAccess = java.util.TreeMap<Long, Key>()
    private var accessSequence = 0L
    private var diskBytes = 0L

    fun cached(
        library: PhotoLibrary, photo: Photo, size: PreviewSize, thumbnail: ThumbnailSize = ThumbnailSize.Standard,
    ): Bitmap? = cached(key(library, photo, size, thumbnail))

    private fun cached(key: Key): Bitmap? = switchBitmaps.get(key) ?: pool(key.size).bitmaps.get(key)

    fun cachedThumbnail(library: PhotoLibrary, photo: Photo): Bitmap? =
        ThumbnailSize.entries.asReversed().firstNotNullOfOrNull { cached(library, photo, PreviewSize.Thumbnail, it) }

    fun retainViewport(library: PhotoLibrary, photos: List<Photo>) = synchronized(lock) {
        switchKeys = photos.take(48).flatMap { photo ->
            ThumbnailSize.entries.map { key(library, photo, PreviewSize.Thumbnail, it) }
        }.toSet()
        switchBitmaps.snapshot().keys.filterNot { it in switchKeys }.forEach(switchBitmaps::remove)
        for (key in switchKeys) thumbnails.bitmaps.get(key)?.let { switchBitmaps.put(key, it) }
    }

    suspend fun prepareGridSwitch(library: PhotoLibrary, requests: List<ThumbnailRequest>) = withContext(Dispatchers.Default) {
        for ((photo, size) in requests) {
            currentCoroutineContext().ensureActive()
            val key = key(library, photo, PreviewSize.Thumbnail, size)
            if (synchronized(lock) { key !in switchKeys || cached(key) != null }) continue
            val source = cachedThumbnail(library, photo) ?: continue
            val edge = maxOf(source.width, source.height)
            if (edge < size.pixels) continue
            val scale = size.pixels.toFloat() / edge
            val resized = if (edge == size.pixels) source else source.scale(
                (source.width * scale).roundToInt().coerceAtLeast(1),
                (source.height * scale).roundToInt().coerceAtLeast(1), true,
            )
            synchronized(lock) {
                if (key in switchKeys && cached(key) == null) switchBitmaps.put(key, resized)
            }
        }
    }

    suspend fun preheat(library: PhotoLibrary, requests: List<ThumbnailRequest>) = preheatSlot.withPermit {
        loadPreviewBatch(library, requests)
    }

    // Never start a network request on the critical path of a grid switch.
    suspend fun warmSwitchWindow(library: PhotoLibrary, photos: List<Photo>) = withContext(Dispatchers.IO) {
        if (persistent(library) == null) return@withContext
        val edge = ThumbnailSize.Compact.pixels
        val limit = minOf(photos.size, thumbnails.bitmaps.maxSize() / (2 * edge * edge * 4))
        repeat(minOf(limit, PREHEAT_WORKERS)) { worker ->
            launch {
                for (i in worker until limit step PREHEAT_WORKERS) {
                    currentCoroutineContext().ensureActive()
                    val photo = photos[i]
                    if (!photo.isVideo && photo.previewRevision != null) {
                        warmThumbnail(library, photo, compact = true)
                    }
                }
            }
        }
    }

    private suspend fun loadPreviewBatch(
        library: PhotoLibrary, requests: List<ThumbnailRequest>,
    ) {
        coroutineScope {
            repeat(minOf(requests.size, PREHEAT_WORKERS)) { worker ->
                launch {
                    for (index in worker until requests.size step PREHEAT_WORKERS) {
                        val (photo, size) = requests[index]
                        if (photo.isVideo || cached(library, photo, PreviewSize.Thumbnail, size) != null) continue
                        try {
                            load(library, photo, PreviewSize.Thumbnail, size, lookahead = true)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // A failed lookahead gets a fresh attempt when the photo becomes visible.
                        }
                    }
                }
            }
        }
    }

    suspend fun warmThumbnail(library: PhotoLibrary, photo: Photo, compact: Boolean = false) = withContext(Dispatchers.IO) {
        val account = persistent(library) ?: return@withContext
        if (cachedThumbnail(library, photo) != null) return@withContext
        val key = key(library, photo, PreviewSize.Thumbnail)
        val variants = if (compact) listOf(ThumbnailSize.Compact, ThumbnailSize.Small, null, ThumbnailSize.Standard, ThumbnailSize.Large)
            else listOf(ThumbnailSize.Small, ThumbnailSize.Compact, null, ThumbnailSize.Standard, ThumbnailSize.Large)
        val (retained, bytes) = variants.firstNotNullOfOrNull { variant ->
            val candidate = key.copy(thumbnail = variant)
            (thumbnails.encoded.get(candidate) ?: account.readThumbnail(photo, variant))?.let { candidate to it }
        } ?: return@withContext
        val size = if (compact) ThumbnailSize.Compact else retained.thumbnail ?: ThumbnailSize.Standard
        val bitmap = decodePreview(bytes, size.pixels, exact = true) ?: return@withContext
        currentCoroutineContext().ensureActive()
        thumbnails.encoded.put(retained, bytes)
        thumbnails.bitmaps.put(key.copy(thumbnail = size), bitmap)
    }

    /** Decode the best stored size. With [onlySmaller], leave a sufficient local size to the regular load. */
    suspend fun localThumbnail(
        library: PhotoLibrary, photo: Photo, wanted: ThumbnailSize, onlySmaller: Boolean,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val account = persistent(library) ?: return@withContext null
        val base = key(library, photo, PreviewSize.Thumbnail)
        fun stored(size: ThumbnailSize?) =
            thumbnails.encoded.get(base.copy(thumbnail = size)) != null || account.hasThumbnail(photo, size)
        val sufficient = ThumbnailSize.entries.filter { it >= wanted } + null
        val smaller = ThumbnailSize.entries.filter { it < wanted }.asReversed()
        if (onlySmaller && sufficient.any(::stored)) return@withContext null
        for (variant in if (onlySmaller) smaller else sufficient + smaller) {
            val source = base.copy(thumbnail = variant)
            val bytes = thumbnails.encoded.get(source) ?: account.readThumbnail(photo, variant) ?: continue
            val size = if (variant == null || variant > wanted) wanted else variant
            val bitmap = decodePreview(bytes, size.pixels, exact = true) ?: continue
            currentCoroutineContext().ensureActive()
            thumbnails.encoded.put(source, bytes)
            thumbnails.bitmaps.put(base.copy(thumbnail = size), bitmap)
            return@withContext bitmap
        }
        null
    }

    /** Stored previews decode quickly, so give the memory back while the app is in the background. */
    fun trimMemory() {
        listOf(thumbnails, details).forEach {
            it.bitmaps.evictAll()
            it.encoded.evictAll()
        }
    }

    suspend fun load(
        library: PhotoLibrary, photo: Photo, size: PreviewSize, thumbnail: ThumbnailSize = ThumbnailSize.Standard,
        lookahead: Boolean = false,
    ): Bitmap? {
        val key = key(library, photo, size, thumbnail)
        val account = if (size == PreviewSize.Thumbnail && photo.previewRevision != null) persistent(library) else null
        val pool = pool(size)
        val flight = synchronized(lock) {
            cached(key)?.let { return it }
            flights.getOrPut(key) {
                val entry = Flight().also { it.lookahead = lookahead }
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
            }.also {
                it.readers++
                if (!lookahead) it.lookahead = false
            }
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
            val thumbnail = key(library, photo, PreviewSize.Thumbnail).copy(thumbnail = null)
            val detail = key(library, photo, PreviewSize.Detail)
            // Deleting an asset also invalidates work started for an earlier revision.
            fun sameAsset(candidate: Key): Boolean {
                if (candidate.library !== library) return false
                return when (val identity = candidate.identity) {
                    is Revision -> identity.id == photo.id
                    is Photo -> identity.id == photo.id
                    else -> false
                }
            }
            val variants = buildSet {
                add(thumbnail)
                add(detail)
                ThumbnailSize.entries.forEach { add(thumbnail.copy(thumbnail = it)) }
                flights.keys.filterTo(this, ::sameAsset)
                writes.values.filterTo(this, ::sameAsset)
            }
            writes.filterValues(::sameAsset).keys.forEach { it.cancel() }
            variants.forEach { key ->
                flights.remove(key)?.task?.cancel()
                pool(key.size).bitmaps.remove(key)
                pool(key.size).encoded.remove(key)
                switchBitmaps.remove(key)
            }
            switchKeys = switchKeys - variants
            variants.mapNotNull(::forgetDiskEntry)
        }
        deleteFiles(files)
    }

    fun clear() {
        val files = synchronized(lock) {
            writes.keys.toList().forEach { it.cancel() }
            val tasks = flights.values.map(Flight::task)
            flights.clear()
            switchKeys = emptySet()
            switchBitmaps.evictAll()
            tasks.forEach { it.cancel() }
            listOf(thumbnails, details).forEach {
                it.bitmaps.evictAll()
                it.encoded.evictAll()
            }
            diskEntries.values.map(DiskEntry::file).also {
                diskEntries.clear()
                diskAccess.clear()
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
        val (library, _, size, thumbnail) = key
        val genericKey = key.copy(thumbnail = null)
        val limit = thumbnail?.pixels ?: 1600
        val keepSmallVariant = thumbnail == ThumbnailSize.Compact || thumbnail == ThumbnailSize.Small
        val candidates = if (thumbnail == null) listOf(key) else listOf(key, genericKey) +
            ThumbnailSize.entries.filter { it.pixels > limit }.map { key.copy(thumbnail = it) }
        val exact = pool.encoded.get(key)?.let { key to it }
        val exactOnDisk = if (exact == null && keepSmallVariant && account != null) {
            account.readThumbnail(photo, thumbnail)?.let { bytes ->
                val bitmap = decodePreview(bytes, limit, exact = true)
                if (bitmap == null) account.removeThumbnail(photo, thumbnail)
                bitmap?.let { bytes to it }
            }
        } else null
        val stored = exact ?: if (exactOnDisk == null) candidates.drop(1).firstNotNullOfOrNull { candidate ->
            pool.encoded.get(candidate)?.let { candidate to it }
        } else null
        val persistentBytes = exactOnDisk?.let { key to it.first } ?: if (stored == null && account != null) {
            val diskCandidates = if (keepSmallVariant) candidates.drop(1) else candidates
            diskCandidates.firstNotNullOfOrNull { candidate ->
                account.readThumbnail(photo, candidate.thumbnail)?.let { candidate to it }
            }
        } else null
        val disk = if (stored == null && account == null && thumbnail != null) {
            synchronized(lock) {
                candidates.firstNotNullOfOrNull { candidate ->
                    diskEntries[candidate]?.let { entry ->
                        diskAccess.remove(entry.access)
                        entry.access = ++accessSequence
                        diskAccess[entry.access] = candidate
                        candidate to entry
                    }
                }
            }
        } else null
        val local = stored ?: persistentBytes ?: disk?.let { (candidate, entry) ->
            readThumbnail(entry.file)?.let { candidate to it }
        }
        val localBitmap = exactOnDisk?.second ?: local?.second?.let { decodePreview(it, limit, exact = thumbnail != null) }
        if (stored != null && localBitmap == null) pool.encoded.remove(stored.first)
        if (persistentBytes != null && localBitmap == null) account?.removeThumbnail(photo, persistentBytes.first.thumbnail)
        if (disk != null && localBitmap == null) {
            val (diskKey, diskEntry) = disk
            synchronized(lock) {
                if (diskEntries[diskKey] === diskEntry) forgetDiskEntry(diskKey) else null
            }?.delete()
        }
        // Lookahead leaves room for visible tiles until one of them asks for the same photo.
        while (localBitmap == null && flight.lookahead && downloadSlots.available <= DOWNLOAD_SLOTS - PREHEAT_WORKERS) delay(25)
        val fetched = if (localBitmap == null) pendingDecodes.withPermit {
            val preview = downloadSlots.withPermit {
                try {
                    if (thumbnail != null && library is SizedPhotoThumbnails) library.thumbnail(photo, limit)
                    else library.preview(photo, size)?.let { PhotoThumbnail(it) }
                } catch (failure: AppleFailure) {
                    if (!photo.isVideo || failure.phase != ApplePhase.Media) throw failure
                    null
                }
            }
            preview?.let { it to decodePreview(it.bytes, limit, exact = thumbnail != null) }
        } else null
        val bytes = if (localBitmap != null) local?.second else fetched?.first?.bytes
        val sourceKey = if (localBitmap != null) local?.first ?: genericKey
        else if (fetched?.first?.scaledToRequest == true) key else genericKey
        val poster = if (localBitmap == null && fetched == null && photo.isVideo && library is VideoLibrary && cacheDir != null) {
            posterSlot.withPermit { loadPoster(library, photo, limit, cacheDir) }
        } else null
        val bitmap = localBitmap ?: fetched?.second ?: poster
        currentCoroutineContext().ensureActive()
        if (bitmap == null) return null

        val shouldSave = thumbnail != null && localBitmap == null
        val rawBytes = bytes?.takeIf { it.size <= MAX_THUMBNAIL_BYTES }
        val diskKey = if (rawBytes == null) key else sourceKey
        val saveSmallVariant = keepSmallVariant && sourceKey != key && (!shouldSave || diskKey != key)
        val persist = if (account != null) shouldSave || saveSmallVariant
            else shouldSave && cacheDir != null && diskMaxBytes > 0
        if (persist) writeSlots.acquire()
        val access = if (persist && account == null) synchronized(lock) { ++accessSequence } else 0L
        val job = if (persist) scope.launch(writer, start = CoroutineStart.LAZY) {
            try {
                if (account != null) {
                    val resized = if (rawBytes == null || saveSmallVariant) encodeThumbnail(bitmap) else null
                    // Serialize the cancellation check with Account.removePhoto and discard.
                    val context = currentCoroutineContext()
                    synchronized(account) {
                        context.ensureActive()
                        if (shouldSave) (rawBytes ?: resized)?.let { account.writeThumbnail(photo, it, diskKey.thumbnail) }
                        if (saveSmallVariant && resized != null) account.writeThumbnail(photo, resized, thumbnail)
                    }
                } else {
                    val staged = stageThumbnail(rawBytes, bitmap, access) ?: return@launch
                    val context = currentCoroutineContext()
                    val obsolete = synchronized(lock) {
                        if (context[Job]?.isActive == true) storeDiskEntry(diskKey, staged) else listOf(staged.file)
                    }
                    obsolete.forEach(File::delete)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed cache write must not cancel the gallery or invalidate an available bitmap.
            }
        } else null
        synchronized(lock) {
            if (flights[key] !== flight) {
                job?.cancel()
                if (persist) writeSlots.release()
                return null
            }
            if (bytes != null && bytes.size <= pool.encoded.maxSize()) pool.encoded.put(sourceKey, bytes)
            pool.bitmaps.put(key, bitmap)
            if (key in switchKeys) switchBitmaps.put(key, bitmap)
            if (job != null) {
                writes[job] = key
                job.invokeOnCompletion {
                    synchronized(lock) { writes.remove(job) }
                    writeSlots.release()
                }
            }
        }
        job?.start()
        return bitmap
    }

    internal suspend fun awaitWrites() {
        synchronized(lock) { writes.keys.toList() }.joinAll()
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

    private fun stageThumbnail(bytes: ByteArray?, bitmap: Bitmap, access: Long): DiskEntry? {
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
            return DiskEntry(file, length, access)
        } catch (_: IOException) {
            return null
        } finally {
            if (!retained) staged?.delete()
        }
    }

    // Access and accounting stay under the preview lock. Disk I/O stays outside it.
    private fun forgetDiskEntry(key: Key): File? = diskEntries.remove(key)?.let { entry ->
        diskAccess.remove(entry.access)
        diskBytes -= entry.bytes
        entry.file
    }

    private fun storeDiskEntry(key: Key, entry: DiskEntry): List<File> = buildList {
        forgetDiskEntry(key)?.let(::add)
        diskEntries[key] = entry
        diskAccess[entry.access] = key
        diskBytes += entry.bytes
        while (diskBytes > diskMaxBytes || diskEntries.size > MAX_DISK_ENTRIES) {
            val oldest = checkNotNull(diskAccess.firstEntry()).value
            add(checkNotNull(forgetDiskEntry(oldest)))
        }
    }

    private suspend fun decodePreview(bytes: ByteArray, limit: Int, exact: Boolean): Bitmap? =
        decodeSlots.withPermit { withContext(Dispatchers.Default) { decode(bytes, limit, exact) } }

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

    private fun decode(bytes: ByteArray, limit: Int, exact: Boolean): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        var sample = 1
        val edge = maxOf(options.outWidth, options.outHeight)
        while (edge / sample > limit && (!exact || edge / (sample * 2) >= limit)) sample *= 2
        options.inSampleSize = sample
        options.inJustDecodeBounds = false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val decodedEdge = maxOf(bitmap.width, bitmap.height)
        if (!exact || decodedEdge <= limit) return bitmap
        val scale = limit.toFloat() / decodedEdge
        return bitmap.scale(
            (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1), true,
        ).also { if (it !== bitmap) bitmap.recycle() }
    }

    companion object {
        const val THUMBNAIL_PREFIX = "gphoto-thumb-"
        private const val MAX_THUMBNAIL_BYTES = 256 * 1024
        private const val PREHEAT_WORKERS = 4
        private const val DOWNLOAD_SLOTS = 8
        private const val MAX_DISK_ENTRIES = 2_500
    }
}

// Bitmap pixels live outside the Java heap since Android 8. The heap limit still reflects the device class.
private fun bitmapBudget(): Int =
    (Runtime.getRuntime().maxMemory() / 2).coerceIn(6L * 1024 * 1024, 128L * 1024 * 1024).toInt()

private fun previewBudget(): Int =
    (Runtime.getRuntime().maxMemory() / 8).coerceIn(3L * 1024 * 1024, 32L * 1024 * 1024).toInt()
