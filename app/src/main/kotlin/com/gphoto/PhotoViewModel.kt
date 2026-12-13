package com.gphoto

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.gphoto.core.AppleClient
import com.gphoto.core.AppleFailure
import com.gphoto.core.ApplePhase
import com.gphoto.core.ApplePhotoLibrary
import com.gphoto.core.ExportTarget
import com.gphoto.core.FailureReason
import com.gphoto.core.LibraryPage
import com.gphoto.core.Photo
import com.gphoto.core.PhotoDateRange
import com.gphoto.core.PhotoExporter
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PhotoPage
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class Screen { Welcome, Login, Verification, Demo, Cloud }
internal enum class Action(@StringRes val title: Int) {
    Restore(R.string.restore), SignIn(R.string.sign_in), SendCode(R.string.send_code),
    Verify(R.string.verify), Library(R.string.library), Approval(R.string.approve), Preview(R.string.preview), PlayVideo(R.string.video_play),
    Export(R.string.export), SignOut(R.string.sign_out), Trash(R.string.trash_action), Share(R.string.share_action),
    Upload(R.string.upload_title), DateJump(R.string.library_jumping), Search(R.string.library_searching),
    NewerPage(R.string.library), Prefetch(R.string.library_loading),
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
    val pageStart: Long = 0,
    val cachedGallery: Boolean = false,
    val startupTail: Set<Photo> = emptySet(),
    val newestPending: Boolean = false,
    val autoFillAllowed: Boolean = true,
    val search: LibrarySearch? = null,
    val dateRequest: PhotoDateRange? = null,
    val dateTarget: String? = null,
    val dateNotFound: Boolean = false,
    val selected: Photo? = null,
    val marked: Set<String> = emptySet(),
    val shareIntent: Intent? = null,
    val pendingExport: Photo? = null,
    val feedback: Feedback? = null,
    val exported: Boolean = false,
    val trashed: Boolean = false,
) {
    val visiblePage get() = search?.results ?: page
    val canBrowse get() = !cachedGallery && (busy == null || busy == Action.Prefetch)
    val hasNewerPhotos get() = search == null && !cachedGallery && pageStart > 0
    val canAutoLoad get() = search?.autoLoad ?: (!cachedGallery && autoFillAllowed)
    val fillingStartup get() = screen == Screen.Cloud && pageStart == 0L && search == null &&
        !cachedGallery && autoFillAllowed && page.nextCursor != null && page.photos.isNotEmpty() &&
        page.photos.size < GalleryDiskCache.MAX_SNAPSHOT_PHOTOS
    val gridLeadingItems get() = if (feedback != null && marked.isEmpty()) 1 else 0
}

/** Keep unconfirmed items for display only. Live records always replace matching cached IDs. */
internal fun PhotoState.withFreshPage(next: LibraryPage): PhotoState {
    val advanced = next.photos.size > page.photos.size
    val tail = if (startupTail.isEmpty() || next.nextCursor == null || !advanced ||
        next.photos.size >= GalleryDiskCache.MAX_SNAPSHOT_PHOTOS) emptySet() else {
        val confirmed = next.photos.mapTo(hashSetOf(), Photo::id)
        startupTail.filterTo(linkedSetOf()) { it.id !in confirmed }
    }
    return copy(page = next, cachedGallery = false, startupTail = tail, autoFillAllowed = advanced)
}

internal sealed interface IncomingPhotos {
    data class Review(val uris: List<Uri>) : IncomingPhotos
    data class Progress(val current: Int, val total: Int) : IncomingPhotos
    data class Result(
        val uploaded: Int, val duplicates: Int, val skipped: Int, val total: Int,
        val importProblem: ImportProblem?, val failure: Feedback?,
    ) : IncomingPhotos
}

