package com.gphoto

import android.content.ContentResolver
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import com.gphoto.core.MAX_JPEG_UPLOAD_BYTES
import com.gphoto.core.PhotoUpload
import com.gphoto.core.UploadReceipt
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MAX_SHARED_PHOTOS = 20

internal fun Intent.sharedPhotos(ownAuthority: String): List<Uri> {
    val streams = when (action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> return emptyList()
    }
    val clip = clipData
    return (streams.asSequence() + (0 until (clip?.itemCount ?: 0)).asSequence().mapNotNull { clip?.getItemAt(it)?.uri })
        .filter { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() && it.authority != ownAuthority }
        .distinct().take(MAX_SHARED_PHOTOS + 1).toList()
}

internal enum class ImportProblem(val message: Int) {
    InvalidImage(R.string.upload_invalid_jpeg), TooLarge(R.string.upload_too_large), Unreadable(R.string.upload_unreadable),
}

internal class ImportFailure(val problem: ImportProblem) : IOException()

internal class PhotoImportStore(private val cache: File, private val resolver: ContentResolver) {
    suspend fun upload(uri: Uri, destination: PhotoUpload): UploadReceipt {
        val file = File.createTempFile("gphoto-upload-", ".jpg", cache)
        try {
            val name = stage(uri, file)
            return destination.uploadJpeg(file, name)
        } finally {
            file.delete()
        }
    }

    private suspend fun stage(uri: Uri, file: File): String {
        try {
            val job = currentCoroutineContext()
            val source = resolver.openInputStream(uri) ?: throw ImportFailure(ImportProblem.Unreadable)
            source.use { input ->
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        job.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        size += read
                        if (size > MAX_JPEG_UPLOAD_BYTES) throw ImportFailure(ImportProblem.TooLarge)
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (failure: ImportFailure) {
            throw failure
        } catch (_: IOException) {
            throw ImportFailure(ImportProblem.Unreadable)
        } catch (_: SecurityException) {
            throw ImportFailure(ImportProblem.Unreadable)
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outMimeType != "image/jpeg" || options.outWidth <= 0 || options.outHeight <= 0) {
            throw ImportFailure(ImportProblem.InvalidImage)
        }
        val displayName = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: RuntimeException) {
            null
        }
        val stem = displayName.orEmpty().substringBeforeLast('.')
            .replace(unsafeFilenameCharacters, "_").trim().trim('.').take(50).ifBlank { "gPhoto" }
        return "$stem.jpg"
    }

    private companion object {
        val unsafeFilenameCharacters = Regex("""[\p{Cntrl}\p{Cf}/\\]""")
    }
}
