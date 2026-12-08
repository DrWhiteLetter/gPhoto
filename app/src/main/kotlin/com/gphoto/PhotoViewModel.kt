package com.gphoto

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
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
    Export(R.string.export), SignOut(R.string.sign_out), Trash(R.string.trash_action),
}

internal data class Feedback(val action: Action, val reason: FailureReason? = null, val status: Int? = null, val phase: ApplePhase? = null) {
    constructor(action: Action, failure: Exception) : this(
        action,
        when (failure) {
            is AppleFailure -> failure.reason
            is UnreadableSessionException -> FailureReason.Reauthenticate
            else -> null
        },
        (failure as? AppleFailure)?.httpStatus,
        (failure as? AppleFailure)?.phase,
    )
}

internal data class PhotoState(
    val screen: Screen = Screen.Welcome,
    val busy: Action? = null,
    val challenge: TwoFactorChallenge? = null,
    val codeSent: Boolean = false,
    val page: LibraryPage = LibraryPage(),
    val selected: Photo? = null,
    val pendingExport: Photo? = null,
    val feedback: Feedback? = null,
    val exported: Boolean = false,
    val trashed: Boolean = false,
)

internal class PhotoViewModel(application: Application) : AndroidViewModel(application) {
    private val account = AppleClient(KeystoreSessionStore(application, "apple-photos"))
    private val cloud = ApplePhotoLibrary(account)
    private var demo = DemoLibrary { application.resources.openRawResource(R.raw.demo_video) }
    private val exporter = PhotoExporter(File(application.cacheDir, "photo-export"))
    private val mutable = MutableStateFlow(PhotoState())
    val state = mutable.asStateFlow()
    val previews = PreviewCache()
    val library: PhotoLibrary get() = if (mutable.value.screen == Screen.Demo) demo else cloud
    val trash: PhotoTrash get() = if (mutable.value.screen == Screen.Demo) demo else cloud
    private var operation: Job? = null

    private val stageCleanup = viewModelScope.async(Dispatchers.IO) {
        exporter.discardAbandonedStages()
        application.cacheDir.listFiles { file -> file.name.startsWith("gphoto-playback-") }
            ?.forEach { it.delete() }
    }

    init { restore() }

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

    private suspend fun loadPage() {
        val cursor = state.value.page.nextCursor ?: return
        val page = library.page(cursor)
        mutable.value = state.value.copy(page = state.value.page.append(page))
    }

    fun refresh() = work(Action.Library) {
        previews.clear()
        mutable.value = state.value.copy(page = LibraryPage(), selected = null)
        loadPage()
    }

    fun approve() = work(Action.Approval) {
        cloud.requestPhotoAccess()
        loadPage()
    }

    fun signOut() = work(Action.SignOut) {
        withContext(Dispatchers.IO) { account.logout() }
        previews.clear()
        mutable.value = PhotoState()
    }

    fun select(photo: Photo?) {
        if (state.value.busy == null && state.value.pendingExport == null) {
            mutable.value = state.value.copy(selected = photo, exported = false, feedback = null)
        }
    }

    fun moveToTrash(photo: Photo) {
        if (state.value.selected?.id != photo.id || state.value.pendingExport != null || !trash.canMoveToTrash(photo)) return
        work(Action.Trash) {
            trash.moveToTrash(photo)
            previews.remove(library, photo)
            mutable.value = state.value.copy(page = state.value.page.remove(photo.id), selected = null, trashed = true)
        }
    }

    fun dismissTrashNotice() {
        mutable.value = state.value.copy(trashed = false)
    }

    fun beginExport(photo: Photo) {
        if (state.value.busy == null) mutable.value = state.value.copy(pendingExport = photo, exported = false, feedback = null)
    }

    fun saveTo(tree: Uri?) {
        val photo = state.value.pendingExport ?: return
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
        val clean = name.replace(Regex("""[\p{Cntrl}\p{Cf}/\\]"""), "_").trim().trimStart('.')
        if (clean.isBlank()) return getApplication<Application>().getString(R.string.fallback_filename)
        if (clean.encodeToByteArray().size <= 240) return clean
        val extension = clean.substringAfterLast('.', "").takeIf { it != clean && it.matches(Regex("[a-zA-Z0-9]{1,16}")) }
        val stem = extension?.let { clean.removeSuffix(".$it") } ?: clean
        return stem.take(55).trimEnd().trimEnd('.') + extension?.let { ".$it" }.orEmpty()
    }
}
