package com.gphoto.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.IOException
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ResponseBody

class ApplePhotoLibrary(private val client: AppleClient) :
    PhotoLibrary, PhotoAccess, PhotoTrash, VideoLibrary, PhotoUpload, SizedPhotoThumbnails {
    // Every photo is returned as an asset and a master record. The service accepts 200 records per query.
    override val pageSize = 100
    val cacheAccountId get() = client.photoAccountId

    private data class CachedDateIndex(
        val session: AppleClient.Services, val loadedAtNanos: Long, val index: PhotoDateIndex?,
    )

    private val dateIndexLock = Mutex()
    private var cachedDateIndex: CachedDateIndex? = null
    private val browseOrderLock = Mutex()
    @Volatile private var browseOrder: Pair<AppleClient.Services, Boolean>? = null

    suspend fun checkPhotoAccess() = client.checkPhotoAccess()

    override suspend fun uploadJpeg(file: File, filename: String): UploadReceipt =
        client.uploadJpeg(file, filename).also { if (it == UploadReceipt.Accepted) invalidateDateIndex() }

    suspend fun invalidateDateIndex() = dateIndexLock.withLock { cachedDateIndex = null }

    override suspend fun requestPhotoAccess() = client.requestPhotoAccess()

    private suspend fun rankedRecords(cursor: Long, limit: Int, keys: List<String>, descending: Boolean) =
        client.queryPhotos(mapOf(
            "query" to mapOf(
                "recordType" to "CPLAssetAndMasterByAssetDateWithoutHiddenOrDeleted",
                "filterBy" to listOf(
                    filter("direction", "STRING", if (descending) "DESCENDING" else "ASCENDING"),
                    filter("startRank", "INT64", cursor),
                ),
            ),
            "resultsLimit" to 2 * limit,
            "desiredKeys" to keys,
            "zoneID" to PRIMARY_ZONE,
        ))

    override suspend fun page(cursor: Long, limit: Int): PhotoPage = loadPage(cursor, limit, newestFirst = false)

    override suspend fun browsePage(cursor: Long, limit: Int): PhotoPage {
        require(cursor >= 0 && limit in 1..pageSize)
        val session = client.photoSession
        if (session != null) {
            matchingBrowseOrder()?.let { return loadPage(cursor, limit, newestFirst = true, descending = it) }
            val initial = browseOrderLock.withLock {
                if (matchingBrowseOrder() != null) return@withLock null
                val batch = loadPage(0, pageSize, newestFirst = true, descending = true)
                // Use capture dates to confirm the service's rank direction before paging.
                val dates = batch.photos.mapNotNull { it.metadata.capturedAt }
                val descending = dates.size < 2 || dates.first() >= dates.last()
                val newest = if (descending) batch else loadPage(0, pageSize, newestFirst = true, descending = false)
                if (client.photoSession === session) browseOrder = session to descending
                newest
            }
            if (initial != null && cursor == 0L) {
                return if (initial.photos.size <= limit) initial
                else PhotoPage(initial.photos.take(limit), limit.toLong())
            }
        }
        return loadPage(cursor, limit, newestFirst = true)
    }

    private fun matchingBrowseOrder(): Boolean? =
        browseOrder?.takeIf { it.first === client.photoSession }?.second

    private suspend fun loadPage(
        cursor: Long, limit: Int, newestFirst: Boolean,
        descending: Boolean = newestFirst && (matchingBrowseOrder() ?: true),
    ): PhotoPage {
        require(cursor >= 0 && limit in 1..pageSize)
        val result = rankedRecords(cursor, limit, PHOTO_KEYS, descending)
        val records = records(result.json)
        val masters = records.filter { it.string("recordType") == "CPLMaster" }.associateBy { it.string("recordName") }
        val assets = records.filter { it.string("recordType") == "CPLAsset" }.take(limit)
        val photos = assets.map { asset ->
            val id = asset.string("recordName") ?: invalidResponse()
            val masterRef = masterReference(asset) ?: invalidResponse()
            val master = masters[masterRef] ?: invalidResponse()
            photo(id, master, asset, result.session)
        }
        if (records.isNotEmpty() && photos.isEmpty()) invalidResponse()
        // The Photos rank counts returned assets, including repetitions, independent of UI deduplication.
        return PhotoPage(photos, (cursor + assets.size).takeIf { assets.isNotEmpty() && it > cursor })
    }

    override suspend fun findDate(period: PhotoDateRange): DatedPhotoPage? = findDate(period, newestFirst = false)

    override suspend fun findBrowseDate(period: PhotoDateRange): DatedPhotoPage? {
        if (matchingBrowseOrder() == null) browsePage(0)
        return findDate(period, newestFirst = true)
    }

    private suspend fun findDate(period: PhotoDateRange, newestFirst: Boolean): DatedPhotoPage? {
        val hint = dateIndex()?.hint(period, newestFirst)
        if (hint != null) {
            try {
                findDateAtHint(period, hint, newestFirst)?.let { return it.page }
            } catch (failure: AppleFailure) {
                if (failure.reason != FailureReason.InvalidResponse) throw failure
            } catch (_: DateIndexUnavailable) {
                // A stale distribution can disagree with the live ranked listing.
            }
        }
        try {
            val count = photoCount()
            if (count != null && count > 0) {
                val edgeSize = minOf(count, YEAR_EDGE_SAMPLE.toLong()).toInt()
                val first = dateAt(0, newestFirst) ?: datedRanks(0, edgeSize, newestFirst).firstOrNull()
                val last = dateAt(count - 1, newestFirst) ?: datedRanks(count - edgeSize, edgeSize, newestFirst).lastOrNull()
                if (first != null && last != null) {
                    return findRankedDate(period, first, last, newestFirst)
                }
            }
        } catch (failure: AppleFailure) {
            if (failure.reason != FailureReason.InvalidResponse) throw failure
        } catch (_: DateIndexUnavailable) {
            // Fall back to the same paged listing used by the gallery.
        }
        return scanForDate(period) { loadPage(it, pageSize, newestFirst) }
    }

    override suspend fun yearSpan(zone: ZoneId): PhotoYearSpan? {
        dateIndex()?.yearSpan(zone)?.let { return it }
        try {
            val count = photoCount()?.takeIf { it > 0 } ?: return null
            val span = minOf(count, YEAR_EDGE_SAMPLE.toLong()).toInt()
            val first = datedRanks(0, span)
            val last = if (count <= span) first else datedRanks(count - span, span)
            val firstYear = first.firstOrNull()?.date?.atZone(zone)?.year?.takeIf { it in 1..9999 } ?: return null
            val lastYear = last.lastOrNull()?.date?.atZone(zone)?.year?.takeIf { it in 1..9999 } ?: return null
            return PhotoYearSpan(firstYear, lastYear)
        } catch (failure: AppleFailure) {
            if (failure.reason != FailureReason.InvalidResponse) throw failure
            return null
        }
    }

    private suspend fun dateIndex(): PhotoDateIndex? = dateIndexLock.withLock {
        val session = client.photoSession ?: return@withLock null
        val cached = cachedDateIndex
        if (cached != null && cached.session === session) {
            val ttl = if (cached.index == null) MISSING_DATE_INDEX_TTL_NANOS else DATE_INDEX_TTL_NANOS
            if (System.nanoTime() - cached.loadedAtNanos < ttl) return@withLock cached.index
        }
        val index = try {
            val response = client.lookupPhotoMetadata(session, mapOf(
                "zoneID" to PRIMARY_ZONE,
                "records" to listOf(mapOf("recordName" to DATE_INDEX_RECORD)),
            ))
            val record = records(response).firstOrNull {
                it.string("recordName") == DATE_INDEX_RECORD && it.string("recordType") == "CPLLibraryInfo"
            }
            (record?.value("cplAssetDistribution") as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)
                ?.asString?.let(PhotoDateIndex::decode)
        } catch (failure: AppleFailure) {
            if (failure.reason != FailureReason.InvalidResponse) throw failure
            null
        }
        cachedDateIndex = CachedDateIndex(session, System.nanoTime(), index)
        index
    }

    private data class VerifiedDate(val page: DatedPhotoPage?)

    private suspend fun findDateAtHint(
        period: PhotoDateRange, hint: PhotoDateIndex.RankHint, newestFirst: Boolean,
    ): VerifiedDate? {
        // Check the previous rank in the same page. An edited library may have shifted the index.
        val start = (hint.firstRank - 1).coerceAtLeast(0)
        val page = loadPage(start, pageSize, newestFirst)
        fun beforePeriod(date: Instant): Boolean = if (newestFirst) date >= period.endExclusive else date < period.start
        val firstDate = page.photos.firstOrNull()?.metadata?.capturedAt
        if (start > 0 && (firstDate == null || !beforePeriod(firstDate))) return null
        val dated = page.photos.mapIndexedNotNull { index, photo ->
            photo.metadata.capturedAt?.let { RankedDate(start + index, it) }
        }
        if (!dated.zipWithNext().all { (left, right) -> if (newestFirst) left.date >= right.date else left.date <= right.date }) return null
        page.photos.firstOrNull { it.metadata.capturedAt in period }?.let {
            return VerifiedDate(DatedPhotoPage(start, page, it))
        }

        // The requested date can lie deep inside a bucket. Refine within that bucket.
        val left = dated.lastOrNull() ?: return null
        if (!beforePeriod(left.date)) return VerifiedDate(null)
        if (left.rank >= hint.checkThroughRank) return null
        val right = dateAt(hint.checkThroughRank, newestFirst) ?: return null
        if (beforePeriod(right.date)) return null
        return VerifiedDate(findRankedDate(period, left, right, newestFirst))
    }

    private data class RankedDate(val rank: Long, val date: Instant)

    private suspend fun datedRanks(rank: Long, limit: Int, newestFirst: Boolean = false): List<RankedDate> =
        records(rankedRecords(rank, limit, listOf("assetDate"), newestFirst && (matchingBrowseOrder() ?: true)).json)
            .asSequence().filter { it.string("recordType") == "CPLAsset" }.take(limit)
            .mapIndexedNotNull { offset, asset -> captureDate(asset)?.let { RankedDate(rank + offset, it) } }.toList()

    private suspend fun photoCount(): Long? {
        val result = client.queryPhotos(mapOf(
            "query" to mapOf(
                "recordType" to "HyperionIndexCountLookup",
                "filterBy" to mapOf(
                    "fieldName" to "indexCountID",
                    "fieldValue" to mapOf("type" to "STRING_LIST", "value" to listOf("CPLAssetByAssetDateWithoutHiddenOrDeleted")),
                    "comparator" to "IN",
                ),
            ),
            "resultsLimit" to 1,
            "zoneWide" to true,
            "zoneID" to PRIMARY_ZONE,
        ))
        return (records(result.json).firstOrNull()?.value("itemCount") as? JsonPrimitive)?.asString?.toLongOrNull()
    }

    private suspend fun dateAt(rank: Long, newestFirst: Boolean): RankedDate? = datedRanks(rank, 1, newestFirst).firstOrNull()

    private suspend fun findRankedDate(
        period: PhotoDateRange, first: RankedDate, last: RankedDate, newestFirst: Boolean,
    ): DatedPhotoPage? {
        val ascending = first.date <= last.date
        var low = first.rank
        var high = last.rank + 1
        var candidate: RankedDate? = null
        while (low < high) {
            val mid = low + (high - low) / 2
            var probe = when (mid) {
                first.rank -> first
                last.rank -> last
                else -> dateAt(mid, newestFirst)
            }
            if (probe == null) {
                val limit = minOf(high - mid, YEAR_EDGE_SAMPLE.toLong())
                probe = datedRanks(mid, limit.toInt(), newestFirst).firstOrNull()
                if (probe == null) {
                    if (limit < high - mid) throw DateIndexUnavailable()
                    high = mid
                    continue
                }
            }
            if (if (ascending) probe.date < period.start else probe.date >= period.endExclusive) {
                low = probe.rank + 1
            } else {
                high = mid
                candidate = probe
            }
        }
        if (candidate == null || candidate.date !in period) return null
        val page = loadPage(candidate.rank, pageSize, newestFirst)
        val match = page.photos.firstOrNull { it.metadata.capturedAt in period } ?: throw DateIndexUnavailable()
        return DatedPhotoPage(candidate.rank, page, match)
    }

    private fun records(body: JsonObject): List<JsonObject> {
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
        return (body.get("records") as? JsonArray)?.map { it as? JsonObject ?: invalidResponse() }
            ?: invalidResponse()
    }

    override fun canMoveToTrash(photo: Photo) = photo.sources?.trashRecord != null

    override suspend fun moveToTrash(photo: Photo) {
        val sources = photo.sources
        val target = sources?.trashRecord ?: throw AppleFailure(FailureReason.TrashRejected, phase = ApplePhase.Trash)
        val reply = client.updatePhoto(sources.session, mapOf(
            "atomic" to true,
            "zoneID" to target.zone,
            "operations" to listOf(mapOf(
                "operationType" to "update",
                "record" to mapOf(
                    "recordName" to photo.id,
                    "recordType" to "CPLAsset",
                    "recordChangeTag" to target.changeTag,
                    "fields" to mapOf("isDeleted" to mapOf("value" to 1)),
                ),
            )),
        ))
        val record = (reply.get("records") as? JsonArray)?.singleOrNull() as? JsonObject
        if (reply.string("serverErrorCode") != null || record?.string("serverErrorCode") != null) {
            throw AppleFailure(FailureReason.TrashRejected, phase = ApplePhase.Trash)
        }
        if (record?.string("recordName") != photo.id ||
            record.string("recordType") != "CPLAsset" ||
            (record.value("isDeleted") as? JsonPrimitive)?.asString != "1"
        ) {
            throw AppleFailure(FailureReason.TrashUnconfirmed, phase = ApplePhase.Trash)
        }
        invalidateDateIndex()
    }

    override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray? = readRendition(
        photo, { if (size == PreviewSize.Thumbnail) it.thumbnails else it.details },
    ) { body, _ -> readPreviewBytes(body) }

    override suspend fun thumbnail(photo: Photo, longestEdge: Int): PhotoThumbnail? {
        require(longestEdge > 0)
        return readRendition(photo, { renditions ->
            val scaled = renditions.scaledThumbnail?.takeIf { longestEdge <= MAX_SCALED_THUMBNAIL }
                ?.replace("\${f}", "public.jpeg")?.replace("\${m}", longestEdge.toString())
                ?.let { MediaResource(it, null, scaledThumbnail = true) }
            listOfNotNull(scaled) + renditions.thumbnails
        }) { body, resource ->
            val bytes = readPreviewBytes(body)
            if (resource.scaledThumbnail && (bytes.size < 2 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte())) {
                invalidResponse()
            }
            PhotoThumbnail(bytes, resource.scaledThumbnail)
        }
    }

    private fun readPreviewBytes(body: ResponseBody): ByteArray {
        val source = body.source()
        if (source.request(12L * 1024 * 1024 + 1)) invalidResponse()
        return source.readByteArray()
    }

    override suspend fun video(photo: Photo, purpose: VideoPurpose, destination: OutputStream): Boolean {
        require(photo.isVideo)
        return readRendition(photo, { renditions ->
            val candidates = when (purpose) {
                VideoPurpose.Poster -> listOfNotNull(renditions.smallVideo)
                VideoPurpose.Playback -> listOfNotNull(
                    renditions.mediumVideo, renditions.fullVideo, renditions.original, renditions.smallVideo,
                )
            }
            candidates.filter { it.bytes == null || it.bytes <= purpose.byteLimit }
        }) { body, resource ->
            copyMedia(body, resource.bytes, destination, purpose.byteLimit)
            true
        } ?: false
    }

    override suspend fun download(photo: Photo, destination: OutputStream) {
        readRendition(photo, { listOfNotNull(it.original) }) { body, resource ->
            copyMedia(body, resource.bytes, destination, Long.MAX_VALUE)
        } ?: invalidResponse()
    }

    private suspend fun <T : Any> readRendition(
        photo: Photo,
        select: (Renditions) -> List<MediaResource>,
        read: (ResponseBody, MediaResource) -> T,
    ): T? {
        val sources = photo.sources ?: return null
        val initial = sources.renditions
        try {
            return readCandidates(sources.session, select(initial), read)
        } catch (failure: AppleFailure) {
            if (!failure.expiredLink) throw failure
            val renewed = sources.renewal.withLock {
                if (sources.renditions === initial) {
                    sources.renditions = refreshRenditions(photo.id, sources)
                }
                sources.renditions
            }
            return readCandidates(sources.session, select(renewed), read)
        }
    }

    private suspend fun <T : Any> readCandidates(
        session: AppleClient.Services,
        resources: List<MediaResource>,
        read: (ResponseBody, MediaResource) -> T,
    ): T? {
        var expired: AppleFailure? = null
        for (resource in resources.distinctBy { it.url }) {
            try {
                return client.readMedia(session, resource.url) { read(it, resource) }
            } catch (failure: AppleFailure) {
                if (failure.expiredLink) expired = failure
                else if (!resource.scaledThumbnail || failure.reason != FailureReason.InvalidResponse) throw failure
            }
        }
        expired?.let { throw it }
        return null
    }

    private suspend fun refreshRenditions(id: String, sources: MediaSources): Renditions {
        val response = client.lookupMedia(sources.session, mapOf(
            "zoneID" to sources.zone,
            "records" to listOf(mapOf("recordName" to id), mapOf("recordName" to sources.masterId)),
            "desiredKeys" to PHOTO_KEYS,
        ))
        val records = (response.get("records") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: invalidResponse()
        val asset = records.singleOrNull { it.string("recordName") == id && it.string("recordType") == "CPLAsset" }
            ?: invalidResponse()
        val master = records.singleOrNull {
            it.string("recordName") == sources.masterId && it.string("recordType") == "CPLMaster"
        } ?: invalidResponse()
        if (masterReference(asset) != sources.masterId || (asset.value("isDeleted") as? JsonPrimitive)?.asString == "1") {
            invalidResponse()
        }
        return renditions(asset, master)
    }

    private fun copyMedia(body: ResponseBody, recordedSize: Long?, destination: OutputStream, limit: Long) {
        val headerSize = body.contentLength().takeIf { it >= 0 }
        if ((recordedSize ?: 0) > limit || (headerSize ?: 0) > limit) throw VideoLimitExceeded()
        if (recordedSize != null && headerSize != null && recordedSize != headerSize) invalidResponse()
        val expected = recordedSize ?: headerSize
        val input = body.byteStream()
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            copied += count
            if (copied > limit) throw VideoLimitExceeded()
            if (expected != null && copied > expected) invalidResponse()
            try {
                destination.write(buffer, 0, count)
            } catch (_: IOException) {
                throw LocalWriteFailure()
            }
        }
        if (copied == 0L || expected != null && copied != expected) invalidResponse()
    }

    private val AppleFailure.expiredLink: Boolean
        get() = phase == ApplePhase.Media && httpStatus in setOf(401, 403, 404, 410)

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
        val renditions = renditions(asset, master)
        val video = renditions.smallVideo != null || renditions.mediumVideo != null || renditions.fullVideo != null ||
            type in setOf("com.apple.quicktime-movie", "public.mpeg-4", "public.movie", "public.video") ||
            ext in setOf("mov", "mp4", "m4v")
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
            capturedAt = captureDate(asset),
            width = (master.value("resOriginalWidth") as? JsonPrimitive)?.asString?.toIntOrNull()?.takeIf { it > 0 },
            height = (master.value("resOriginalHeight") as? JsonPrimitive)?.asString?.toIntOrNull()?.takeIf { it > 0 },
            bytes = renditions.original?.bytes,
            isScreenshot = (asset.value("assetSubtypeV2") as? JsonPrimitive)?.asString?.toIntOrNull() == SCREENSHOT_SUBTYPE,
        )
        val trash = trashRecord(asset)
        val sources = MediaSources(session, master.string("recordName") ?: invalidResponse(),
            trash?.zone ?: PRIMARY_ZONE, renditions, trash)
        return Photo(id, filename, mime, video, metadata, sources, asset.string("recordChangeTag"))
    }

    private fun captureDate(asset: JsonObject): Instant? =
        (asset.value("assetDate") as? JsonPrimitive)?.asString?.toLongOrNull()
            ?.takeUnless { it == 0L }?.let(Instant::ofEpochMilli)

    private fun trashRecord(asset: JsonObject): TrashRecord? {
        val changeTag = asset.string("recordChangeTag") ?: return null
        val zone = asset.get("zoneID") as? JsonObject ?: return TrashRecord(changeTag, PRIMARY_ZONE)
        if (zone.string("zoneName") != PRIMARY_ZONE["zoneName"]) return null
        val owner = zone.string("ownerRecordName")
        return TrashRecord(changeTag, if (owner == null) PRIMARY_ZONE else PRIMARY_ZONE + ("ownerRecordName" to owner))
    }

    private fun masterReference(asset: JsonObject): String? =
        (asset.value("masterRef") as? JsonObject)?.string("recordName")

    private fun renditions(asset: JsonObject, master: JsonObject): Renditions {
        fun resource(key: String) = resource(key, asset, master)
        val thumbnail = resource("resJPEGThumbRes")
        val medium = resource("resJPEGMedRes")
        val large = resource("resJPEGLargeRes")
        return Renditions(
            thumbnails = listOfNotNull(thumbnail, medium, large),
            scaledThumbnail = listOf(asset, master).firstNotNullOfOrNull { record ->
                val fields = record["pluginFields"] as? JsonObject
                val field = "dynamic_resJPEGThumbResScaledTemplate"
                (fields?.string(field) ?: (fields?.get(field) as? JsonObject)?.string("value"))
                    ?.takeIf { "\${f}" in it && "\${m}" in it }
            },
            details = listOfNotNull(medium, large, thumbnail),
            original = resource("resOriginalRes", master, asset),
            smallVideo = resource("resVidSmallRes"),
            mediumVideo = resource("resVidMedRes"),
            fullVideo = resource("resVidFullRes"),
        )
    }

    private fun resource(key: String, asset: JsonObject, master: JsonObject): MediaResource? =
        listOf(asset, master).firstNotNullOfOrNull { record ->
            val field = record.value(key) as? JsonObject ?: return@firstNotNullOfOrNull null
            val url = field.string("downloadURL") ?: return@firstNotNullOfOrNull null
            MediaResource(url, field.string("size")?.toLongOrNull()?.takeIf { it >= 0 })
        }

    private fun JsonObject.value(key: String) =
        (((get("fields") as? JsonObject)?.get(key) as? JsonObject)?.get("value"))?.takeUnless { it.isJsonNull }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.asString?.takeIf(String::isNotBlank)

    private fun filter(field: String, type: String, value: Any) =
        mapOf("fieldName" to field, "fieldValue" to mapOf("type" to type, "value" to value), "comparator" to "EQUALS")

    private class DateIndexUnavailable : Exception()

    private companion object {
        const val DATE_INDEX_RECORD = "PrimarySync-0000-CI-CPLAssetByAssetDateWithoutHiddenOrDeleted"
        const val DATE_INDEX_TTL_NANOS = 5L * 60 * 1_000_000_000
        const val MISSING_DATE_INDEX_TTL_NANOS = 60L * 1_000_000_000
        const val YEAR_EDGE_SAMPLE = 8
        const val SCREENSHOT_SUBTYPE = 3
        const val MAX_SCALED_THUMBNAIL = 480
        val PHOTO_KEYS = listOf(
            "masterRef", "recordChangeTag", "filenameEnc", "itemType", "isDeleted", "resOriginalRes",
            "resOriginalFileType", "resOriginalWidth", "resOriginalHeight", "assetDate", "assetSubtypeV2", "resJPEGThumbRes",
            "resJPEGMedRes", "resJPEGLargeRes", "resVidSmallRes", "resVidMedRes", "resVidFullRes",
        )
        val PRIMARY_ZONE = mapOf("zoneName" to "PrimarySync", "zoneType" to "REGULAR_CUSTOM_ZONE")
    }
}

class LocalWriteFailure : RuntimeException()

class VideoLimitExceeded : RuntimeException()

internal class MediaSources(
    val session: AppleClient.Services,
    val masterId: String,
    val zone: Map<String, String>,
    initialRenditions: Renditions,
    val trashRecord: TrashRecord?,
) {
    @Volatile var renditions = initialRenditions
    val renewal = Mutex()
}

internal class Renditions(
    val thumbnails: List<MediaResource>,
    val scaledThumbnail: String?,
    val details: List<MediaResource>,
    val original: MediaResource?,
    val smallVideo: MediaResource?,
    val mediumVideo: MediaResource?,
    val fullVideo: MediaResource?,
)

internal class MediaResource(val url: String, val bytes: Long?, val scaledThumbnail: Boolean = false)

internal class TrashRecord(val changeTag: String, val zone: Map<String, String>)