internal class PhotoViewModel(application: Application, saved: SavedStateHandle) : AndroidViewModel(application) {
    private val transfers = TransferState(saved)
    private val cloudOwner get() = cloudDisk?.directory?.name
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
    private val galleryDisk = GalleryDiskCache(application.cacheDir)
    @Volatile private var cloudDisk: GalleryDiskCache.Account? = null
    val previews = PreviewCache(application.cacheDir, viewModelScope, persistent = { source ->
        when (source) {
            cloud -> cloudDisk
            demo -> galleryDisk.demo
            else -> null
        }
    })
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
            SessionState.Restored -> {
                openCloud(restoreViewport = true)
                if (incoming.value == null) incoming.value = transfers.result(cloudOwner)
            }
            SessionState.ReauthenticationRequired -> {
                discardCloudCache()
                mutable.value = PhotoState(feedback = Feedback(Action.Restore, FailureReason.Reauthenticate))
            }
            SessionState.SignedOut -> discardCloudCache()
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
            mutable.value = PhotoState(screen = Screen.Demo, newestPending = true)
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

    private suspend fun openCloud(restoreViewport: Boolean = false) {
        val accountId = cloud.cacheAccountId
        val disk = accountId?.let { withContext(Dispatchers.IO) { galleryDisk.openCloud(it) } }
        cloudDisk = disk
        mutable.value = PhotoState(screen = Screen.Cloud, busy = Action.Library, newestPending = true)
        val viewport = if (restoreViewport && disk != null) withContext(Dispatchers.IO) { disk.readSnapshot() } else null
        if (viewport == null) {
            loadPage()
            return
        }

        // Decode local thumbnails during validation, but never expose them before access is confirmed.
        val cached = viewport.photos.distinctBy(Photo::id)
        coroutineScope {
            launch(Dispatchers.IO) { cloud.checkPhotoAccess() }
            previews.warmSwitchWindow(cloud, cached.take(48))
        }
        mutable.value = state.value.copy(
            startupTail = cached.toSet(), cachedGallery = true, dateTarget = null,
        )
        loadPage()
    }

    // Owned by the visible gallery. A search, selection or foreground operation cancels this work.
    suspend fun extendStartup(previous: LibraryPage) {
        val current = state.value
        if (!current.fillingStartup || previous !== current.page || current.busy != null ||
            current.selected != null || current.marked.isNotEmpty() || current.feedback != null) return
        try {
            loadPage()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (state.value.page === previous && state.value.busy == null) {
                handleFailure(Action.Prefetch, failure)
            }
        }
    }

    private suspend fun discardCloudCache() {
        transfers.dismissResult()
        cloudDisk = null
        previews.clear()
        withContext(Dispatchers.IO) { galleryDisk.clearCloud() }
    }

    fun nextPage() {
        if (state.value.search != null) {
            work(Action.Search) {
                mutable.value = state.value.run { copy(search = search?.copy(autoLoad = true)) }
                loadSearchResults()
            }
        } else {
            work(Action.Library) { loadPage() }
        }
    }

    fun loadNearEnd(cursor: Long) {
        val current = state.value
        if (current.visiblePage.nextCursor == cursor && current.canAutoLoad &&
            current.selected == null && current.marked.isEmpty() && current.feedback == null && current.busy == null
        ) {
            if (current.search != null) nextPage() else work(Action.Prefetch) { loadPage() }
        }
    }

    fun loadNewer(startRank: Long) {
        val current = state.value
        if (current.pageStart == startRank && current.hasNewerPhotos && current.busy == null) loadNewerPage()
    }

    private fun loadNewerPage() = work(Action.NewerPage) {
        val current = state.value
        if (!current.hasNewerPhotos) return@work
        val source = library
        val start = (current.pageStart - source.pageSize).coerceAtLeast(0)
        val preceding = withContext(Dispatchers.IO) {
            buildList {
                var cursor = start
                while (cursor < current.pageStart) {
                    val page = source.browsePage(cursor, (current.pageStart - cursor).toInt())
                    addAll(page.photos)
                    if (page.photos.isEmpty()) break
                    cursor = page.nextCursor?.takeIf { it > cursor } ?: break
                }
            }
        }
        mutable.value = state.value.copy(
            pageStart = start,
            page = current.page.copy(photos = (preceding + current.page.photos).distinctBy(Photo::id)),
        )
    }

