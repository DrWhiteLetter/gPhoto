package com.gphoto

import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoShareStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "photo-share")

    @Test
    @Suppress("DEPRECATION")
    fun sharesOriginalsWithDistinctReadOnlyContentUris() = runBlocking {
        val before = directory.listFiles().orEmpty().toSet()
        val photos = DemoLibrary().page(0).photos.take(2)
        val library = object : PhotoLibrary by DemoLibrary() {
            override suspend fun download(photo: Photo, destination: OutputStream) {
                destination.write(photo.id.toByteArray())
            }
        }
        try {
            val result = PhotoShareStore(context).prepare(library, photos) { "same-name.jpg" }
            assertEquals(Intent.ACTION_SEND_MULTIPLE, result.action)
            assertEquals("image/jpeg", result.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, result.flags)
            val attached = requireNotNull(result.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
            assertEquals(2, attached.distinct().size)
            assertEquals(attached, (0 until result.clipData!!.itemCount).map { result.clipData!!.getItemAt(it).uri })
            attached.zip(photos).forEach { (uri, photo) ->
                assertEquals("content", uri.scheme)
                val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
                assertArrayEquals(photo.id.toByteArray(), bytes)
            }
        } finally {
            directory.listFiles().orEmpty().filterNot { it in before }.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun fullBudgetPreservesRecentSharesAndAvoidsDownloads() = runBlocking {
        directory.mkdirs()
        val recent = File.createTempFile("recent", ".jpg", directory)
        val expired = File.createTempFile("expired", ".jpg", directory)
        val photos = DemoLibrary().page(0).photos.take(1)
        val library = object : PhotoLibrary by DemoLibrary() {
            override suspend fun download(photo: Photo, destination: OutputStream) {
                fail("No download should start at capacity")
            }
        }
        try {
            assertTrue(expired.setLastModified(System.currentTimeMillis() - 86_401_000L))
            for (extra in 0L..1L) {
                java.io.RandomAccessFile(recent, "rw").use { it.setLength(512L * 1024 * 1024 + extra) }
                try {
                    PhotoShareStore(context).prepare(library, photos) { "demo.jpg" }
                    fail("Expected the storage limit")
                } catch (_: ShareLimitExceeded) {
                    assertTrue(recent.exists())
                    assertFalse(expired.exists())
                }
            }
        } finally {
            recent.delete()
            expired.delete()
        }
        Unit
    }

    @Test
    fun failedBatchDiscardsPartiallyStagedFiles() = runBlocking {
        val before = directory.listFiles().orEmpty().toSet()
        val photos = DemoLibrary().page(0).photos.take(2)
        val library = object : PhotoLibrary by DemoLibrary() {
            override suspend fun download(photo: Photo, destination: OutputStream) {
                destination.write(1)
                if (photo.id == photos.last().id) throw IOException("Synthetic failure")
            }
        }
        try {
            PhotoShareStore(context).prepare(library, photos) { "demo.jpg" }
            fail("Expected the transfer to fail")
        } catch (_: IOException) {
            assertEquals(before, directory.listFiles().orEmpty().toSet())
        }
    }
}
