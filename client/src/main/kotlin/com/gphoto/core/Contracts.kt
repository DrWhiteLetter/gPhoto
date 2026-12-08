package com.gphoto.core

import java.io.IOException
import java.io.OutputStream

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

interface PhotoAccess {
    suspend fun requestPhotoAccess()
}

enum class PreviewSize { Thumbnail, Detail }
class Photo internal constructor(
    val id: String,
    val filename: String?,
    val mimeType: String,
    val isVideo: Boolean,
    internal val sources: MediaSources?,
) {
    constructor(id: String, filename: String?, mimeType: String, isVideo: Boolean = false) :
        this(id, filename, mimeType, isVideo, null)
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
}

enum class FailureReason {
    SignInRejected, AccountConfirmation, InvalidCode, Reauthenticate, WebAccess,
    ApprovalRequired, PhotoAccessDenied, ServiceUnavailable, InvalidResponse, Network,
}

class AppleFailure(
    val reason: FailureReason,
    val httpStatus: Int? = null,
    val phase: ApplePhase? = null,
) : IOException(reason.name)

enum class ApplePhase { Setup, SignIn, Verification, Trust, Restore, Photos, Approval, Media }

internal fun invalidResponse(): Nothing = throw AppleFailure(FailureReason.InvalidResponse)
