package com.gphoto

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.LibraryPage
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PhotoThumbnail
import com.gphoto.core.PreviewSize
import com.gphoto.core.SizedPhotoThumbnails
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PreviewCacheTest {
    @Test
    fun shortFirstPageKeepsCachedPhotosUntilCloudConfirmsChanges() {
        val old = Photo("edited", null, "image/jpeg", previewRevision = "old")
        val removed = Photo("removed", null, "image/jpeg", previewRevision = "1")
        val added = Photo("new", null, "image/jpeg", previewRevision = "1")
        val edited = Photo("edited", null, "image/jpeg", previewRevision = "new")
        val initial = PhotoState(screen = Screen.Cloud, cachedGallery = true, startupTail = linkedSetOf(old, removed))
        val first = initial.withFreshPage(LibraryPage(listOf(added), 1))
        assertEquals(listOf(added, old, removed), first.page.photos + first.startupTail)
        assertTrue(first.fillingStartup)
        val second = first.withFreshPage(LibraryPage(listOf(added, edited), 2))
        assertEquals(listOf(added, edited, removed), second.page.photos + second.startupTail)
        val last = second.withFreshPage(LibraryPage(second.page.photos, null))
        assertTrue(last.startupTail.isEmpty())
        assertFalse(last.fillingStartup)
    }

    @Test
    fun restartKeepsThreeHundredPhotosEvenAfterASingleRecordResponse() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "startup-").toFile()
        try {
            val photos = List(303) { Photo("id-$it", "x".repeat(220), "image/jpeg", previewRevision = "1") }
            val disk = GalleryDiskCache(directory).demo
            disk.writeSnapshot(GallerySnapshot(0, photos))
            val restored = requireNotNull(GalleryDiskCache(directory).demo.readSnapshot()).photos
            assertEquals(photos.take(300).map(Photo::id), restored.map(Photo::id))
            val first = PhotoState(screen = Screen.Cloud, startupTail = restored.toSet())
                .withFreshPage(LibraryPage(photos.take(1), 1))
            assertEquals(299, first.startupTail.size)
            disk.writeSnapshot(GallerySnapshot(0, first.page.photos + first.startupTail))
            assertEquals(300, requireNotNull(disk.readSnapshot()).photos.size)
            val full = first.withFreshPage(LibraryPage(photos.take(300), 300))
            assertTrue(full.startupTail.isEmpty())
            assertFalse(full.fillingStartup)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun gridSwitchRetainsPreparedSizesAfterRegularCacheEviction() = runBlocking {
        val demo = DemoLibrary()
        val photo = demo.page(0).photos.first()
        val bytes = requireNotNull(demo.preview(photo, PreviewSize.Thumbnail))
        val requests = AtomicInteger()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                requests.incrementAndGet()
                return bytes
            }
        }
        val cache = PreviewCache(maxBytes = 2 * 1024 * 1024)
        cache.retainViewport(library, listOf(photo))
        val standard = requireNotNull(cache.load(library, photo, PreviewSize.Thumbnail))
        val smallSizes = listOf(ThumbnailSize.Compact, ThumbnailSize.Small)
        cache.prepareGridSwitch(library, smallSizes.map { ThumbnailRequest(photo, it) })
        assertEquals(1, requests.get())
        repeat(9) { index ->
            cache.load(library, Photo("other-$index", null, "image/jpeg"), PreviewSize.Thumbnail)
        }
        assertSame(standard, cache.cached(library, photo, PreviewSize.Thumbnail))
        for (size in smallSizes) {
            val bitmap = requireNotNull(cache.cached(library, photo, PreviewSize.Thumbnail, size))
            assertEquals(size.pixels, maxOf(bitmap.width, bitmap.height))
        }
        cache.retainViewport(library, emptyList())
        assertNull(cache.cached(library, photo, PreviewSize.Thumbnail))
        assertNull(cache.cached(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Compact))
    }

    @Test
    fun genericThumbnailsAreRetainedAndSmallVariantsAreReusedAfterRestart() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "small-preview-test-").toFile()
        val demo = DemoLibrary()
        val (existing, new) = demo.page(0).photos
        val bytes = requireNotNull(demo.preview(existing, PreviewSize.Thumbnail))
        val requests = AtomicInteger()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                requests.incrementAndGet()
                return bytes
            }
        }
        try {
            val disk = GalleryDiskCache(directory).demo
            disk.writeThumbnail(existing, bytes)
            val cache = PreviewCache(persistent = { disk })
            assertNotNull(cache.load(library, existing, PreviewSize.Thumbnail, ThumbnailSize.Compact))
            assertEquals(0, requests.get())
            assertNotNull(cache.load(library, new, PreviewSize.Thumbnail, ThumbnailSize.Small))
            assertEquals(1, requests.get())

            cache.awaitWrites()
            val restartedDisk = GalleryDiskCache(directory).demo
            restartedDisk.writeThumbnail(existing, byteArrayOf(1, 2, 3), ThumbnailSize.Compact)
            val restarted = PreviewCache(persistent = { restartedDisk })
            assertNotNull(restarted.load(library, existing, PreviewSize.Thumbnail, ThumbnailSize.Compact))
            restarted.awaitWrites()
            for ((photo, size) in listOf(existing to ThumbnailSize.Compact, new to ThumbnailSize.Small)) {
                assertArrayEquals(bytes, restartedDisk.readThumbnail(photo))
                val compact = requireNotNull(restartedDisk.readThumbnail(photo, size))
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(compact, 0, compact.size, bounds)
                assertEquals(size.pixels, maxOf(bounds.outWidth, bounds.outHeight))
                restarted.warmThumbnail(library, photo)
                assertNotNull(restarted.cached(library, photo, PreviewSize.Thumbnail, size))
                assertNotNull(restarted.load(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Large))
            }
            assertEquals(1, requests.get())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun preheatedThumbnailsAreReusedAtTheSameAndSmallerSizeAfterRestart() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "sized-preview-test-").toFile()
        val demo = DemoLibrary()
        val photo = demo.page(0).photos.first()
        val bytes = requireNotNull(demo.preview(photo, PreviewSize.Thumbnail))
        val requests = mutableListOf<Int>()
        val library = object : PhotoLibrary by demo, SizedPhotoThumbnails {
            override suspend fun thumbnail(photo: Photo, longestEdge: Int): PhotoThumbnail {
                requests += longestEdge
                return PhotoThumbnail(bytes, scaledToRequest = true)
            }
        }
        try {
            val disk = GalleryDiskCache(directory)
            val cache = PreviewCache(persistent = { disk.demo })
            cache.preheat(library, listOf(ThumbnailRequest(photo, ThumbnailSize.Small)))
            val warmed = requireNotNull(cache.cached(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Small))
            assertEquals(192, maxOf(warmed.width, warmed.height))
            assertSame(warmed, cache.load(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Small))

            cache.awaitWrites()
            val restarted = PreviewCache(persistent = { disk.demo })
            val compact = requireNotNull(restarted.load(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Compact))
            assertEquals(96, maxOf(compact.width, compact.height))
            assertEquals(listOf(192), requests)

            val large = requireNotNull(restarted.load(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Large))
            assertTrue(large.width > warmed.width)
            restarted.awaitWrites()
            assertEquals(listOf(192, 480), requests)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun switchWindowCoversDenseGridsAndStartsAtTheAnchor() {
        val photos = List(750) { Photo(it.toString(), null, "image/jpeg") }
        val newest = switchWindow(photos, null, true, 0, 13, 28, 600)
        assertEquals(299, newest.size)
        assertSame(photos.last(), newest.first())
        for (index in listOf(0, 327, 749)) {
            val window = switchWindow(photos, photos[index].galleryKey, false, 280, 13, 28, 600)
            assertSame(photos[index], window.first())
            assertEquals(299, window.distinct().size)
            if (index == 327) assertTrue(photos[200] in window && photos[450] in window)
        }
        assertTrue(switchWindow(photos, "missing", false, 0, 13, 28, 600).isEmpty())
    }

    @Test
    fun switchWarmsLocalFallbacksBeyondFirstRowsWithoutDownloadingMissingPhotos() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "switch-test-").toFile()
        val demo = DemoLibrary()
        val photos = List(140) { Photo(it.toString(), null, "image/jpeg", previewRevision = "1") }
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray = error("Unexpected download")
        }
        try {
            val disk = GalleryDiskCache(directory)
            val bytes = requireNotNull(demo.preview(demo.page(0).photos.first(), PreviewSize.Thumbnail))
            disk.demo.writeThumbnail(photos.last(), bytes, ThumbnailSize.Small)
            val cache = PreviewCache(maxBytes = 16 * 1024 * 1024, persistent = { disk.demo })
            cache.warmSwitchWindow(library, photos)
            assertNull(cache.cachedThumbnail(library, photos.first()))
            val bitmap = requireNotNull(cache.cached(library, photos.last(), PreviewSize.Thumbnail, ThumbnailSize.Compact))
            assertEquals(96, maxOf(bitmap.width, bitmap.height))
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test
    fun galleryLookaheadPrioritizesScrollDirectionAndUsesTheAvailableEdge() {
        val entries = (0..49).map { index ->
            GalleryEntry.Media(Photo(index.toString(), null, "image/jpeg", isVideo = index == 11))
        }
        val next = galleryLookahead(entries, 6, 10, 3, backwards = false, tileWidth = 133, originalAspect = false)
        assertEquals((12..20).map(Int::toString), next.map { it.photo.id })
        assertTrue(next.all { it.size == ThumbnailSize.Small })
        val previous = galleryLookahead(entries, 6, 10, 3, backwards = true, tileWidth = 90, originalAspect = false)
        assertEquals((5 downTo 0).map(Int::toString), previous.map { it.photo.id })
        assertTrue(previous.all { it.size == ThumbnailSize.Compact })
        val top = galleryLookahead(entries, 0, 3, 14, backwards = true, tileWidth = 90, originalAspect = false)
        assertEquals("4", top.first().photo.id)
        assertEquals(36, top.size)
        val newest = galleryLookahead(entries, 44, 49, 3, backwards = false, tileWidth = 90, originalAspect = false)
        assertEquals((43 downTo 35).map(Int::toString), newest.map { it.photo.id })
    }

    @Test
    fun twoPrefetchRequestsCanRunWithoutBlockingAVisibleThumbnail() = runBlocking {
        val demo = DemoLibrary()
        val bytes = requireNotNull(demo.preview(demo.page(0).photos.first(), PreviewSize.Thumbnail))
        val firstPair = CompletableDeferred<Unit>()
        val releasePrefetch = CompletableDeferred<Unit>()
        val active = AtomicInteger()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                if (photo.id == "visible") return bytes
                val count = active.incrementAndGet()
                try {
                    assertTrue(count <= 2)
                    if (count == 2) firstPair.complete(Unit)
                    releasePrefetch.await()
                    return bytes
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val cache = PreviewCache()
        val requests = (1..4).map { index ->
            ThumbnailRequest(Photo("ahead-$index", null, "image/jpeg"), ThumbnailSize.Small)
        }
        val prefetch = async { cache.preheat(library, requests) }
        try {
            withTimeout(3_000) { firstPair.await() }
            val visible = Photo("visible", null, "image/jpeg")
            assertNotNull(withTimeout(3_000) { cache.load(library, visible, PreviewSize.Thumbnail) })
        } finally {
            releasePrefetch.complete(Unit)
            prefetch.await()
        }
        assertTrue(requests.all { cache.cached(library, it.photo, PreviewSize.Thumbnail, it.size) != null })
    }

    @Test
    fun localThumbnailLoadsWhileAllDownloadSlotsAreBusy() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "thumbnail-network-slots-test-").toFile()
        val demo = DemoLibrary()
        val photo = demo.page(0).photos.first()
        val bytes = requireNotNull(demo.preview(photo, PreviewSize.Thumbnail))
        val downloadsStarted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                if (calls.incrementAndGet() == 4) downloadsStarted.complete(Unit)
                finish.await()
                return bytes
            }
        }
        try {
            GalleryDiskCache(directory).openCloud("account-a").writeThumbnail(photo, bytes)
            val disk = GalleryDiskCache(directory).openCloud("account-a")
            val cache = PreviewCache(persistent = { disk })
            val pending = List(4) { index ->
                async { cache.load(library, Photo("pending-$index", null, "image/jpeg"), PreviewSize.Thumbnail) }
            }
            try {
                withTimeout(3_000) { downloadsStarted.await() }
                assertNotNull(withTimeout(3_000) { cache.load(library, photo, PreviewSize.Thumbnail) })
                assertEquals(4, calls.get())
            } finally {
                finish.complete(Unit)
                pending.forEach { it.await() }
                cache.clear()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun restoredViewportWarmsFromDiskAndOnlyChangedRevisionsFetchAgain() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "thumbnail-restart-test-").toFile()
        val demo = DemoLibrary()
        val photo = demo.page(0).photos.first()
        val originalBytes = requireNotNull(demo.preview(photo, PreviewSize.Thumbnail))
        val requests = AtomicInteger()
        fun source() = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                requests.incrementAndGet()
                return originalBytes
            }
        }
        try {
            val first = GalleryDiskCache(directory).openCloud("account-a")
            val firstProcess = PreviewCache(persistent = { first })
            assertNotNull(firstProcess.load(source(), photo, PreviewSize.Thumbnail))
            firstProcess.awaitWrites()
            first.writeSnapshot(GallerySnapshot(12, listOf(photo)))
            firstProcess.clear()

            val restarted = GalleryDiskCache(directory)
            val second = restarted.openCloud("account-a")
            val viewport = requireNotNull(second.readSnapshot())
            val cached = viewport.photos.single()
            assertEquals(12L, viewport.startRank)
            assertEquals(photo.id, cached.id)
            assertEquals(photo.metadata.capturedAt, cached.metadata.capturedAt)
            assertEquals(photo.previewRevision, cached.previewRevision)
            val secondSource = source()
            val secondProcess = PreviewCache(persistent = { second })
            secondProcess.warmThumbnail(secondSource, cached)
            val warmed = secondProcess.cached(secondSource, cached, PreviewSize.Thumbnail)
            assertNotNull(warmed)
            assertSame(warmed, secondProcess.load(secondSource, photo, PreviewSize.Thumbnail))
            assertEquals(1, requests.get())

            val updated = Photo(
                photo.id, photo.filename, photo.mimeType, metadata = photo.metadata, previewRevision = "edited-2",
            )
            assertNotNull(secondProcess.load(secondSource, updated, PreviewSize.Thumbnail))
            assertEquals(2, requests.get())

            secondProcess.awaitWrites()
            val other = restarted.openCloud("account-b")
            assertNull(other.readSnapshot())
            assertNull(other.readThumbnail(photo))
            assertNull(second.readThumbnail(updated))
            other.writeThumbnail(photo, originalBytes)
            restarted.clearCloud()
            other.writeThumbnail(photo, originalBytes)
            assertNull(restarted.openCloud("account-b").readThumbnail(photo))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun reopeningTheSamePhotoReusesItsPreviewAtEachSize() = runBlocking {
        val demo = DemoLibrary()
        val photo = demo.page(0).photos.first()
        val requested = mutableListOf<PreviewSize>()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                requested.add(size)
                return requireNotNull(demo.preview(photo, size))
            }
        }
        val cache = PreviewCache()

        val overview = requireNotNull(cache.load(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Compact))
        assertSame(overview, cache.cached(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Compact))
        val thumbnail = requireNotNull(cache.load(library, photo, PreviewSize.Thumbnail))
        assertTrue(thumbnail.width > overview.width)
        assertSame(thumbnail, cache.cached(library, photo, PreviewSize.Thumbnail))
        assertSame(thumbnail, cache.load(library, photo, PreviewSize.Thumbnail))
        val detail = requireNotNull(cache.load(library, photo, PreviewSize.Detail))
        assertTrue(detail.width > thumbnail.width)
        assertSame(detail, cache.load(library, photo, PreviewSize.Detail))
        assertEquals(listOf(PreviewSize.Thumbnail, PreviewSize.Detail), requested)

        cache.clear()
        assertNull(cache.cached(library, photo, PreviewSize.Thumbnail))
        assertNotNull(cache.load(library, photo, PreviewSize.Thumbnail))
        assertEquals(3, requested.size)
    }

    @Test
    fun byteLimitEvictsTheLeastRecentlyUsedPreview() = runBlocking {
        val library = DemoLibrary()
        val (first, second, third) = library.page(0).photos
        val size = PreviewSize.Thumbnail
        val sample = requireNotNull(PreviewCache().load(library, first, size))
        val cache = PreviewCache(maxBytes = sample.allocationByteCount * 2)

        val firstPreview = cache.load(library, first, size)
        assertNotNull(cache.load(library, second, size))
        assertSame(firstPreview, cache.cached(library, first, size))
        assertNotNull(cache.load(library, third, size))

        assertSame(firstPreview, cache.cached(library, first, size))
        assertNull(cache.cached(library, second, size))
        assertNotNull(cache.cached(library, third, size))
    }

    @Test
    fun evictedBitmapIsDecodedFromCachedBytesWithoutCallingTheLibraryAgain() = runBlocking {
        val demo = DemoLibrary()
        val (first, second) = demo.page(0).photos
        val size = PreviewSize.Thumbnail
        val bytes = requireNotNull(PreviewCache().load(demo, first, size)).allocationByteCount
        var requests = 0
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray? {
                requests++
                return demo.preview(photo, size)
            }
        }
        val cache = PreviewCache(maxBytes = bytes)
        assertNotNull(cache.load(library, first, size))
        assertNotNull(cache.load(library, second, size))
        assertNull(cache.cached(library, first, size))
        assertNotNull(cache.load(library, first, size))
        assertEquals(2, requests)
    }

    @Test
    fun returningThroughFourHundredThumbnailsDoesNotFetchThemAgain() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "thumbnail-scroll-test-").toFile()
        val demo = DemoLibrary()
        val photos = List(400) { Photo("sample-$it", null, "image/jpeg") }
        val thumbnail = requireNotNull(demo.preview(demo.page(0).photos.first(), PreviewSize.Thumbnail))
        val requests = AtomicInteger()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                requests.incrementAndGet()
                return thumbnail
            }
        }
        try {
            val cache = PreviewCache(directory, maxBytes = 512 * 1024, encodedMaxBytes = thumbnail.size * 5)
            photos.forEach { assertNotNull(cache.load(library, it, PreviewSize.Thumbnail)) }
            assertNull(cache.cached(library, photos.first(), PreviewSize.Thumbnail))
            cache.awaitWrites()
            assertEquals(400, directory.listFiles().orEmpty().size)

            photos.asReversed().forEach { assertNotNull(cache.load(library, it, PreviewSize.Thumbnail)) }
            assertEquals(400, requests.get())
            cache.clear()
            withTimeout(3_000) {
                while (directory.listFiles().orEmpty().isNotEmpty()) delay(10)
            }
            assertNotNull(cache.load(library, photos.first(), PreviewSize.Thumbnail))
            cache.awaitWrites()
            assertEquals(401, requests.get())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun diskBudgetEvictsOldThumbnailsAndRecoversFromCorruptFiles() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "thumbnail-lru-test-").toFile()
        val demo = DemoLibrary()
        val (first, second, third) = demo.page(0).photos
        val size = PreviewSize.Thumbnail
        val thumbnail = requireNotNull(demo.preview(first, size))
        val requests = AtomicInteger()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                requests.incrementAndGet()
                return thumbnail
            }
        }
        try {
            val cache = PreviewCache(directory, maxBytes = 1, encodedMaxBytes = 1, diskMaxBytes = thumbnail.size * 2L)
            assertNotNull(cache.load(library, first, size))
            cache.awaitWrites()
            val firstFile = directory.listFiles().orEmpty().single()
            assertNotNull(cache.load(library, second, size))
            assertNotNull(cache.load(library, first, size))
            assertNotNull(cache.load(library, third, size))
            cache.awaitWrites()
            assertEquals(3, requests.get())
            assertEquals(2, directory.listFiles().orEmpty().size)
            assertTrue(firstFile.exists())

            firstFile.writeText("corrupt preview")
            assertNotNull(cache.load(library, first, size))
            cache.awaitWrites()
            assertFalse(firstFile.exists())
            assertEquals(4, requests.get())
            cache.remove(library, first)
            assertNotNull(cache.load(library, first, size))
            cache.awaitWrites()
            assertEquals(5, requests.get())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun videoWithoutAStillGetsAThumbnailFromTheSmallClip() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val library = DemoLibrary { context.resources.openRawResource(R.raw.demo_video) }
        val clip = library.page(18).photos.single()
        assertTrue(clip.isVideo)
        val frame = requireNotNull(PreviewCache(context.cacheDir).load(library, clip, PreviewSize.Thumbnail))
        assertTrue(frame.width > 0 && frame.width <= 320)
        assertTrue(frame.height > 0 && frame.height < frame.width)
    }

    @Test
    fun duplicateRequestsShareAFlightAndRemovingOnePhotoKeepsOtherFlightsAlive() = runBlocking {
        val demo = DemoLibrary()
        val (removed, retained) = demo.page(0).photos
        val removedStarted = CompletableDeferred<Unit>()
        val retainedStarted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val retainedLoads = AtomicInteger()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray? {
                if (photo === removed) {
                    removedStarted.complete(Unit)
                } else {
                    retainedLoads.incrementAndGet()
                    retainedStarted.complete(Unit)
                }
                finish.await()
                return demo.preview(photo, size)
            }
        }
        val cache = PreviewCache()
        val size = PreviewSize.Thumbnail
        val removedRequest = async { cache.load(library, removed, size) }
        val first = async { cache.load(library, retained, size) }
        removedStarted.await()
        retainedStarted.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { cache.load(library, retained, size) }
        cache.remove(library, removed)
        finish.complete(Unit)

        assertNull(removedRequest.await())
        assertNull(cache.cached(library, removed, size))
        assertNotNull(first.await())
        assertSame(first.await(), second.await())
        assertEquals(1, retainedLoads.get())
    }

    @Test
    fun loadStartedBeforeCacheClearCannotPutTheImageBack() = runBlocking {
        val demo = DemoLibrary()
        val photo = demo.page(0).photos.first()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                started.complete(Unit)
                finish.await()
                return requireNotNull(demo.preview(photo, size))
            }
        }
        val cache = PreviewCache()
        val pending = async { cache.load(library, photo, PreviewSize.Thumbnail) }
        started.await()
        cache.clear()
        finish.complete(Unit)

        assertNull(pending.await())
        assertNull(cache.cached(library, photo, PreviewSize.Thumbnail))
    }
}
