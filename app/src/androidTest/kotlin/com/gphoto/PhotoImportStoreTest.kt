package com.gphoto

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.PhotoUpload
import com.gphoto.core.UploadReceipt
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoImportStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val authority = "${context.packageName}.share"

    @Test
    fun AndroidResolvesSingleAndMultipleImageSharesAndIncomingUrisAreDeduplicated() {
        val first = Uri.parse("content://example.photos/first")
        val second = Uri.parse("content://example.photos/second")
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            val share = Intent(action).setType("image/jpeg").setPackage(context.packageName)
            assertNotNull(share.resolveActivity(context.packageManager))
            if (action == Intent.ACTION_SEND) {
                share.putExtra(Intent.EXTRA_STREAM, first)
            } else {
                share.putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
            }
            share.clipData = ClipData.newRawUri("test", first).apply {
                addItem(ClipData.Item(Uri.parse("file:///private.jpg")))
                addItem(ClipData.Item(Uri.parse("content://$authority/in-app.jpg")))
            }
            assertEquals(
                if (action == Intent.ACTION_SEND) listOf(first) else listOf(first, second),
                share.sharedPhotos(authority),
            )
        }
    }

    @Test
    fun recordsOriginalJpegBytesAndCleansUpStagingForUnsupportedAndFailedTransfers() = runBlocking {
        val fixture = File(context.cacheDir, "photo-share").apply { mkdirs() }
        val input = Files.createTempDirectory(fixture.toPath(), "fixture-").toFile()
        val stages = Files.createTempDirectory(context.cacheDir.toPath(), "test-staging-").toFile()
        val store = PhotoImportStore(stages, context.contentResolver)
        try {
            val jpeg = File(input, "synthetic.jpeg")
            val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
            jpeg.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            val png = File(input, "other.jpg")
            png.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
            bitmap.recycle()
            val destination = object : PhotoUpload {
                override suspend fun uploadJpeg(file: File, filename: String): UploadReceipt {
                    assertEquals("synthetic.jpg", filename)
                    assertArrayEquals(jpeg.readBytes(), file.readBytes())
                    return UploadReceipt.Accepted
                }
            }
            fun uri(file: File) = FileProvider.getUriForFile(context, authority, file)
            assertEquals(UploadReceipt.Accepted, store.upload(uri(jpeg), destination))
            assertTrue(stages.listFiles().orEmpty().isEmpty())
            try {
                store.upload(uri(png), destination)
                fail("Expected the disguised PNG to be rejected")
            } catch (failure: ImportFailure) {
                assertEquals(ImportProblem.InvalidImage, failure.problem)
            }
            val failedUpload = object : PhotoUpload {
                override suspend fun uploadJpeg(file: File, filename: String): UploadReceipt =
                    throw IllegalStateException("fixture transfer failure")
            }
            try {
                store.upload(uri(jpeg), failedUpload)
                fail("Expected the upload failure")
            } catch (_: IllegalStateException) {
                assertTrue(stages.listFiles().orEmpty().isEmpty())
            }
        } finally {
            stages.deleteRecursively()
            input.deleteRecursively()
        }
    }
}
