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
import com.gphoto.core.confirmAround
import com.gphoto.core.extend
import com.gphoto.core.loadOlder
import com.gphoto.core.reconcile
import com.gphoto.core.refreshNewest
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
    /** Changes whenever the page is replaced by an unrelated list. Late results for the old one are dropped. */
    val list: Any = Any(),
    /** Saved photos confirm in place. The counter makes that visible to the grid. */
    val confirmations: Int = 0,
    val unresolved: Set<String> = emptySet(),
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
        page.photos.size < STARTUP_FILL
    val canConfirm get() = screen == Screen.Cloud && pageStart == 0L && !cachedGallery && feedback == null &&
        selected == null && marked.isEmpty() && (busy == null || busy == Action.Prefetch)
    val gridLeadingItems get() = if (feedback != null && marked.isEmpty()) 1 else 0
}

private const val STARTUP_FILL = 1_000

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
    // The page continues the saved list. A date jump shows a detached part that must not overwrite it.
    private var savedListOpen = false
    private var detached = false
    private var scrolled = false
    private var saveJob: Job? = null
    private var unsaved = false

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
                openCloud()
                if (incoming.value == null) incoming.value = transfers.result(cloudOwner)
            }
            SessionState.ReauthenticationRequired -> {
                lockCloudCache()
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

    private suspend fun openCloud() {
        val accountId = cloud.cacheAccountId
        cloudDisk = accountId?.let { withContext(Dispatchers.IO) { galleryDisk.openCloud(it) } }
        savedListOpen = false
        scrolled = false
        mutable.value = PhotoState(screen = Screen.Cloud, busy = Action.Library, newestPending = true)
        loadPage()
    }

    private suspend fun openSavedList() {
        val saved = cloudDisk?.let { disk -> withContext(Dispatchers.IO) { disk.readPhotos() } }
        if (saved != null) {
            // Decode local thumbnails during validation, but never expose them before access is confirmed.
            coroutineScope {
                launch(Dispatchers.IO) { cloud.checkPhotoAccess() }
                previews.warmSwitchWindow(cloud, saved.take(48))
            }
            mutable.value = state.value.copy(
                page = LibraryPage(saved, saved.size.toLong(), edgeConfirmed = false), pageStart = 0,
                list = Any(), unresolved = emptySet(), cachedGallery = true, dateTarget = null,
            )
        }
        savedListOpen = true
        detached = false
    }

    fun noteScroll() {
        scrolled = true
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

    /** An expired session hides the files. They are reused if the same account signs in again. */
    private suspend fun lockCloudCache() {
        saveList()
        closeCloud()
        withContext(Dispatchers.IO) { galleryDisk.lockCloud() }
    }

    private fun closeCloud() {
        transfers.dismissResult()
        cloudDisk = null
        savedListOpen = false
        previews.clear()
    }

    private suspend fun discardCloudCache() {
        closeCloud()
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
        val list = current.list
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
        if (state.value.list !== list) return@work
        mutable.value = state.value.copy(
            pageStart = start,
            page = current.page.copy(photos = (preceding + current.page.photos).distinctBy(Photo::id)),
        )
    }

    fun jumpTo(period: PhotoDateRange) = work(Action.DateJump) { loadDate(period) }

    private suspend fun loadDate(period: PhotoDateRange) {
        mutable.value = state.value.copy(dateRequest = period, dateTarget = null, dateNotFound = false)
        val source = library
        val current = state.value
        if (current.pageStart == 0L && !current.cachedGallery) {
            // Newest first, like the service. The known list has no gaps, so its first match is the target.
            val known = withContext(Dispatchers.Default) {
                current.page.photos.firstOrNull { it.metadata.capturedAt in period }
            }
            if (known != null) {
                mutable.value = state.value.copy(newestPending = false, dateRequest = null, dateTarget = known.id)
                return
            }
        }
        val result = withContext(Dispatchers.IO) { source.findBrowseDate(period) }
        if (result != null) {
            saveList()
            detached = true
        }
        mutable.value = if (result == null) {
            state.value.copy(dateRequest = null, dateNotFound = true)
        } else {
            state.value.copy(
                page = LibraryPage().append(result.page), pageStart = result.startCursor,
                list = Any(), unresolved = emptySet(),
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
        // An estimated edge can lie behind photos that are not listed yet. Overlap instead of skipping them.
        val cursor = if (seed.edgeConfirmed) seed.nextCursor
            else seed.nextCursor?.minus(library.pageSize / 2)?.coerceAtLeast(0)
        mutable.value = current.copy(search = LibrarySearch(query, LibraryPage(matches, cursor)))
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
        if (state.value.screen == Screen.Cloud && !savedListOpen) openSavedList()
        val current = state.value
        val known = current.page
        val source = library
        if (current.cachedGallery) {
            val fresh = withContext(Dispatchers.IO) { source.refreshNewest(known) }
            if (state.value.list !== current.list) return
            mutable.value = state.value.copy(
                page = fresh, cachedGallery = false, autoFillAllowed = true, confirmations = current.confirmations + 1,
                // Photos added since the last visit belong on the first screen unless the user has moved on.
                newestPending = !scrolled && fresh.photos.firstOrNull() !== known.photos.firstOrNull(),
            )
            scheduleSave()
            return
        }
        val older = withContext(Dispatchers.IO) { source.loadOlder(known) } ?: return
        updatePage(current.list, { it.extend(older) }) { previous, next ->
            val overlapping = pageStart == 0L && next.nextCursor?.let { it < next.photos.size } == true
            copy(page = next, autoFillAllowed = next.photos.size > previous.photos.size || !previous.edgeConfirmed || overlapping)
        }
    }

    /** Pages and confirmations can finish in any order. Apply each one to the page that is current by then. */
    private suspend fun updatePage(
        list: Any, change: (LibraryPage) -> LibraryPage, publish: PhotoState.(LibraryPage, LibraryPage) -> PhotoState,
    ) {
        while (state.value.list === list) {
            val previous = state.value.page
            val next = withContext(Dispatchers.Default) { change(previous) }
            if (state.value.list !== list) return
            if (state.value.page !== previous) continue
            mutable.value = state.value.run { publish(previous, next).copy(confirmations = confirmations + 1) }
            if (next !== previous) scheduleSave()
            return
        }
    }

    /** Owned by the visible gallery. Requests current links for saved photos where the user is looking. */
    suspend fun confirmVisible(photos: List<Photo>) {
        val current = state.value
        val target = photos.firstOrNull { it.awaitingCloud && it.id !in current.unresolved } ?: return
        if (!current.canConfirm) return
        try {
            val found = confirmAround(
                target, cloud.pageSize, { state.value.page },
                load = { withContext(Dispatchers.IO) { cloud.browsePage(it) } },
            ) { live, startsAtNewest ->
                // A listing requested before a deletion must not bring the photo back.
                if (state.value.canConfirm) updatePage(current.list, { it.reconcile(live, startsAtNewest) ?: it }) { _, next ->
                    copy(page = next)
                }
            }
            val latest = state.value
            if (latest.list !== current.list || !latest.canConfirm) return
            mutable.value = latest.copy(
                unresolved = if (found) latest.unresolved else latest.unresolved + target.id,
                search = latest.search?.let { search ->
                    if (!found || !target.awaitingCloud) return@let search
                    // The saved revision is gone. Replace or drop it in the results as well.
                    val replacement = latest.page.photos.firstOrNull { it.id == target.id }
                    search.copy(results = search.results.copy(
                        photos = search.results.photos.mapNotNull { if (it === target) replacement else it },
                    ))
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (state.value.list === current.list && state.value.busy == null) handleFailure(Action.Prefetch, failure)
        }
    }

    // Paging changes the list often. Write the latest one at most every two seconds.
    private fun scheduleSave() {
        unsaved = true
        if (saveJob?.isActive == true) return
        saveJob = viewModelScope.launch {
            while (unsaved) {
                delay(2_000)
                saveList()
            }
        }
    }

    private suspend fun saveList() {
        unsaved = false
        val current = state.value
        val disk = cloudDisk ?: return
        if (!savedListOpen || detached || current.screen != Screen.Cloud || current.pageStart != 0L ||
            current.cachedGallery || current.page.photos.isEmpty() && current.page.nextCursor != null) return
        withContext(Dispatchers.IO) { disk.writePhotos(current.page.photos) }
    }

    fun refresh() = work(Action.Library) {
        if (state.value.screen == Screen.Cloud) {
            cloud.invalidateDateIndex()
            saveList()
            savedListOpen = false
        }
        scrolled = false
        mutable.value = state.value.copy(
            page = LibraryPage(), pageStart = 0L, cachedGallery = false, list = Any(), unresolved = emptySet(), selected = null, marked = emptySet(),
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
        if (state.value.canBrowse && state.value.pendingExport == null && photo?.awaitingCloud != true) {
            mutable.value = state.value.copy(selected = photo, exported = false, feedback = null)
        }
    }

    fun toggleMarked(photo: Photo) {
        val current = state.value
        if (!current.canBrowse || current.selected != null || photo.awaitingCloud || current.visiblePage.photos.none { it.id == photo.id }) return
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
                    if (resetWindow) savedListOpen = false
                    copy(
                        page = if (resetWindow) LibraryPage() else page.remove(photo.id),
                        list = if (resetWindow) Any() else list,
                        pageStart = if (resetWindow) 0 else pageStart,
                        search = search?.let { it.copy(results = it.results.remove(photo.id)) },
                        selected = null,
                        marked = marked - photo.id,
                    )
                }
            }
            scheduleSave()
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
                if (page.photos.none { request.matches(it) && !it.awaitingCloud } && (request.rank >= 0 || isDemo)) {
                    // Rank only locates a candidate page. A changed order must never select a different item.
                    start = if (isDemo) 0 else (request.rank - source.pageSize / 2).coerceAtLeast(0)
                    page = withContext(Dispatchers.IO) {
                        var loaded = LibraryPage().append(source.browsePage(start))
                        while (isDemo) {
                            loaded = loaded.append(source.browsePage(loaded.nextCursor ?: break))
                        }
                        loaded
                    }
                    if (!isDemo) {
                        saveList()
                        detached = true
                    }
                }
                val photo = page.photos.singleOrNull(request::matches) ?: return@work exportInterrupted()
                mutable.value = state.value.copy(
                    screen = if (isDemo) Screen.Demo else Screen.Cloud, page = page, pageStart = start,
                    list = if (page === current.page) current.list else Any(),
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
            lockCloudCache()
            mutable.value = if (state.value.screen == Screen.Cloud) PhotoState(feedback = feedback)
            else state.value.copy(feedback = feedback)
        } else if ((state.value.cachedGallery || state.value.page.photos.any { it.awaitingCloud }) && feedback.reason in setOf(
            FailureReason.WebAccess, FailureReason.ApprovalRequired, FailureReason.PhotoAccessDenied,
        )) {
            savedListOpen = false
            mutable.value = state.value.copy(
                page = LibraryPage(), pageStart = 0, cachedGallery = false, list = Any(), feedback = feedback,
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
