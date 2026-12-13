package com.gphoto

import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.AppleFailure
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PreviewRecoveryTest {
    @Test fun transientFailuresHaveThreeRetriesAndCanRecover() = runBlocking {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val value = retryGalleryPreview({ delays.add(it) }) {
            if (++attempts < 4) throw AppleFailure(FailureReason.Network)
            "ok"
        }
        assertEquals("ok", value)
        assertEquals(listOf(500L, 1000L, 2000L), delays)
        attempts = 0
        val unavailable = AppleFailure(FailureReason.ServiceUnavailable, 503)
        try {
            retryGalleryPreview<Unit>({}) { attempts++; throw unavailable }
            fail()
        } catch (failure: AppleFailure) {
            assertSame(unavailable, failure)
            assertEquals(4, attempts)
        }
    }

    @Test fun permanentFailuresAndRateLimitsDoNotRetry() = runBlocking {
        for (error in listOf(
            AppleFailure(FailureReason.PhotoAccessDenied, 403),
            AppleFailure(FailureReason.InvalidResponse, 404),
            AppleFailure(FailureReason.ServiceUnavailable, 429),
            AppleFailure(FailureReason.Reauthenticate),
        )) {
            try {
                retryGalleryPreview<Unit>({ fail("Unexpected retry") }) { throw error }
                fail()
            } catch (failure: AppleFailure) {
                assertSame(error, failure)
            }
        }
    }

    @Test fun cancellationDuringBackoffStopsFurtherRequests() = runBlocking {
        var attempts = 0
        val waiting = CompletableDeferred<Unit>()
        val tile = launch {
            retryGalleryPreview<Unit>({ waiting.complete(Unit); kotlinx.coroutines.awaitCancellation() }) {
                attempts++
                throw AppleFailure(FailureReason.Network)
            }
        }
        withTimeout(3000) { waiting.await() }
        tile.cancelAndJoin()
        assertEquals(1, attempts)
    }

    @Test fun denseGridBurstPersistsAllVariantsAcrossQueueCapacity() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "preview-burst-").toFile()
        val demo = DemoLibrary()
        val bytes = requireNotNull(demo.preview(demo.page(0).photos.first(), PreviewSize.Thumbnail))
        val library = object : PhotoLibrary by demo {
            override suspend fun preview(photo: Photo, size: PreviewSize) = bytes
        }
        try {
            val disk = GalleryDiskCache(directory).demo
            val cache = PreviewCache(persistent = { disk })
            val photos = List(48) { Photo("burst-$it", null, "image/jpeg", previewRevision = "1") }
            withTimeout(15_000) {
                photos.map { async { cache.load(library, it, PreviewSize.Thumbnail, ThumbnailSize.Compact) } }
                    .forEach { assertNotNull(it.await()) }
                cache.awaitWrites()
            }
            photos.forEach {
                assertNotNull(disk.readThumbnail(it))
                assertNotNull(disk.readThumbnail(it, ThumbnailSize.Compact))
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun blockedDiskDoesNotDelayDisplayOrRestoreDeletedPhotos() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "preview-write-").toFile()
        val demo = DemoLibrary()
        val photo = demo.page(0).photos.first()
        val bytes = requireNotNull(demo.preview(photo, PreviewSize.Thumbnail))
        try {
            for (logout in listOf(false, true)) {
                val store = GalleryDiskCache(directory)
                val disk = store.openCloud("owner")
                val cache = PreviewCache(persistent = { disk })
                val downloading = CompletableDeferred<Unit>()
                val finishDownload = CompletableDeferred<Unit>()
                val library = object : PhotoLibrary by demo {
                    override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray {
                        downloading.complete(Unit)
                        finishDownload.await()
                        return bytes
                    }
                }
                val result = async { cache.load(library, photo, PreviewSize.Thumbnail, ThumbnailSize.Small) }
                withTimeout(3000) { downloading.await() }
                val release = CountDownLatch(1)
                val blocker = launch(Dispatchers.IO) {
                    synchronized(disk) {
                        finishDownload.complete(Unit)
                        check(release.await(8, TimeUnit.SECONDS))
                    }
                }
                try {
                    val bitmap = withTimeout(3000) { result.await() }
                    assertNotNull(bitmap)
                    assertSame(bitmap, cache.cachedThumbnail(library, photo))
                    if (logout) cache.clear() else {
                        val edited = Photo(photo.id, photo.filename, photo.mimeType, previewRevision = "newer")
                        cache.remove(library, edited)
                    }
                } finally {
                    release.countDown()
                    blocker.join()
                }
                cache.awaitWrites()
                assertNull(disk.readThumbnail(photo))
                assertNull(disk.readThumbnail(photo, ThumbnailSize.Small))
                assertNull(cache.cachedThumbnail(library, photo))
                store.clearCloud()
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }
}