    fun jumpTo(period: PhotoDateRange) = work(Action.DateJump) { loadDate(period) }

    private suspend fun loadDate(period: PhotoDateRange) {
        mutable.value = state.value.copy(dateRequest = period, dateTarget = null, dateNotFound = false)
        val source = library
        val result = withContext(Dispatchers.IO) { source.findBrowseDate(period) }
        mutable.value = if (result == null) {
            state.value.copy(dateRequest = null, dateNotFound = true)
        } else {
            state.value.copy(
                page = LibraryPage().append(result.page), pageStart = result.startCursor, startupTail = emptySet(),
                autoFillAllowed = true, newestPending = false, dateRequest = null, dateTarget = result.firstMatch.id,
            )
        }
    }

    fun consumeNewestTarget() {
        mutable.value = state.value.copy(newestPending = false)
    }

    fun consumeDateTarget() {
        mutable.value = state.value.copy(dateTarget = null)
    }

    fun dismissDateNotice() {
        mutable.value = state.value.copy(dateNotFound = false)
    }

    fun retryGallery() {
        val current = state.value
        val dateRequest = current.dateRequest
        when (current.feedback?.action) {
            Action.Prefetch -> work(Action.Prefetch) { loadPage() }
            Action.NewerPage -> loadNewerPage()
            Action.DateJump -> if (dateRequest != null) jumpTo(dateRequest) else nextPage()
            else -> nextPage()
        }
    }

    fun cancelLibraryLookup() {
        val current = state.value
        if (current.busy == Action.DateJump || current.busy == Action.Search) {
            mutable.value = current.copy(dateRequest = null, search = current.search?.copy(autoLoad = false))
            operation?.cancel()
        }
    }

    fun openSearch() {
        if (state.value.busy == null) mutable.value = state.value.copy(search = LibrarySearch(), feedback = null)
    }

    fun closeSearch() {
        if (state.value.busy == Action.Search) cancelLibraryLookup()
        mutable.value = state.value.copy(search = null, feedback = null)
    }

    fun search(query: LibraryQuery) = work(Action.Search) {
        val current = state.value
        val seed = if (current.pageStart == 0L && !current.cachedGallery) current.page else LibraryPage()
        val matches = withContext(Dispatchers.Default) { seed.photos.filter(query::matches) }
        mutable.value = current.copy(search = LibrarySearch(query, LibraryPage(matches, seed.nextCursor)))
        if (matches.size < library.pageSize) loadSearchResults()
    }

    private suspend fun loadSearchResults() {
        val search = state.value.search ?: return
        val query = search.query ?: return
        val source = library
        var matchesAdded = 0
        while (matchesAdded < source.pageSize) {
            val previous = state.value.search ?: return
            val cursor = previous.results.nextCursor ?: return
            val page = withContext(Dispatchers.IO) {
                val batch = source.browsePage(cursor)
                PhotoPage(batch.photos.filter(query::matches), batch.nextCursor?.takeIf { it > cursor })
            }
            val results = previous.results.append(page)
            matchesAdded += results.photos.size - previous.results.photos.size
            mutable.value = state.value.copy(search = previous.copy(results = results))
        }
    }

