package com.gphoto

import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PhotoMetadata
import com.gphoto.core.PhotoThumbnail
import com.gphoto.core.PreviewSize
import com.gphoto.core.SizedPhotoThumbnails
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class GalleryRestartTest {
    private val demo = DemoLibrary()
    private val bytes = runBlocking { requireNotNull(demo.preview(demo.page(0).photos.first(), PreviewSize.Thumbnail)) }

    private inner class Source(private val latency: Long = 0) : PhotoLibrary by demo, SizedPhotoThumbnails {
        val requests = AtomicInteger()
        override suspend fun thumbnail(photo: Photo, longestEdge: Int): PhotoThumbnail {
            requests.incrementAndGet()
            delay(latency)
            return PhotoThumbnail(bytes, scaledToRequest = true)
        }
    }

    private fun photo(id: Any) = Photo("p$id", null, "image/jpeg", previewRevision = "1")

    private fun withDirectory(check: suspend (File) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "restart-test-").toFile()
        try {
            check(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun largePhotoListSurvivesARestartWithItsMetadata() = withDirectory { directory ->
        val photos = List(20_000) { index ->
            Photo(
                "id-$index", if (index % 3 == 0) null else "IMG_$index.JPG", "image/jpeg", isVideo = index % 7 == 0,
                metadata = PhotoMetadata(
                    Instant.ofEpochMilli(1_700_000_000_000 - index * 60_000L).takeIf { index % 5 != 0 },
                    4032, 3024, isScreenshot = index % 11 == 0,
                ),
                previewRevision = "rev-$index",
            )
        }
        GalleryDiskCache(directory).openCloud("owner").writePhotos(photos)
        val restored = requireNotNull(GalleryDiskCache(directory).openCloud("owner").readPhotos())
        fun Photo.values() = listOf(id, filename, mimeType, isVideo, metadata, previewRevision)
        assertEquals(photos.map { it.values() }, restored.map { it.values() })
        assertTrue(restored.all { it.awaitingCloud })

        val disk = GalleryDiskCache(directory).openCloud("owner")
        disk.removePhoto(photos[5])
        assertEquals(19_999, requireNotNull(disk.readPhotos()).size)
        assertTrue(requireNotNull(disk.readPhotos()).none { it.id == "id-5" })
        directory.walk().single { it.name == "photos.bin" }.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(disk.readPhotos())
    }

    @Test
    fun browsingFarBackDoesNotEvictTheNewestPhotos() = withDirectory { directory ->
        val photos = List(900) { photo(it) }
        val account = GalleryDiskCache(directory, maxEntries = 500).openCloud("owner")
        account.writePhotos(photos)
        val source = Source()
        val cache = PreviewCache(persistent = { account })
        photos.forEach { assertNotNull(cache.load(source, it, PreviewSize.Thumbnail)) }
        cache.awaitWrites()

        val restarted = GalleryDiskCache(directory, maxEntries = 500).openCloud("owner")
        requireNotNull(restarted.readPhotos())
        val second = Source()
        val restartedCache = PreviewCache(persistent = { restarted })
        photos.take(300).forEach { assertNotNull(restartedCache.load(second, it, PreviewSize.Thumbnail)) }
        assertEquals(0, second.requests.get())
        assertEquals(500, directory.walk().count { it.name.endsWith(".thumb") })
        assertFalse(restarted.hasThumbnail(photos[400], ThumbnailSize.Standard))
        assertTrue(restarted.hasThumbnail(photos[899], ThumbnailSize.Standard))
    }

    @Test
    fun anExpiredSessionKeepsTheFilesForTheSameAccountOnly() = withDirectory { directory ->
        val store = GalleryDiskCache(directory)
        val expired = store.openCloud("owner")
        expired.writePhotos(listOf(photo(1)))
        expired.writeThumbnail(photo(1), bytes)
        store.lockCloud()
        assertNull(expired.readPhotos())
        assertNull(expired.readThumbnail(photo(1)))
        expired.writeThumbnail(photo(2), bytes)

        val again = store.openCloud("owner")
        assertEquals("p1", requireNotNull(again.readPhotos()).single().id)
        assertNotNull(again.readThumbnail(photo(1)))
        assertNull(again.readThumbnail(photo(2)))

        store.lockCloud()
        store.openCloud("someone else")
        store.lockCloud()
        assertNull(store.openCloud("owner").readPhotos())
    }

    @Test
    fun aSmallerStoredSizeFillsTheTileUntilTheMatchingOneArrives() = withDirectory { directory ->
        val account = GalleryDiskCache(directory).openCloud("owner")
        val source = Source()
        val first = PreviewCache(persistent = { account })
        assertNotNull(first.load(source, photo(1), PreviewSize.Thumbnail, ThumbnailSize.Small))
        first.awaitWrites()

        val cache = PreviewCache(persistent = { account })
        val placeholder = requireNotNull(cache.localThumbnail(source, photo(1), ThumbnailSize.Standard, onlySmaller = true))
        assertEquals(192, maxOf(placeholder.width, placeholder.height))
        assertNull(cache.localThumbnail(source, photo(1), ThumbnailSize.Compact, onlySmaller = true))
        assertNotNull(cache.localThumbnail(source, photo(1), ThumbnailSize.Compact, onlySmaller = false))
        assertNull(cache.localThumbnail(source, photo(2), ThumbnailSize.Compact, onlySmaller = false))
        assertEquals(1, source.requests.get())
    }

    @Test
    fun theLatestVisibleRequestGoesFirstAndCancelledOnesReturnTheirTurn() = runBlocking {
        val gate = LatestFirstGate(1)
        val release = CompletableDeferred<Unit>()
        val served = ConcurrentLinkedQueue<Int>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { release.await() } }
        val waiting = (1..4).map { launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { served += it } } }
        waiting[2].cancelAndJoin()
        release.complete(Unit)
        withTimeout(3_000) { (waiting + holder).forEach { it.join() } }
        assertEquals(listOf(4, 2, 1), served.toList())
        assertEquals(1, gate.available)

        val busy = LatestFirstGate(3)
        coroutineScope {
            repeat(2_000) { launch(Dispatchers.Default) { withTimeoutOrNull(it % 7L) { busy.withPermit { delay(1) } } } }
        }
        assertEquals(3, busy.available)
    }

    /** 12 tiles enter every 100 ms and stay for 24 rows, with 150 ms per download. */
    @Test
    fun aFlingSpendsItsDownloadsOnPhotosThatAreStillVisible() = withDirectory { directory ->
        val account = GalleryDiskCache(directory).openCloud("owner")
        val source = Source(latency = 150)
        val cache = PreviewCache(persistent = { account })
        val shown = AtomicInteger()
        coroutineScope {
            List(600) { photo(it) }.chunked(12).forEach { row ->
                row.forEach { photo ->
                    launch(Dispatchers.Default) {
                        withTimeoutOrNull(2_400) {
                            cache.load(source, photo, PreviewSize.Thumbnail, ThumbnailSize.Small)
                            shown.incrementAndGet()
                        }
                    }
                }
                delay(100)
            }
        }
        assertTrue("Only ${shown.get()} of 600 photos appeared", shown.get() > 270)
        // A few tiles expire during their own download. Most started downloads must still be shown.
        assertTrue("${source.requests.get()} downloads for ${shown.get()} photos", source.requests.get() <= shown.get() * 1.1)
    }

    @Test
    fun theViewerStopsAtPhotosWithoutCurrentLinks() {
        val photos = List(9) { Photo("$it", null, "image/jpeg", awaitingCloud = it == 2 || it == 7) }
        assertEquals(photos.subList(3, 7), photos.confirmedAround("4"))
        assertEquals(photos.subList(0, 2), photos.confirmedAround("0"))
        assertEquals(photos.subList(8, 9), photos.confirmedAround("8"))
    }
}
