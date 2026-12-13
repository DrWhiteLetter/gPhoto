package com.gphoto

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class PhotoShareProvider : FileProvider()
internal class ShareLimitExceeded : RuntimeException()

internal class PhotoShareStore(context: Context) {
    private val context = context.applicationContext
    private val root = File(context.cacheDir, "photo-share")

    fun prune() {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
        root.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
    }

    suspend fun prepare(library: PhotoLibrary, photos: List<Photo>, safeName: (Photo) -> String): Intent {
        require(photos.isNotEmpty())
        if (photos.size > MAX_ITEMS) throw ShareLimitExceeded()
        var staged: File? = null
        var retainedForSharing = false
        try {
            val result = withContext(Dispatchers.IO) {
                prune()
                if (!root.isDirectory && !root.mkdirs()) throw IOException("Share staging unavailable")
                val retained = root.walkTopDown().filter(File::isFile).sumOf(File::length)
                // Recent grants may still be in use. Reject before creating files or fetching originals.
                if (retained >= STORAGE_LIMIT) throw ShareLimitExceeded()
                val limit = minOf(SHARE_LIMIT, STORAGE_LIMIT - retained)
                val folder = Files.createTempDirectory(root.toPath(), "share-").toFile()
                staged = folder
                val remaining = AtomicLong(limit)
                val slots = Semaphore(2)
                val files = coroutineScope {
                    photos.mapIndexed { index, photo ->
                        async {
                            slots.withPermit {
                                val job = currentCoroutineContext()
                                val subfolder = File(folder, index.toString())
                                if (!subfolder.mkdir()) throw IOException("Share staging unavailable")
                                val target = File(subfolder, safeName(photo))
                                target.outputStream().buffered(64 * 1024).use { file ->
                                    library.download(photo, object : OutputStream() {
                                        override fun write(value: Int) {
                                            job.ensureActive()
                                            if (remaining.decrementAndGet() < 0) throw ShareLimitExceeded()
                                            file.write(value)
                                        }

                                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                            job.ensureActive()
                                            if (remaining.addAndGet(-length.toLong()) < 0) throw ShareLimitExceeded()
                                            file.write(bytes, offset, length)
                                        }
                                    })
                                }
                                FileProvider.getUriForFile(context, "${context.packageName}.share", target)
                            }
                        }
                    }.awaitAll()
                }
                val types = photos.map(Photo::mimeType).distinct()
                val typeFamilies = types.map { it.substringBefore('/') }.distinct()
                val mime = types.singleOrNull() ?: typeFamilies.singleOrNull()?.let { "$it/*" } ?: "*/*"
                val clip = ClipData(ClipDescription("", arrayOf(mime)), ClipData.Item(files.first()))
                files.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                val intent = if (files.size == 1) {
                    Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, files.single())
                } else {
                    Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
                }
                intent.setType(mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = clip
                currentCoroutineContext().ensureActive()
                intent
            }
            retainedForSharing = true
            return result
        } finally {
            if (!retainedForSharing) {
                withContext(NonCancellable + Dispatchers.IO) { staged?.deleteRecursively() }
            }
        }
    }

    private companion object {
        const val MAX_ITEMS = 100
        const val SHARE_LIMIT = 256L * 1024 * 1024
        const val STORAGE_LIMIT = 512L * 1024 * 1024
    }
}