    private suspend fun loadPage() {
        val current = state.value
        val previous = current.page
        val cursor = previous.nextCursor ?: return
        val source = library
        val next = withContext(Dispatchers.IO) {
            val page = source.browsePage(cursor)
            previous.append(page.copy(nextCursor = page.nextCursor?.takeIf { it > cursor }))
        }
        fun stillCurrent() = state.value.run {
            page === previous && busy == current.busy && screen == current.screen && search == current.search
        }
        if (!stillCurrent()) return
        val updated = current.withFreshPage(next)
        if (source === cloud && current.pageStart == 0L && previous.photos.size < GalleryDiskCache.MAX_SNAPSHOT_PHOTOS) {
            cacheNewest(next.photos + updated.startupTail)
        }
        if (!stillCurrent()) return
        mutable.value = state.value.copy(
            page = next, startupTail = updated.startupTail, cachedGallery = false,
            autoFillAllowed = updated.autoFillAllowed,
        )
    }

    private suspend fun cacheNewest(photos: List<Photo>) {
        val disk = cloudDisk ?: return
        withContext(Dispatchers.IO) { disk.writeSnapshot(GallerySnapshot(0, photos)) }
    }

    fun refresh() = work(Action.Library) {
        if (state.value.screen == Screen.Cloud) cloud.invalidateDateIndex()
        mutable.value = state.value.copy(
            page = LibraryPage(), pageStart = 0L, cachedGallery = false, startupTail = emptySet(), selected = null, marked = emptySet(),
            dateRequest = null, dateTarget = null, newestPending = true,
        )
        loadPage()
    }

    fun approve() = work(Action.Approval) {
        withContext(Dispatchers.IO) { cloud.requestPhotoAccess() }
        val current = state.value
        val dateRequest = current.dateRequest
        when {
            dateRequest != null -> loadDate(dateRequest)
            current.search != null -> loadSearchResults()
            else -> loadPage()
        }
    }

    fun signOut() = work(Action.SignOut) {
        try {
            withContext(Dispatchers.IO) { account.logout() }
        } finally {
            discardCloudCache()
            mutable.value = PhotoState()
        }
    }

    fun select(photo: Photo?) {
        if (state.value.canBrowse && state.value.pendingExport == null) {
            mutable.value = state.value.copy(selected = photo, exported = false, feedback = null)
        }
    }

    fun toggleMarked(photo: Photo) {
        val current = state.value
        if (!current.canBrowse || current.selected != null || current.visiblePage.photos.none { it.id == photo.id }) return
        val marked = if (photo.id in current.marked) current.marked - photo.id else current.marked + photo.id
        mutable.value = current.copy(marked = marked, feedback = null)
    }

