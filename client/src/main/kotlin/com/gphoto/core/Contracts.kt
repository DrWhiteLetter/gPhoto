package com.gphoto.core

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId

interface SessionStore {
    fun load(): String?
    fun save(session: String)
    fun clear()
}

interface AccountSession {
    suspend fun login(username: String, password: CharArray): TwoFactorChallenge?
    suspend fun requestCode(phoneNumberId: String? = null)
    suspend fun verifyCode(code: CharArray)
    suspend fun restore(): SessionState
    suspend fun logout()
}

data class TrustedPhone(val id: String, val label: String?)
data class TwoFactorChallenge(val supportsDevice: Boolean, val phones: List<TrustedPhone>)
enum class SessionState { SignedOut, ReauthenticationRequired, Restored }

interface PhotoLibrary {
    val pageSize: Int
    suspend fun page(cursor: Long, limit: Int = pageSize): PhotoPage
    /** Rank zero is the newest end of the browsing order. */
    suspend fun browsePage(cursor: Long, limit: Int = pageSize): PhotoPage = page(cursor, limit)
    suspend fun findBrowseDate(period: PhotoDateRange): DatedPhotoPage? = findDate(period)
    suspend fun findDate(period: PhotoDateRange): DatedPhotoPage? = scanForDate(period) { page(it) }
    suspend fun yearSpan(zone: ZoneId): PhotoYearSpan? = null
    suspend fun preview(photo: Photo, size: PreviewSize): ByteArray?
    suspend fun download(photo: Photo, destination: OutputStream)
}

data class PhotoYearSpan(val firstYear: Int, val lastYear: Int) {
    val years: IntProgression get() =
        if (firstYear <= lastYear) firstYear..lastYear else firstYear downTo lastYear
}

data class PhotoDateRange(val start: Instant, val endExclusive: Instant) {
    init { require(start < endExclusive) }

    operator fun contains(date: Instant?): Boolean = date != null && date >= start && date < endExclusive
}

data class DatedPhotoPage(val startCursor: Long, val page: PhotoPage, val firstMatch: Photo)

internal suspend fun scanForDate(
    period: PhotoDateRange, load: suspend (Long) -> PhotoPage,
): DatedPhotoPage? {
    var cursor = 0L
    while (true) {
        val page = load(cursor)
        val match = page.photos.firstOrNull { it.metadata.capturedAt in period }
        if (match != null) return DatedPhotoPage(cursor, page, match)
        cursor = page.nextCursor?.takeIf { it > cursor } ?: return null
    }
}

interface VideoLibrary {
    /** Returns false when no version fits the requested purpose. */
    suspend fun video(photo: Photo, purpose: VideoPurpose, destination: OutputStream): Boolean
}

enum class VideoPurpose(val byteLimit: Long) {
    Poster(8L * 1024 * 1024),
    Playback(160L * 1024 * 1024),
}

interface PhotoTrash {
    fun canMoveToTrash(photo: Photo): Boolean
    suspend fun moveToTrash(photo: Photo)
}

interface PhotoUpload {
    suspend fun uploadJpeg(file: File, filename: String): UploadReceipt
}

enum class UploadReceipt { Accepted, AlreadyInLibrary }

const val MAX_JPEG_UPLOAD_BYTES = 50L * 1024 * 1024

interface PhotoAccess {
    suspend fun requestPhotoAccess()
}

enum class PreviewSize { Thumbnail, Detail }

interface SizedPhotoThumbnails {
    suspend fun thumbnail(photo: Photo, longestEdge: Int): PhotoThumbnail?
}

data class PhotoThumbnail(val bytes: ByteArray, val scaledToRequest: Boolean = false)

data class PhotoMetadata(
    val capturedAt: Instant? = null,
    val width: Int? = null,
    val height: Int? = null,
    val bytes: Long? = null,
    val isScreenshot: Boolean = false,
)

class Photo internal constructor(
    val id: String,
    val filename: String?,
    val mimeType: String,
    val isVideo: Boolean,
    metadata: PhotoMetadata,
    sources: MediaSources?,
    val previewRevision: String?,
    awaitingCloud: Boolean = false,
) {
    @Volatile var metadata: PhotoMetadata = metadata
        private set
    @Volatile internal var sources: MediaSources? = sources
        private set

    /** Restored from the saved list. It has no media links until the current listing confirms it. */
    @Volatile var awaitingCloud: Boolean = awaitingCloud
        private set

    /** Adopt the links of the same revision in place, so the displayed list does not have to be rebuilt. */
    internal fun confirmFrom(live: Photo) {
        if (live === this) return
        metadata = live.metadata
        sources = live.sources
        awaitingCloud = false
    }

    constructor(
        id: String, filename: String?, mimeType: String, isVideo: Boolean = false, metadata: PhotoMetadata = PhotoMetadata(),
        previewRevision: String? = null, awaitingCloud: Boolean = false,
    ) : this(id, filename, mimeType, isVideo, metadata, null, previewRevision, awaitingCloud)
}

data class PhotoPage(val photos: List<Photo>, val nextCursor: Long?)

data class LibraryPage(
    val photos: List<Photo> = emptyList(),
    val nextCursor: Long? = 0,
    /** False while [nextCursor] is only estimated from the length of a saved list. */
    val edgeConfirmed: Boolean = true,
) {
    fun append(page: PhotoPage) = LibraryPage(
        (photos + page.photos).distinctBy(Photo::id),
        page.nextCursor,
    )

    fun remove(photoId: String): LibraryPage {
        if (photos.none { it.id == photoId }) return this
        return copy(photos = photos.filterNot { it.id == photoId }, nextCursor = nextCursor?.minus(1)?.coerceAtLeast(0))
    }
}

enum class FailureReason {
    SignInRejected, AccountConfirmation, InvalidCode, Reauthenticate, WebAccess,
    ApprovalRequired, PhotoAccessDenied, ServiceUnavailable, InvalidResponse, Network,
    TrashRejected, TrashUnconfirmed, UploadUnavailable, UploadRejected, UploadUnconfirmed,
}

class AppleFailure(
    val reason: FailureReason,
    val httpStatus: Int? = null,
    val phase: ApplePhase? = null,
) : IOException(reason.name)

enum class ApplePhase { Setup, SignIn, Verification, Trust, Restore, Photos, Approval, Media, Trash, Upload }

internal fun invalidResponse(): Nothing = throw AppleFailure(FailureReason.InvalidResponse)
