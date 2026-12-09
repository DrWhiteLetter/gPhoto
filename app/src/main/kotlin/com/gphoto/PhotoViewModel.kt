package com.gphoto

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gphoto.core.AppleClient
import com.gphoto.core.AppleFailure
import com.gphoto.core.ApplePhase
import com.gphoto.core.ApplePhotoLibrary
import com.gphoto.core.ExportTarget
import com.gphoto.core.FailureReason
import com.gphoto.core.LibraryPage
import com.gphoto.core.Photo
import com.gphoto.core.PhotoExporter
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PhotoTrash
import com.gphoto.core.SessionState
import com.gphoto.core.TwoFactorChallenge
import com.gphoto.core.UploadReceipt
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class Screen { Welcome, Login, Verification, Demo, Cloud }
internal enum class Action(@StringRes val title: Int) {
    Restore(R.string.restore), SignIn(R.string.sign_in), SendCode(R.string.send_code),
    Verify(R.string.verify), Library(R.string.library), Approval(R.string.approve), Preview(R.string.preview), PlayVideo(R.string.video_play),
    Export(R.string.export), SignOut(R.string.sign_out), Trash(R.string.trash_action), Share(R.string.share_action),
    Upload(R.string.upload_title),
}

internal data class Feedback(
    val action: Action, val reason: FailureReason? = null, val status: Int? = null, val phase: ApplePhase? = null,
    @StringRes val localMessage: Int? = null,
) {
    constructor(action: Action, failure: Exception) : this(
        action,
        when (failure) {
            is AppleFailure -> failure.reason
            is UnreadableSessionException -> FailureReason.Reauthenticate
            else -> null
        },
        (failure as? AppleFailure)?.httpStatus,
        (failure as? AppleFailure)?.phase,
        if (failure is ShareLimitExceeded) R.string.error_share_limit else null,
    )
}

internal data class PhotoState(
    val screen: Screen = Screen.Welcome,
    val busy: Action? = null,
    val challenge: TwoFactorChallenge? = null,
    val codeSent: Boolean = false,
    val page: LibraryPage = LibraryPage(),
    val autoFillAllowed: Boolean = true,
    val selected: Photo? = null,
    val marked: Set<String> = emptySet(),
    val shareIntent: Intent? = null,
    val pendingExport: Photo? = null,
    val feedback: Feedback? = null,
    val exported: Boolean = false,
    val trashed: Boolean = false,
)

internal sealed interface IncomingPhotos {
    data class Review(val uris: List<Uri>) : IncomingPhotos
    data class Progress(val current: Int, val total: Int) : IncomingPhotos
    data class Result(
        val uploaded: Int, val duplicates: Int, val skipped: Int, val total: Int,
        val importProblem: ImportProblem?, val failure: Feedback?,
    ) : IncomingPhotos
}

internal class PhotoViewModel(application: Application) : AndroidViewModel(application) {
    private val account = AppleClient(KeystoreSessionStore(application, "apple-photos"))
    private val cloud = ApplePhotoLibrary(account)
    private var demo = DemoLibrary { application.resources.openRawResource(R.raw.demo_video) }
    private val shareStore = PhotoShareStore(application)
    private val imports = PhotoImportStore(application.cacheDir, application.contentResolver)
    private val exporter = PhotoExporter(File(application.cacheDir, "photo-export"))
    private val mutable = MutableStateFlow(PhotoState())
    val state = mutable.asStateFlow()
    private val incoming = MutableStateFlow<IncomingPhotos?>(null)
    val incomingPhotos = incoming.asStateFlow()
    val previews = PreviewCache(application.cacheDir, viewModelScope)
    val library: PhotoLibrary get() = if (mutable.value.screen == Screen.Demo) demo else cloud
    val trash: PhotoTrash get() = if (mutable.value.screen == Screen.Demo) demo else cloud
    private var operation: Job? = null

