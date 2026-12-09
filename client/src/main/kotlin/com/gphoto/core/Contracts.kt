package com.gphoto.core

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant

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
    suspend fun page(cursor: Long): PhotoPage
    suspend fun preview(photo: Photo, size: PreviewSize): ByteArray?
    suspend fun download(photo: Photo, destination: OutputStream)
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

data class PhotoMetadata(
    val capturedAt: Instant? = null,
    val width: Int? = null,
    val height: Int? = null,
    val bytes: Long? = null,
)

class Photo internal constructor(
    val id: String,
    val filename: String?,
    val mimeType: String,
    val isVideo: Boolean,
    val metadata: PhotoMetadata,
    internal val sources: MediaSources?,
) {
    constructor(
        id: String, filename: String?, mimeType: String, isVideo: Boolean = false, metadata: PhotoMetadata = PhotoMetadata(),
    ) : this(id, filename, mimeType, isVideo, metadata, null)
}
data class PhotoPage(val photos: List<Photo>, val nextCursor: Long?)

data class LibraryPage(
    val photos: List<Photo> = emptyList(),
    val nextCursor: Long? = 0,
) {
    fun append(page: PhotoPage) = LibraryPage(
        (photos + page.photos).distinctBy(Photo::id),
        page.nextCursor,
    )

    fun remove(photoId: String): LibraryPage {
        if (photos.none { it.id == photoId }) return this
        return LibraryPage(photos.filterNot { it.id == photoId }, nextCursor?.minus(1)?.coerceAtLeast(0))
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
