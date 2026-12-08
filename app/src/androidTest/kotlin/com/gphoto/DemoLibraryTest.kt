package com.gphoto

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.ExportTarget
import com.gphoto.core.LibraryPage
import com.gphoto.core.PhotoExporter
import com.gphoto.core.PreviewSize
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DemoLibraryTest {
    @Test
    fun demoPagesHaveUniquePhotosAndSeparateJpegRenditions() = runBlocking {
        val demo = DemoLibrary()
        val first = demo.page(0)
        val second = demo.page(requireNotNull(first.nextCursor))
        assertEquals(9, first.photos.size)
        assertEquals(9, second.photos.size)
        assertEquals(18, (first.photos + second.photos).distinctBy { it.id }.size)
        assertNull(second.nextCursor)

        val photo = second.photos.first()
        assertDimensions(requireNotNull(demo.preview(photo, PreviewSize.Thumbnail)), 360, 288)
        assertDimensions(requireNotNull(demo.preview(photo, PreviewSize.Detail)), 900, 720)
    }

    @Test
    fun exportedDemoPhotoContainsExactOriginalBytesAndLeavesNoStage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "demo-export-test").toFile()
        try {
            val demo = DemoLibrary()
            val photo = demo.page(9).photos.first()
            val expected = ByteArrayOutputStream().use { output ->
                demo.download(photo, output)
                output.toByteArray()
            }
            val staging = File(directory, "staging")
            val destination = File(directory, "exported.jpg")
            PhotoExporter(staging).export(demo, photo) {
                object : ExportTarget {
                    override fun open() = destination.outputStream()
                    override fun remove() { destination.delete() }
                }
            }
            val exported = destination.readBytes()
            assertArrayEquals(expected, exported)
            assertDimensions(exported, 1800, 1440)
            assertTrue(staging.listFiles().orEmpty().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun movingToTrashKeepsTheNextPageAtTheCorrectRank() = runBlocking {
        val demo = DemoLibrary()
        val first = demo.page(0)
        val photo = first.photos.first()
        demo.moveToTrash(photo)

        val remaining = LibraryPage().append(first).remove(photo.id)
        assertFalse(demo.canMoveToTrash(photo))
        assertEquals(8, remaining.photos.size)
        val second = demo.page(requireNotNull(remaining.nextCursor))
        assertEquals("demo-10", second.photos.first().id)
        assertEquals(17, remaining.append(second).photos.size)
    }

    private fun assertDimensions(bytes: ByteArray, width: Int, height: Int) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals("image/jpeg", bounds.outMimeType)
        assertEquals(width, bounds.outWidth)
        assertEquals(height, bounds.outHeight)
    }
}