    fun clearMarked() {
        if (state.value.canBrowse) mutable.value = state.value.copy(marked = emptySet())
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
        if (incoming.value is IncomingPhotos.Progress) return
        transfers.dismissResult()
        incoming.value = null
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
                    val result = IncomingPhotos.Result(uploaded, duplicates, skipped, batch.size, issue, feedback)
                    transfers.rememberResult(cloudOwner, result)
                    incoming.value = result
                }
            }
        }
    }

    fun moveToTrash(photo: Photo) {
        if (state.value.selected?.id != photo.id || state.value.pendingExport != null) return
        movePhotosToTrash(listOf(photo))
    }

    fun moveMarkedToTrash() = movePhotosToTrash(markedPhotos())

    private fun markedPhotos(): List<Photo> = state.value.run { visiblePage.photos.filter { it.id in marked } }

    private fun movePhotosToTrash(photos: List<Photo>) {
        if (photos.isEmpty() || photos.any { !trash.canMoveToTrash(it) }) return
        work(Action.Trash) {
            val source = library
            val target = trash
            for (photo in photos) {
                val disk = if (source == cloud) cloudDisk else galleryDisk.demo
                withContext(Dispatchers.IO) { target.moveToTrash(photo) }
                previews.remove(source, photo)
                withContext(Dispatchers.IO) { disk?.removePhoto(photo) }
                mutable.value = state.value.run {
                    // A search result outside a ranked window may precede it and shift all its ranks.
                    val resetWindow = pageStart > 0 && page.photos.none { it.id == photo.id }
                    copy(
                        page = if (resetWindow) LibraryPage() else page.remove(photo.id),
                        pageStart = if (resetWindow) 0 else pageStart,
                        search = search?.let { it.copy(results = it.results.remove(photo.id)) },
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
        val current = state.value
        if (current.busy != null) return
        val owner = if (current.screen == Screen.Demo) DEMO_OWNER else cloudOwner
        val rank = current.page.photos.indexOfFirst { it.id == photo.id }.takeIf { it >= 0 }?.plus(current.pageStart)
        transfers.rememberExport(owner, photo, rank)
        mutable.value = current.copy(pendingExport = photo, exported = false, feedback = null)
    }

    fun saveTo(tree: Uri?) {
        val request = transfers.takeExport()
        val pending = state.value.pendingExport
        mutable.value = state.value.copy(pendingExport = null)
        if (tree == null) return
        if (pending != null) {
            work(Action.Export) { writeExport(tree, pending) }
            return
        }
        // Activity results can arrive before session restoration has finished.
        viewModelScope.launch {
            operation?.join()
            val current = state.value
            val isDemo = request?.owner == DEMO_OWNER && current.screen == Screen.Welcome
            val sameAccount = current.screen == Screen.Cloud && cloudOwner != null && request?.owner == cloudOwner
            if (request == null || (!isDemo && !sameAccount) || current.busy != null ||
                current.cachedGallery || current.feedback != null || current.selected != null || current.search != null
            ) {
                exportInterrupted()
                return@launch
            }
            work(Action.Export) {
                val source = if (isDemo) demo else cloud
                var page = current.page
                var start = current.pageStart
                if (page.photos.none(request::matches) && (request.rank >= 0 || isDemo)) {
                    // Rank only locates a candidate page. A changed order must never select a different item.
                    start = if (isDemo) 0 else (request.rank - source.pageSize / 2).coerceAtLeast(0)
                    page = withContext(Dispatchers.IO) {
                        var loaded = LibraryPage().append(source.browsePage(start))
                        while (isDemo) {
                            loaded = loaded.append(source.browsePage(loaded.nextCursor ?: break))
                        }
                        loaded
                    }
                }
                val photo = page.photos.singleOrNull(request::matches) ?: return@work exportInterrupted()
                mutable.value = state.value.copy(
                    screen = if (isDemo) Screen.Demo else Screen.Cloud, page = page, pageStart = start,
                    selected = photo, newestPending = false,
                )
                writeExport(tree, photo)
            }
        }
    }

    private fun exportInterrupted() {
        Toast.makeText(getApplication<Application>(), R.string.export_interrupted, Toast.LENGTH_LONG).show()
    }

    private suspend fun writeExport(tree: Uri, photo: Photo) {
        val source = library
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
                handleFailure(state.value.busy ?: action, failure)
            } finally {
                mutable.value = state.value.copy(busy = null)
            }
        }
    }

    private suspend fun handleFailure(action: Action, failure: Exception) {
        val feedback = Feedback(action, failure)
        if (feedback.reason == FailureReason.Reauthenticate) {
            discardCloudCache()
            mutable.value = if (state.value.screen == Screen.Cloud) PhotoState(feedback = feedback)
            else state.value.copy(feedback = feedback)
        } else if ((state.value.cachedGallery || state.value.startupTail.isNotEmpty()) && feedback.reason in setOf(
            FailureReason.WebAccess, FailureReason.ApprovalRequired, FailureReason.PhotoAccessDenied,
        )) {
            mutable.value = state.value.copy(
                page = LibraryPage(), pageStart = 0, cachedGallery = false, startupTail = emptySet(), feedback = feedback,
            )
        } else {
            mutable.value = state.value.copy(feedback = feedback)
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
        const val DEMO_OWNER = "demo"
        val processStartedAt = System.currentTimeMillis()
        val unsafeFilenameCharacters = Regex("""[\p{Cntrl}\p{Cf}/\\]""")
        val filenameExtension = Regex("[a-zA-Z0-9]{1,16}")
    }
}
