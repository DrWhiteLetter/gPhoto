package com.gphoto

import android.util.AtomicFile
import com.gphoto.core.Photo
import com.gphoto.core.PhotoMetadata
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

internal class GalleryDiskCache(
    directory: File, private val maxEntries: Int = MAX_ENTRIES, private val maxDiskBytes: Long = diskLimit(directory),
) {
    private val cloudRoot = File(directory, "gphoto-gallery-v1/cloud")
    val demo = Account(File(directory, "gphoto-gallery-v1/demo"), maxEntries, maxDiskBytes)
    private var cloud: Account? = null

    @Synchronized
    fun openCloud(accountId: String): Account {
        val name = digest(accountId)
        cloud?.takeIf { it.directory.name == name }?.let { return it }
        cloud?.discard()
        cloudRoot.listFiles().orEmpty().filter { it.name != name }.forEach { it.deleteRecursively() }
        return Account(File(cloudRoot, name), maxEntries, maxDiskBytes).also { cloud = it }
    }

    /** Stop using the files until the same account signs in again. */
    @Synchronized
    fun lockCloud() {
        cloud?.close()
        cloud = null
    }

    @Synchronized
    fun clearCloud() {
        cloud?.discard()
        cloud = null
        cloudRoot.deleteRecursively()
    }

    class Account(internal val directory: File, private val maxEntries: Int, private val maxDiskBytes: Long) {
        private val thumbnails = File(directory, "thumbnails")
        private val snapshot = AtomicFile(File(directory, "photos.bin"))
        @Volatile private var valid = true
        private var diskBytes = 0L
        // Reads never wait for a writer. They report their access here for the next eviction.
        private val accessed = ConcurrentLinkedQueue<String>()
        private var pinned = emptySet<String>()
        private val entries = lazy {
            class Stored(val file: File, val bytes: Long, val modified: Long)
            LinkedHashMap<String, Long>(16, 0.75f, true).apply {
                thumbnails.listFiles().orEmpty().map { Stored(it, it.length(), it.lastModified()) }
                    .sortedBy(Stored::modified).forEach { stored ->
                        val name = stored.file.name
                        if (name.endsWith(".thumb") && stored.bytes in 1..MAX_BYTES.toLong()) {
                            put(name, stored.bytes)
                            diskBytes += stored.bytes
                        } else {
                            stored.file.delete()
                        }
                    }
            }
        }

        fun hasThumbnail(photo: Photo, size: ThumbnailSize?): Boolean =
            valid && thumbnailName(photo, size)?.let { File(thumbnails, it).isFile } == true

        fun readThumbnail(photo: Photo, size: ThumbnailSize? = null): ByteArray? {
            if (!valid) return null
            val name = thumbnailName(photo, size) ?: return null
            val file = File(thumbnails, name)
            if (!file.isFile || file.length() !in 1..MAX_BYTES.toLong()) return null
            return try {
                file.readBytes().takeIf { valid }?.also {
                    val now = System.currentTimeMillis()
                    if (now - file.lastModified() >= TOUCH_INTERVAL_MS) {
                        file.setLastModified(now)
                        accessed += name
                    }
                }
            } catch (_: IOException) {
                null
            }
        }

        @Synchronized
        fun writeThumbnail(photo: Photo, bytes: ByteArray, size: ThumbnailSize? = null) {
            if (!valid || bytes.size !in 1..MAX_BYTES) return
            val name = thumbnailName(photo, size) ?: return
            val index = entries.value
            while (true) index[accessed.poll() ?: break]
            if (!thumbnails.isDirectory && !thumbnails.mkdirs()) return
            val file = File(thumbnails, name)
            val temp = try {
                File.createTempFile("write-", ".tmp", thumbnails)
            } catch (_: IOException) {
                return
            }
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(file)) return
                diskBytes += bytes.size - (index.put(name, bytes.size.toLong()) ?: 0L)
                val oldest = index.entries.iterator()
                while ((index.size > maxEntries || diskBytes > maxDiskBytes) && oldest.hasNext()) {
                    val entry = oldest.next()
                    // The newest photos are the first screen of every start.
                    if (entry.key.substringBefore('-') in pinned) continue
                    File(thumbnails, entry.key).delete()
                    diskBytes -= entry.value
                    oldest.remove()
                }
            } catch (_: IOException) {
                // Cache failures do not affect the photo currently being displayed.
            } finally {
                temp.delete()
            }
        }

        @Synchronized
        fun removeThumbnail(photo: Photo, size: ThumbnailSize? = null) {
            if (!valid) return
            thumbnailName(photo, size)?.let { name ->
                File(thumbnails, name).delete()
                if (entries.isInitialized()) diskBytes -= entries.value.remove(name) ?: 0L
            }
        }

        @Synchronized
        fun removePhoto(photo: Photo) {
            if (!valid) return
            val prefix = digest(photo.id) + "-"
            val index = entries.value
            for (name in index.keys.filter { it.startsWith(prefix) }) {
                File(thumbnails, name).delete()
                diskBytes -= index.remove(name) ?: 0L
            }
            val saved = readPhotos() ?: return snapshot.delete()
            writePhotos(saved.filterNot { it.id == photo.id })
        }

        /** The known photo list, newest first, without any media links. */
        @Synchronized
        fun readPhotos(): List<Photo>? {
            if (!valid) return null
            return try {
                DataInputStream(snapshot.openRead().buffered()).use { input ->
                    if (input.readInt() != SNAPSHOT_VERSION) return null
                    val count = input.readInt()
                    if (count !in 1..MAX_SNAPSHOT_PHOTOS) return null
                    List(count) { readPhoto(input) }
                }.also(::pinNewest)
            } catch (_: IOException) {
                null
            }
        }

        @Synchronized
        fun writePhotos(photos: List<Photo>) {
            if (!valid) return
            if (photos.isEmpty()) {
                snapshot.delete()
                return
            }
            pinNewest(photos)
            if (!directory.isDirectory && !directory.mkdirs()) return
            val stream = try {
                snapshot.startWrite()
            } catch (_: IOException) {
                return
            }
            try {
                val output = DataOutputStream(stream.buffered(64 * 1024))
                output.writeInt(SNAPSHOT_VERSION)
                output.writeInt(minOf(photos.size, MAX_SNAPSHOT_PHOTOS))
                for (index in 0 until minOf(photos.size, MAX_SNAPSHOT_PHOTOS)) writePhoto(output, photos[index])
                output.flush()
                snapshot.finishWrite(stream)
                // Written by versions that only kept the newest 300 photos.
                File(directory, "newest-photos.json").delete()
            } catch (_: IOException) {
                snapshot.failWrite(stream)
            }
        }

        private fun pinNewest(photos: List<Photo>) {
            pinned = photos.take(PINNED_PHOTOS).mapTo(HashSet()) { digest(it.id) }
        }

        @Synchronized
        fun close() {
            valid = false
        }

        @Synchronized
        fun discard() {
            valid = false
            directory.deleteRecursively()
        }

        private fun thumbnailName(photo: Photo, size: ThumbnailSize?): String? =
            photo.previewRevision?.let {
                val suffix = size?.let { variant -> "-p${variant.pixels}" }.orEmpty()
                "${digest(photo.id)}-${digest(it)}$suffix.thumb"
            }
    }

    companion object {
        const val MAX_BYTES = 256 * 1024
        const val PINNED_PHOTOS = 300
        private const val MAX_SNAPSHOT_PHOTOS = 200_000
        private const val SNAPSHOT_VERSION = 0x67500002
        private const val MAX_ENTRIES = 40_000
        private const val TOUCH_INTERVAL_MS = 60_000
        private const val HEX_DIGITS = "0123456789abcdef"

        /** Up to 1 GiB, but no more than a fifth of the space that is still free on small devices. */
        private fun diskLimit(directory: File): Long =
            (directory.usableSpace / 5).coerceIn(128L * 1024 * 1024, 1024L * 1024 * 1024)

        private fun digest(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
            return buildString(bytes.size * 2) {
                for (byte in bytes) {
                    val value = byte.toInt() and 0xff
                    append(HEX_DIGITS[value ushr 4])
                    append(HEX_DIGITS[value and 0x0f])
                }
            }
        }

        private fun DataOutputStream.writeText(value: String?) = writeUTF(value.orEmpty())
        private fun DataInputStream.readText(): String? = readUTF().ifEmpty { null }

        private fun writePhoto(output: DataOutputStream, photo: Photo) {
            output.writeUTF(photo.id)
            output.writeText(photo.filename)
            output.writeUTF(photo.mimeType)
            output.writeText(photo.previewRevision)
            output.writeByte((if (photo.isVideo) 1 else 0) or (if (photo.metadata.isScreenshot) 2 else 0))
            output.writeLong(photo.metadata.capturedAt?.toEpochMilli() ?: Long.MIN_VALUE)
            output.writeInt(photo.metadata.width ?: 0)
            output.writeInt(photo.metadata.height ?: 0)
        }

        private fun readPhoto(input: DataInputStream): Photo {
            val id = input.readUTF()
            val filename = input.readText()
            val mimeType = input.readUTF()
            val revision = input.readText()
            val flags = input.readByte().toInt()
            val date = input.readLong()
            return Photo(
                id, filename, mimeType, isVideo = flags and 1 != 0,
                metadata = PhotoMetadata(
                    capturedAt = if (date == Long.MIN_VALUE) null else Instant.ofEpochMilli(date),
                    width = input.readInt().takeIf { it > 0 }, height = input.readInt().takeIf { it > 0 },
                    isScreenshot = flags and 2 != 0,
                ),
                previewRevision = revision, awaitingCloud = true,
            )
        }
    }
}