    private val stageCleanup = viewModelScope.async(Dispatchers.IO) {
        exporter.discardAbandonedStages()
        shareStore.prune()
        application.cacheDir.listFiles { file ->
            (file.name.startsWith("gphoto-playback-") || file.name.startsWith("gphoto-poster-") ||
                file.name.startsWith("gphoto-upload-") || file.name.startsWith(PreviewCache.THUMBNAIL_PREFIX)) &&
                file.lastModified() < processStartedAt
        }?.forEach { it.delete() }
    }

    init { restore() }

    override fun onCleared() {
        previews.clear()
        super.onCleared()
    }

    fun restore() = work(Action.Restore) {
        val result = withContext(Dispatchers.IO) { account.restore() }
        when (result) {
            SessionState.Restored -> openCloud()
            SessionState.ReauthenticationRequired -> mutable.value = PhotoState(
                feedback = Feedback(Action.Restore, FailureReason.Reauthenticate),
            )
            SessionState.SignedOut -> Unit
        }
    }

    fun showLogin() {
        if (state.value.busy == null) mutable.value = PhotoState(screen = Screen.Login)
    }

    fun showDemo() {
        viewModelScope.launch {
            if (state.value.busy == Action.Restore) operation?.cancelAndJoin()
            if (state.value.screen != Screen.Welcome || state.value.busy != null) return@launch
            demo = DemoLibrary { getApplication<Application>().resources.openRawResource(R.raw.demo_video) }
            mutable.value = PhotoState(screen = Screen.Demo)
            nextPage()
        }
    }

    fun leaveDemo() {
        if (state.value.busy == null) {
            previews.clear()
            mutable.value = PhotoState()
        }
    }

    fun login(username: String, password: CharArray) {
        if (state.value.busy != null) {
            password.fill('\u0000')
            return
        }
        work(Action.SignIn) {
            try {
                val challenge = withContext(Dispatchers.IO) { account.login(username.trim(), password) }
                if (challenge == null) openCloud()
                else mutable.value = PhotoState(screen = Screen.Verification, challenge = challenge)
            } finally {
                password.fill('\u0000')
            }
        }
    }

    fun sendCode(phone: String?) = work(Action.SendCode) {
        withContext(Dispatchers.IO) { account.requestCode(phone) }
        mutable.value = state.value.copy(codeSent = true)
    }

    fun verify(code: CharArray) {
        if (state.value.busy != null) {
            code.fill('\u0000')
            return
        }
        work(Action.Verify) {
            try {
                withContext(Dispatchers.IO) { account.verifyCode(code) }
                openCloud()
            } finally {
                code.fill('\u0000')
            }
        }
    }

    private suspend fun openCloud() {
        mutable.value = PhotoState(screen = Screen.Cloud, busy = Action.Library)
        loadPage()
    }

    fun nextPage() = work(Action.Library) { loadPage() }

    fun fillVisibleGallery(cursor: Long) {
        val current = state.value
        if (current.page.nextCursor == cursor && current.autoFillAllowed &&
            current.selected == null && current.marked.isEmpty() && current.feedback == null
        ) {
            nextPage()
        }
    }

    private suspend fun loadPage() {
        val previous = state.value.page
        val cursor = previous.nextCursor ?: return
        val source = library
        val next = withContext(Dispatchers.IO) {
            val page = source.page(cursor)
            previous.append(page.copy(nextCursor = page.nextCursor?.takeIf { it > cursor }))
        }
        mutable.value = state.value.copy(
            page = next,
            autoFillAllowed = next.photos.size > previous.photos.size,
        )
    }

    fun refresh() = work(Action.Library) {
        previews.clear()
        mutable.value = state.value.copy(page = LibraryPage(), selected = null, marked = emptySet())
        loadPage()
    }

    fun approve() = work(Action.Approval) {
        withContext(Dispatchers.IO) { cloud.requestPhotoAccess() }
        loadPage()
    }

