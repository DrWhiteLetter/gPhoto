package com.gphoto.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.util.Base64

class ApplePhotoLibrary(private val client: AppleClient) : PhotoLibrary, PhotoAccess {
    override suspend fun requestPhotoAccess() = client.requestPhotoAccess()

    override suspend fun page(cursor: Long): PhotoPage {
        require(cursor >= 0)
        val result = client.queryPhotos(mapOf(
            "query" to mapOf(
                "recordType" to "CPLAssetAndMasterByAssetDateWithoutHiddenOrDeleted",
                "filterBy" to listOf(filter("direction", "STRING", "ASCENDING"), filter("startRank", "INT64", cursor)),
            ),
            "resultsLimit" to 2 * PAGE_SIZE,
            "desiredKeys" to listOf("masterRef", "filenameEnc", "itemType", "resOriginalRes",
                "resOriginalFileType", "resOriginalWidth", "resOriginalHeight", "assetDate", "resJPEGThumbRes", "resJPEGMedRes", "resJPEGLargeRes", "resVidSmallRes"),
            "zoneID" to mapOf("zoneName" to "PrimarySync", "zoneType" to "REGULAR_CUSTOM_ZONE"),
        ))
        val body = result.json
        val error = body.string("serverErrorCode")
        if (error != null) {
            val reason = when (error) {
                "ACCESS_DENIED", "PERMISSION_DENIED", "AUTHENTICATION_REQUIRED", "AUTHENTICATION_FAILED",
                "ZONE_NOT_FOUND" -> FailureReason.PhotoAccessDenied
                "SERVICE_UNAVAILABLE", "TRY_AGAIN_LATER" -> FailureReason.ServiceUnavailable
                else -> FailureReason.InvalidResponse
            }
            throw AppleFailure(reason, phase = ApplePhase.Photos)
        }
        val records = (body.get("records") as? JsonArray)?.map { it as? JsonObject ?: invalidResponse() }
            ?: invalidResponse()
        val masters = records.filter { it.string("recordType") == "CPLMaster" }.associateBy { it.string("recordName") }
        val assets = records.filter { it.string("recordType") == "CPLAsset" }
        val photos = assets.map { asset ->
            val id = asset.string("recordName") ?: invalidResponse()
            val masterRef = (asset.value("masterRef") as? JsonObject)?.string("recordName") ?: invalidResponse()
            val master = masters[masterRef] ?: invalidResponse()
            photo(id, master, asset, result.session)
        }
        if (records.isNotEmpty() && photos.isEmpty()) invalidResponse()
        // The Photos rank counts returned assets, including repetitions, independent of UI deduplication.
        return PhotoPage(photos, (cursor + assets.size).takeIf { assets.isNotEmpty() && it > cursor })
    }

    override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray? {
        val sources = photo.sources ?: return null
        val url = when (size) {
            PreviewSize.Thumbnail -> sources.thumbnail
            PreviewSize.Detail -> sources.detail ?: sources.thumbnail
        } ?: return null
        return client.readMedia(sources.session, url) { body ->
            val source = body.source()
            if (source.request(12L * 1024 * 1024 + 1)) invalidResponse()
            source.readByteArray()
        }
    }

    override suspend fun download(photo: Photo, destination: OutputStream) {
        val sources = photo.sources ?: invalidResponse()
        val original = sources.original ?: invalidResponse()
        client.readMedia(sources.session, original) { body ->
            val expected = photo.metadata.bytes ?: body.contentLength().takeIf { it >= 0 }
            val headerSize = body.contentLength()
            if (expected != null && headerSize >= 0 && expected != headerSize) invalidResponse()
            val input = body.byteStream()
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                copied += count
                if (expected != null && copied > expected) invalidResponse()
                try {
                    destination.write(buffer, 0, count)
                } catch (_: IOException) {
                    throw LocalWriteFailure()
                }
            }
            if (copied == 0L || expected != null && copied != expected) invalidResponse()
        }
    }

    private fun photo(id: String, master: JsonObject, asset: JsonObject, session: AppleClient.Services): Photo {
        val filename = (master.value("filenameEnc") as? JsonPrimitive)?.asString?.let {
            try {
                Base64.getDecoder().decode(it).decodeToString(throwOnInvalidSequence = true)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.nio.charset.CharacterCodingException) {
                null
            }
        }
        val type = (master.value("resOriginalFileType") as? JsonPrimitive)?.asString
        val ext = filename?.substringAfterLast('.', "")?.lowercase()
        val video = master.value("resVidSmallRes") != null || asset.value("resVidSmallRes") != null ||
            type in setOf("com.apple.quicktime-movie", "public.mpeg-4", "public.movie", "public.video") ||
            ext in setOf("mov", "mp4", "m4v")
        val original = (master.value("resOriginalRes") ?: asset.value("resOriginalRes")) as? JsonObject
        val thumb = resource("resJPEGThumbRes", asset, master)
        val detail = resource("resJPEGMedRes", asset, master) ?: resource("resJPEGLargeRes", asset, master)
        val mime = when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "heic", "heif" -> "image/heic"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "tif", "tiff" -> "image/tiff"
            "webp" -> "image/webp"
            "dng" -> "image/x-adobe-dng"
            "mov" -> "video/quicktime"
            "mp4", "m4v" -> "video/mp4"
            else -> "application/octet-stream"
        }
        val metadata = PhotoMetadata(
            capturedAt = (asset.value("assetDate") as? JsonPrimitive)?.asString?.toLongOrNull()
                ?.takeUnless { it == 0L }?.let(Instant::ofEpochMilli),
            width = (master.value("resOriginalWidth") as? JsonPrimitive)?.asString?.toIntOrNull()?.takeIf { it > 0 },
            height = (master.value("resOriginalHeight") as? JsonPrimitive)?.asString?.toIntOrNull()?.takeIf { it > 0 },
            bytes = original?.string("size")?.toLongOrNull()?.takeIf { it >= 0 },
        )
        return Photo(id, filename, mime, video, metadata, MediaSources(session, thumb, detail, original?.string("downloadURL")))
    }

    private fun resource(key: String, asset: JsonObject, master: JsonObject): String? =
        ((asset.value(key) ?: master.value(key)) as? JsonObject)?.string("downloadURL")

    private fun JsonObject.value(key: String) =
        (((get("fields") as? JsonObject)?.get(key) as? JsonObject)?.get("value"))?.takeUnless { it.isJsonNull }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.asString?.takeIf(String::isNotBlank)

    private fun filter(field: String, type: String, value: Any) =
        mapOf("fieldName" to field, "fieldValue" to mapOf("type" to type, "value" to value), "comparator" to "EQUALS")

    private companion object {
        const val PAGE_SIZE = 30
    }
}

class LocalWriteFailure : RuntimeException()

internal class MediaSources(
    val session: AppleClient.Services,
    val thumbnail: String?,
    val detail: String?,
    val original: String?,
)
