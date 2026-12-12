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
import com.gphoto.core.PhotoDateRange
import com.gphoto.core.PhotoExporter
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PhotoPage
import com.gphoto.core.PhotoTrash
import com.gphoto.core.PhotoYearSpan
import com.gphoto.core.SessionState
import com.gphoto.core.TwoFactorChallenge
import com.gphoto.core.UploadReceipt
import java.io.File
import java.io.IOException
import java.time.ZoneId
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
    PreviousPage(R.string.library), Prefetch(R.string.library_loading),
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
    val autoFillAllowed: Boolean = true,
    val years: YearOverview = YearOverview(),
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
    val hasPreviousPage get() = search == null && !cachedGallery && pageStart > 0
    val canAutoLoad get() = search?.autoLoad ?: (!cachedGallery && autoFillAllowed)
    val gridLeadingItems get() = (if (hasPreviousPage) 1 else 0) +
        (if (feedback != null && marked.isEmpty()) 1 else 0)
}

internal data class YearOverview(
    val span: PhotoYearSpan? = null,
    val loaded: Boolean = false,
    val feedback: Feedback? = null,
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
            SessionState.Restored -> openCloud(restoreViewport = true)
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

    private suspend fun openCloud(restoreViewport: Boolean = false) {
        val accountId = cloud.cacheAccountId
        val disk = accountId?.let { withContext(Dispatchers.IO) { galleryDisk.openCloud(it) } }
        cloudDisk = disk
        mutable.value = PhotoState(screen = Screen.Cloud, busy = Action.Library)
        val viewport = if (restoreViewport && disk != null) withContext(Dispatchers.IO) { disk.readSnapshot() } else null
        if (viewport == null) {
            loadPage()
            return
        }

        withContext(Dispatchers.IO) { cloud.checkPhotoAccess() }
        coroutineScope {
            val fresh = async(Dispatchers.IO) {
                try {
                    Result.success(readGalleryPage(viewport.startRank))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }
            for (row in viewport.photos.chunked(4).asReversed()) {
                coroutineScope { row.forEach { photo -> launch { previews.warmThumbnail(cloud, photo) } } }
            }
            mutable.value = state.value.copy(
                page = LibraryPage(viewport.photos, viewport.startRank), pageStart = viewport.startRank,
                cachedGallery = true, dateTarget = null,
            )
            replaceCachedGallery(fresh.await().getOrThrow())
        }
    }

    suspend fun rememberViewport(visibleIds: List<String>) {
        val current = state.value
        val disk = cloudDisk ?: return
        if (current.screen != Screen.Cloud || current.cachedGallery || current.search != null ||
            current.selected != null || current.marked.isNotEmpty() || visibleIds.isEmpty()
            || current.busy !in listOf(null, Action.Prefetch)
        ) return
        val start = current.page.photos.indexOfFirst { it.id == visibleIds.first() }
        if (start < 0) return
        val ids = visibleIds.toHashSet()
        val photos = current.page.photos.asSequence().drop(start).filter { it.id in ids }
            .take(ids.size).toList()
        withContext(Dispatchers.IO) { disk.writeSnapshot(GallerySnapshot(current.pageStart + start, photos)) }
    }

    private suspend fun discardCloudCache() {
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

    suspend fun loadYearOverview(zone: ZoneId) {
        val initial = state.value
        if (initial.years.loaded) return
        if (initial.busy == Action.Prefetch) operation?.cancelAndJoin()
        val source = library
        val overview = try {
            YearOverview(withContext(Dispatchers.IO) { source.yearSpan(zone) }, loaded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            YearOverview(loaded = true, feedback = Feedback(Action.Library, failure))
        }
        val current = state.value
        if (current.screen == initial.screen && library === source && current.years === initial.years) {
            mutable.value = current.copy(years = overview)
        }
    }

    fun resetYearOverview() {
        mutable.value = state.value.copy(years = YearOverview())
    }

    fun previousPage() = work(Action.PreviousPage) {
        val current = state.value
        if (!current.hasPreviousPage) return@work
        val source = library
        val start = (current.pageStart - source.pageSize).coerceAtLeast(0)
        val preceding = withContext(Dispatchers.IO) {
            buildList {
                var cursor = start
                while (cursor < current.pageStart) {
                    val page = source.page(cursor, (current.pageStart - cursor).toInt())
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
        val result = withContext(Dispatchers.IO) { source.findDate(period) }
        mutable.value = if (result == null) {
            state.value.copy(dateRequest = null, dateNotFound = true)
        } else {
            state.value.copy(
                page = LibraryPage().append(result.page), pageStart = result.startCursor,
                autoFillAllowed = true, dateRequest = null, dateTarget = result.firstMatch.id,
            )
        }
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
            Action.PreviousPage -> previousPage()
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
                val batch = source.page(cursor)
                PhotoPage(batch.photos.filter(query::matches), batch.nextCursor?.takeIf { it > cursor })
            }
            val results = previous.results.append(page)
            matchesAdded += results.photos.size - previous.results.photos.size
            mutable.value = state.value.copy(search = previous.copy(results = results))
        }
    }

    private suspend fun loadPage() {
        if (state.value.cachedGallery) {
            val rank = state.value.pageStart
            replaceCachedGallery(withContext(Dispatchers.IO) { readGalleryPage(rank) })
            return
        }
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

    private suspend fun readGalleryPage(rank: Long): Pair<Long, PhotoPage> {
        val page = cloud.page(rank)
        return if (rank > 0 && page.photos.isEmpty()) 0L to cloud.page(0) else rank to page
    }

    private fun replaceCachedGallery(fresh: Pair<Long, PhotoPage>) {
        val (rank, page) = fresh
        val current = state.value
        val firstVisible = current.page.photos.firstOrNull()?.id
        mutable.value = current.copy(
            page = LibraryPage().append(page), pageStart = rank, cachedGallery = false, autoFillAllowed = true,
            dateTarget = firstVisible?.takeIf { id -> page.photos.any { it.id == id } },
        )
    }

    fun refresh() = work(Action.Library) {
        if (state.value.screen == Screen.Cloud) cloud.invalidateDateIndex()
        mutable.value = state.value.copy(
            page = LibraryPage(), pageStart = 0L, cachedGallery = false, selected = null, marked = emptySet(),
            dateRequest = null, years = YearOverview(),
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
                if (uploaded > 0) resetYearOverview()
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
                        years = YearOverview(),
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
                if (feedback.reason == FailureReason.Reauthenticate) {
                    discardCloudCache()
                    mutable.value = if (state.value.screen == Screen.Cloud) PhotoState(feedback = feedback)
                    else state.value.copy(feedback = feedback)
                } else if (state.value.cachedGallery && feedback.reason in setOf(
                    FailureReason.WebAccess, FailureReason.ApprovalRequired, FailureReason.PhotoAccessDenied,
                )) {
                    mutable.value = state.value.copy(
                        page = LibraryPage(), pageStart = 0, cachedGallery = false, feedback = feedback,
                    )
                } else {
                    mutable.value = state.value.copy(feedback = feedback)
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