    fun signOut() = work(Action.SignOut) {
        try {
            withContext(Dispatchers.IO) { account.logout() }
        } finally {
            previews.clear()
            mutable.value = PhotoState()
        }
    }

    fun select(photo: Photo?) {
        if (state.value.busy == null && state.value.pendingExport == null) {
            mutable.value = state.value.copy(selected = photo, exported = false, feedback = null)
        }
    }

    fun toggleMarked(photo: Photo) {
        val current = state.value
        if (current.busy != null || current.selected != null || current.page.photos.none { it.id == photo.id }) return
        val marked = if (photo.id in current.marked) current.marked - photo.id else current.marked + photo.id
        mutable.value = current.copy(marked = marked, feedback = null)
    }

    fun clearMarked() {
        if (state.value.busy == null) mutable.value = state.value.copy(marked = emptySet())
    }

    fun shareMarked() {
        val photos = markedPhotos()
        if (photos.isEmpty()) return
        work(Action.Share) {
            stageCleanup.await()
            val fallback = getApplication<Application>().getString(R.string.fallback_filename)
            val intent = shareStore.prepare(library, photos) { photo -> safeName(photo.filename ?: fallback) }
            mutable.value = state.value.copy(shareIntent = intent)
        }
    }

    fun consumeShareIntent() {
        mutable.value = state.value.copy(shareIntent = null)
    }

    fun shareLaunchFailed() {
        mutable.value = state.value.copy(feedback = Feedback(Action.Share))
    }

    fun cancelShare() {
        if (state.value.busy == Action.Share) operation?.cancel()
    }

