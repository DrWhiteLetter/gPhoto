package com.gphoto

import android.util.AtomicFile
import com.gphoto.core.Photo
import com.gphoto.core.PhotoMetadata
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class GallerySnapshot(val startRank: Long, val photos: List<Photo>)

internal class GalleryDiskCache(directory: File) {
    private val cloudRoot = File(directory, "gphoto-gallery-v1/cloud")
    val demo = Account(File(directory, "gphoto-gallery-v1/demo"))
    private var cloud: Account? = null

    @Synchronized
    fun openCloud(accountId: String): Account {
        val name = digest(accountId)
        cloud?.takeIf { it.directory.name == name }?.let { return it }
        cloud?.discard()
        cloudRoot.listFiles().orEmpty().filter { it.name != name }.forEach { it.deleteRecursively() }
        return Account(File(cloudRoot, name)).also { cloud = it }
    }

    @Synchronized
    fun clearCloud() {
        cloud?.discard()
        cloud = null
        cloudRoot.deleteRecursively()
    }

    class Account(internal val directory: File) {
        private val thumbnails = File(directory, "thumbnails")
        private val snapshot = AtomicFile(File(directory, "newest-photos.json"))
        private var valid = true
        private var diskBytes = 0L
        private val entries = lazy {
            LinkedHashMap<String, Long>(16, 0.75f, true).apply {
                thumbnails.listFiles().orEmpty().filter { it.isFile }.sortedBy(File::lastModified).forEach { file ->
                    val bytes = file.length()
                    if (file.name.endsWith(".thumb") && bytes in 1..MAX_BYTES.toLong()) {
                        put(file.name, bytes)
                        diskBytes += bytes
                    } else {
                        file.delete()
                    }
                }
            }
        }

        @Synchronized
        fun readThumbnail(photo: Photo, size: ThumbnailSize? = null): ByteArray? {
            if (!valid) return null
            val name = thumbnailName(photo, size) ?: return null
            val file = File(thumbnails, name)
            if (!file.isFile || file.length() !in 1..MAX_BYTES.toLong()) return null
            return try {
                file.readBytes().also {
                    if (entries.isInitialized()) entries.value[name]
                    val now = System.currentTimeMillis()
                    if (now - file.lastModified() >= TOUCH_INTERVAL_MS) file.setLastModified(now)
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
                while (index.size > MAX_ENTRIES || diskBytes > DISK_LIMIT) {
                    val entry = oldest.next()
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
            snapshot.delete()
        }

        @Synchronized
        fun readSnapshot(): GallerySnapshot? {
            if (!valid) return null
            return try {
                val contents = snapshot.openRead().use { stream ->
                    val bytes = ByteArray(MAX_SNAPSHOT_BYTES + 1)
                    var length = 0
                    while (length < bytes.size) {
                        val read = stream.read(bytes, length, bytes.size - length)
                        if (read < 0) break
                        length += read
                    }
                    if (length > MAX_SNAPSHOT_BYTES) return null
                    bytes.decodeToString(endIndex = length)
                }
                val json = JSONObject(contents)
                val start = json.getLong("rank").takeIf { it >= 0 } ?: return null
                val items = json.getJSONArray("photos")
                if (items.length() !in 1..MAX_SNAPSHOT_PHOTOS) return null
                GallerySnapshot(start, List(items.length()) { readPhoto(items.getJSONObject(it)) })
            } catch (_: IOException) {
                null
            } catch (_: JSONException) {
                null
            }
        }

        @Synchronized
        fun writeSnapshot(viewport: GallerySnapshot) {
            if (!valid) return
            if (viewport.photos.isEmpty()) {
                snapshot.delete()
                return
            }
            val items = JSONArray()
            viewport.photos.take(MAX_SNAPSHOT_PHOTOS).forEach { items.put(writePhoto(it)) }
            val bytes = JSONObject().put("rank", viewport.startRank).put("photos", items).toString().encodeToByteArray()
            if (bytes.size > MAX_SNAPSHOT_BYTES) return
            val stream = try {
                snapshot.startWrite()
            } catch (_: IOException) {
                return
            }
            try {
                stream.write(bytes)
                snapshot.finishWrite(stream)
            } catch (_: IOException) {
                snapshot.failWrite(stream)
            }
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
        const val MAX_SNAPSHOT_PHOTOS = 300
        private const val MAX_SNAPSHOT_BYTES = 1024 * 1024
        private const val MAX_ENTRIES = 2_500
        private const val DISK_LIMIT = 128L * 1024 * 1024
        private const val TOUCH_INTERVAL_MS = 60_000
        private const val HEX_DIGITS = "0123456789abcdef"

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

        private fun writePhoto(photo: Photo) = JSONObject()
            .put("id", photo.id).put("filename", photo.filename).put("mime", photo.mimeType)
            .put("video", photo.isVideo).put("revision", photo.previewRevision)
            .put("date", photo.metadata.capturedAt?.toEpochMilli()).put("width", photo.metadata.width)
            .put("height", photo.metadata.height).put("screenshot", photo.metadata.isScreenshot)

        private fun readPhoto(json: JSONObject) = Photo(
            id = json.getString("id"), filename = json.optString("filename").ifEmpty { null },
            mimeType = json.getString("mime"), isVideo = json.optBoolean("video"),
            metadata = PhotoMetadata(
                capturedAt = if (json.has("date")) Instant.ofEpochMilli(json.getLong("date")) else null,
                width = json.optInt("width").takeIf { it > 0 },
                height = json.optInt("height").takeIf { it > 0 },
                isScreenshot = json.optBoolean("screenshot"),
            ),
            previewRevision = json.optString("revision").ifEmpty { null },
        )
    }
}
