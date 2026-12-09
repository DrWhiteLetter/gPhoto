package com.gphoto

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PreviewCacheTest {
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

        val thumbnail = requireNotNull(cache.load(library, photo, PreviewSize.Thumbnail))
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