    fun receivePhotos(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val context = getApplication<Application>()
        val uris = try {
            intent.sharedPhotos("${context.packageName}.share")
        } catch (_: RuntimeException) {
            emptyList()
        }
        val message = when {
            incoming.value != null -> R.string.upload_pending
            uris.isEmpty() -> R.string.upload_unreadable
            uris.size > MAX_SHARED_PHOTOS -> R.string.upload_too_many
            else -> {
                incoming.value = IncomingPhotos.Review(uris)
                if (state.value.busy == null && state.value.pendingExport == null) {
                    mutable.value = state.value.copy(selected = null, marked = emptySet())
                }
                return
            }
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    fun dismissIncomingPhotos() {
        if (incoming.value !is IncomingPhotos.Progress) incoming.value = null
    }

    fun signInForUpload() {
        if (state.value.busy != null) return
        if (state.value.screen == Screen.Demo) leaveDemo()
        showLogin()
    }

    fun uploadIncomingPhotos() {
        val batch = (incoming.value as? IncomingPhotos.Review)?.uris ?: return
        if (state.value.screen != Screen.Cloud || state.value.pendingExport != null) return
        work(Action.Upload) {
            var uploaded = 0
            var duplicates = 0
            var skipped = 0
            var issue: ImportProblem? = null
            var feedback: Feedback? = null
            try {
                stageCleanup.await()
                for ((index, uri) in batch.withIndex()) {
                    incoming.value = IncomingPhotos.Progress(index + 1, batch.size)
                    try {
                        when (withContext(Dispatchers.IO) { imports.upload(uri, cloud) }) {
                            UploadReceipt.Accepted -> uploaded++
                            UploadReceipt.AlreadyInLibrary -> duplicates++
                        }
                    } catch (failure: ImportFailure) {
                        issue = issue ?: failure.problem
                        skipped++
                    }
                }
            } catch (cancelled: CancellationException) {
                incoming.value = null
                throw cancelled
            } catch (failure: Exception) {
                feedback = Feedback(Action.Upload, failure)
                throw failure
            } finally {
                if (incoming.value != null) {
                    incoming.value = IncomingPhotos.Result(uploaded, duplicates, skipped, batch.size, issue, feedback)
                }
            }
        }
    }

    fun moveToTrash(photo: Photo) {
        if (state.value.selected?.id != photo.id || state.value.pendingExport != null) return
        movePhotosToTrash(listOf(photo))
    }

    fun moveMarkedToTrash() = movePhotosToTrash(markedPhotos())

    private fun markedPhotos(): List<Photo> = state.value.run { page.photos.filter { it.id in marked } }

    private fun movePhotosToTrash(photos: List<Photo>) {
        if (photos.isEmpty() || photos.any { !trash.canMoveToTrash(it) }) return
        work(Action.Trash) {
            val source = library
            val target = trash
            for (photo in photos) {
                withContext(Dispatchers.IO) { target.moveToTrash(photo) }
                previews.remove(source, photo)
                mutable.value = state.value.run {
                    copy(
                        page = page.remove(photo.id),
                        selected = null,
                        marked = marked - photo.id,
                    )
                }
            }
            mutable.value = state.value.copy(trashed = true)
        }
    }

    fun dismissTrashNotice() {
        mutable.value = state.value.copy(trashed = false)
    }

    fun beginExport(photo: Photo) {
        if (state.value.busy == null) mutable.value = state.value.copy(pendingExport = photo, exported = false, feedback = null)
    }

    fun saveTo(tree: Uri?) {
        val photo = state.value.pendingExport
        if (photo == null) {
            if (tree != null) {
                Toast.makeText(
                    getApplication<Application>(), R.string.export_interrupted, Toast.LENGTH_LONG,
                ).show()
            }
            return
        }
        mutable.value = state.value.copy(pendingExport = null)
        if (tree == null) return
        val source = library
        work(Action.Export) {
            stageCleanup.await()
            exporter.export(source, photo) {
                val context = getApplication<Application>()
                val resolver = context.contentResolver
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val document = DocumentsContract.createDocument(
                    resolver, parent, photo.mimeType, safeName(photo.filename ?: context.getString(R.string.fallback_filename)),
                ) ?: throw IOException("Document unavailable")
                object : ExportTarget {
                    override fun open() = resolver.openOutputStream(document, "w") ?: throw IOException("Document unavailable")
                    override fun remove() {
                        if (!DocumentsContract.deleteDocument(resolver, document)) throw IOException("Could not remove partial document")
                    }
                }
            }
            mutable.value = state.value.copy(exported = true)
        }
    }

    fun cancelExport() {
        if (state.value.busy == Action.Export) operation?.cancel()
    }

    private fun work(action: Action, execute: suspend () -> Unit) {
        if (state.value.busy != null) return
        mutable.value = state.value.copy(busy = action, feedback = null, exported = false, trashed = false)
        operation = viewModelScope.launch {
            try {
                execute()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val feedback = Feedback(state.value.busy ?: action, failure)
                mutable.value = if (feedback.reason == FailureReason.Reauthenticate && state.value.screen == Screen.Cloud) {
                    previews.clear()
                    PhotoState(feedback = feedback)
                } else {
                    state.value.copy(feedback = feedback)
                }
            } finally {
                mutable.value = state.value.copy(busy = null)
            }
        }
    }

    private fun safeName(name: String): String {
        val clean = name.replace(unsafeFilenameCharacters, "_").trim().trimStart('.')
        if (clean.isBlank()) return getApplication<Application>().getString(R.string.fallback_filename)
        if (clean.encodeToByteArray().size <= 240) return clean
        val extension = clean.substringAfterLast('.', "").takeIf { it != clean && it.matches(filenameExtension) }
        val stem = extension?.let { clean.removeSuffix(".$it") } ?: clean
        return stem.take(55).trimEnd().trimEnd('.') + extension?.let { ".$it" }.orEmpty()
    }

    private companion object {
        val processStartedAt = System.currentTimeMillis()
        val unsafeFilenameCharacters = Regex("""[\p{Cntrl}\p{Cf}/\\]""")
        val filenameExtension = Regex("[a-zA-Z0-9]{1,16}")
    }
}
