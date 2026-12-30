package com.gphoto

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gphoto.core.ApplePhase
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    private val photos by viewModels<PhotoViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) photos.receivePhotos(intent)
        setContent {
            val darkTheme = isSystemInDarkTheme()
            val colors = if (darkTheme) darkColorScheme(
                primary = Color(0xFFA8DECE), background = Color(0xFF101A18), surface = Color(0xFF13221F),
                surfaceContainer = Color(0xFF20342E), onSurfaceVariant = Color(0xFFAFCDC3),
            ) else lightColorScheme(
                primary = Color(0xFF205D50), onPrimary = Color.White, background = Color(0xFFF4F5EE),
                surface = Color(0xFFF9F7EE), surfaceContainer = Color(0xFFE9EDE2),
                secondaryContainer = Color(0xFFDAE9DC), onSurfaceVariant = Color(0xFF496259),
            )
            MaterialTheme(colorScheme = colors) { PhotoApp(photos, window, darkTheme) }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) photos.previews.trimMemory()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        photos.receivePhotos(intent)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun PhotoApp(model: PhotoViewModel, window: Window, darkTheme: Boolean) {
    val state by model.state.collectAsStateWithLifecycle()
    val incoming by model.incomingPhotos.collectAsStateWithLifecycle()
    UploadDialog(incoming, state, model)
    val libraryGridState = key(state.screen) { rememberLazyGridState() }
    val searchGridState = rememberLazyGridState()
    var gridZoom by rememberSaveable { mutableStateOf(GalleryZoom.Standard) }
    var openedYear by rememberSaveable(state.screen) { mutableStateOf(false) }
    val zoom = if (state.search == null) gridZoom else GalleryZoom.Standard
    val gridState = if (state.search == null) libraryGridState else searchGridState
    val context = LocalContext.current
    val options = remember(context) { context.getSharedPreferences("library-display", Context.MODE_PRIVATE) }
    var originalAspect by remember { mutableStateOf(options.getBoolean("original-aspect", false)) }
    var hideScreenshots by remember { mutableStateOf(options.getBoolean("hide-screenshots", false)) }
    var jumpYear by rememberSaveable { mutableStateOf<Int?>(null) }
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val livePhotos = state.visiblePage.photos
    val showScreenshots = !hideScreenshots || state.search?.query?.media == MediaFilter.Screenshots
    val browsing = state.search == null
    val photos = remember(livePhotos, showScreenshots, browsing) {
        val filtered = if (showScreenshots) livePhotos else livePhotos.filterNot { it.metadata.isScreenshot }
        if (browsing) filtered.inGalleryOrder() else filtered
    }
    val projection = remember(photos, locale, zone) { GalleryProjection(photos, locale, zone) }
    val currentProjection by rememberUpdatedState(projection)
    val entries = projection.entries(zoom)

    LaunchedEffect(libraryGridState, model) {
        libraryGridState.interactionSource.interactions.collect { if (it is DragInteraction.Start) model.noteScroll() }
    }

    fun anchorPhoto(photoId: String, targetZoom: GalleryZoom) {
        val targetEntries = projection.entries(targetZoom)
        val index = targetEntries.indexOfFirst { it is GalleryEntry.Media && it.photo.id == photoId }
        val heading = index > 0 && targetEntries[index - 1] is GalleryEntry.Period
        libraryGridState.requestScrollToItem((index - (if (heading) 1 else 0)).coerceAtLeast(0) + state.gridLeadingItems)
        gridZoom = targetZoom
    }

    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var zoomJob by remember { mutableStateOf<Job?>(null) }
    var zoomRequest by remember { mutableIntStateOf(0) }
    val photosByKey by rememberUpdatedState(remember(photos) { photos.associateBy(Photo::galleryKey) })
    val currentState by rememberUpdatedState(state)
    val source = model.library

    fun tileWidth(target: GalleryZoom): Int = with(density) {
        val gap = (if (target.isOverview) 1.dp else 3.dp).roundToPx()
        val available = (libraryGridState.layoutInfo.viewportSize.width - gap * 2).coerceAtLeast(1)
        val columns = ((available + gap) / (target.tileWidth.dp.roundToPx() + gap)).coerceAtLeast(1)
        ((available + gap) / columns - gap).coerceAtLeast(1)
    }

    LaunchedEffect(source, libraryGridState, browsing, originalAspect, zoom, density) {
        if (!browsing) return@LaunchedEffect
        snapshotFlow { libraryGridState.layoutInfo.visibleItemsInfo.map { it.key } }.collectLatest { keys ->
            val visiblePhotos = keys.mapNotNull { photosByKey[it] }.take(48)
            model.previews.retainViewport(source, visiblePhotos)
            delay(180)
            val sizes = listOf(GalleryZoom.Years, GalleryZoom.Months, GalleryZoom.Standard)
                .map(::tileWidth).distinct()
            val requests = visiblePhotos.flatMap { photo ->
                sizes.map { ThumbnailRequest(photo, photo.galleryThumbnail(it, originalAspect)) }.distinct()
            }
            model.previews.prepareGridSwitch(source, requests)
            // While the grid is stationary, prepare local fallbacks for the denser overview.
            if (!zoom.isOverview && currentState.selected == null && !currentState.cachedGallery) {
                val layout = libraryGridState.layoutInfo
                val width = tileWidth(GalleryZoom.Years)
                val gap = with(density) { 1.dp.roundToPx() }
                val columns = ((layout.viewportSize.width - gap) / (width + gap)).coerceAtLeast(1)
                val anchor = layout.visibleItemsInfo.galleryAnchor(Offset.Unspecified)
                val window = switchWindow(
                    currentProjection.photos, anchor?.key, currentState.pageStart == 0L && !libraryGridState.canScrollForward,
                    anchor?.offset?.y ?: 0, columns, width + gap, layout.viewportSize.height,
                )
                model.previews.warmSwitchWindow(source, window)
            }
        }
    }

    suspend fun changeZoom(
        target: GalleryZoom, focus: Offset = Offset.Unspecified, destination: Offset = focus, photoId: String? = null,
    ) {
        val request = ++zoomRequest
        if (target == gridZoom || state.search != null) return
        val layout = libraryGridState.layoutInfo
        val visible = layout.visibleItemsInfo
        val anchor = visible.galleryAnchor(focus)
        val newest = visible.firstOrNull { it.key == photos.lastOrNull()?.galleryKey }
        val focusedNewestRow = newest != null && focus != Offset.Unspecified &&
            focus.y >= newest.offset.y && focus.y < newest.offset.y + newest.size.height
        val switchingAtNewest = focus == Offset.Unspecified && !libraryGridState.canScrollForward
        val atNewest = photoId == null && state.pageStart == 0L && (switchingAtNewest || focusedNewestRow)
        val anchorKey = if (photoId == null) anchor?.key else photos.firstOrNull { it.id == photoId }?.galleryKey
        val width = tileWidth(target)
        val gap = with(density) { (if (target.isOverview) 1.dp else 3.dp).roundToPx() }
        val columns = ((layout.viewportSize.width - gap) / (width + gap)).coerceAtLeast(1)
        val window = switchWindow(
            photos, anchorKey, atNewest, if (photoId == null) anchor?.offset?.y ?: 0 else 0,
            columns, width + gap, layout.viewportSize.height,
        )
        val priority = window.take(48)
        model.previews.retainViewport(source, (priority + visible.mapNotNull { photosByKey[it.key] }).distinctBy(Photo::id))
        withTimeoutOrNull(64) {
            launch {
                model.previews.prepareGridSwitch(source, priority.map { ThumbnailRequest(it, it.galleryThumbnail(width, originalAspect)) })
            }
            model.previews.warmSwitchWindow(source, window)
        }
        // Paging may replace the snapshot during preparation. Only position the grid
        // using the projection that Compose will consume for this exact snapshot.
        var snapshot: GalleryProjection
        var targetEntries: List<GalleryEntry>
        do {
            if (request != zoomRequest) return
            snapshot = currentProjection
            targetEntries = withContext(Dispatchers.Default) { snapshot.entries(target) }
        } while (snapshot !== currentProjection)
        val latest = currentState
        if (request != zoomRequest || latest.screen != state.screen || latest.search != null || latest.selected != null) return
        openedYear = photoId != null && zoom == GalleryZoom.Years
        if (atNewest) {
            libraryGridState.requestScrollToItem(targetEntries.size + latest.gridLeadingItems)
        } else {
            val index = targetEntries.indexOfFirst { it.key == anchorKey }
            if (index >= 0) {
                val anchorY = when {
                    photoId != null || anchor == null -> 0
                    focus == Offset.Unspecified -> anchor.offset.y
                    else -> {
                        val fraction = ((focus.y - anchor.offset.y) / anchor.size.height).coerceIn(0f, 1f)
                        val photo = photosByKey[anchorKey]
                        val aspect = if (originalAspect) photo?.galleryAspectRatio() ?: 1f else 1f
                        (destination.y - fraction * width / aspect).roundToInt()
                    }
                }
                libraryGridState.requestScrollToItem(index + latest.gridLeadingItems, -anchorY)
            }
        }
        gridZoom = target
    }

    fun requestZoom(target: GalleryZoom, photoId: String? = null) {
        zoomJob?.cancel()
        zoomJob = scope.launch { changeZoom(target, photoId = photoId) }
    }

    fun openPeriod(photoId: String) {
        requestZoom(if (zoom == GalleryZoom.Years) GalleryZoom.Months else GalleryZoom.Standard, photoId)
    }
    LaunchedEffect(state.newestPending, state.cachedGallery, state.busy, state.page.nextCursor, entries.size, browsing) {
        if (browsing && state.newestPending && (state.cachedGallery || state.busy == null && state.page.nextCursor != 0L)) {
            libraryGridState.requestScrollToItem(entries.size + state.gridLeadingItems)
            model.consumeNewestTarget()
        }
    }
    LaunchedEffect(state.dateTarget, state.busy) {
        if (state.busy != null) return@LaunchedEffect
        val target = state.dateTarget
        if (target != null) {
            anchorPhoto(target, zoom)
            model.consumeDateTarget()
        }
    }
    val initialJumpYear = jumpYear
    if (initialJumpYear != null && state.search == null && state.screen in listOf(Screen.Demo, Screen.Cloud)) {
        LibraryDateDialog(initialJumpYear, enabled = state.busy == null, onDismiss = { jumpYear = null }, onJump = { period ->
            jumpYear = null
            model.jumpTo(period)
        })
    }
    val snackbar = remember { SnackbarHostState() }
    val trashedMessage = stringResource(if (state.screen == Screen.Demo) R.string.trash_demo_done else R.string.trash_done)
    LaunchedEffect(state.trashed) {
        if (state.trashed) {
            snackbar.showSnackbar(trashedMessage)
            model.dismissTrashNotice()
        }
    }
    val noDate = stringResource(R.string.library_no_date_matches)
    LaunchedEffect(state.dateNotFound) {
        if (state.dateNotFound) {
            snackbar.showSnackbar(noDate)
            model.dismissDateNotice()
        }
    }
    LaunchedEffect(state.shareIntent) {
        val intent = state.shareIntent ?: return@LaunchedEffect
        model.consumeShareIntent()
        try {
            context.startActivity(Intent.createChooser(intent, null))
        } catch (_: ActivityNotFoundException) {
            model.shareLaunchFailed()
        }
    }
    var confirmBatchTrash by rememberSaveable { mutableStateOf(false) }
    if (confirmBatchTrash && state.marked.isNotEmpty()) {
        val count = state.marked.size
        val message = if (state.screen == Screen.Demo) R.plurals.trash_batch_demo else R.plurals.trash_batch_cloud
        AlertDialog(
            onDismissRequest = { confirmBatchTrash = false },
            title = { Text(stringResource(R.string.trash_action)) },
            text = { Text(pluralStringResource(message, count, count)) },
            dismissButton = { TextButton(onClick = { confirmBatchTrash = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatchTrash = false
                    model.moveMarkedToTrash()
                }) { Text(stringResource(R.string.trash_confirm)) }
            },
        )
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), model::saveTo)
    val back: (() -> Unit)? = when {
        state.selected != null -> if (state.busy == Action.Export) model::cancelExport else ({ model.select(null) })
        state.marked.isNotEmpty() -> if (state.busy == Action.Share) model::cancelShare else model::clearMarked
        state.search != null -> model::closeSearch
        state.busy == Action.DateJump -> model::cancelLibraryLookup
        openedYear -> ({ requestZoom(GalleryZoom.Years) })
        state.screen == Screen.Demo -> model::leaveDemo
        state.screen in listOf(Screen.Login, Screen.Verification) -> model::signOut
        else -> null
    }
    BackHandler(enabled = back != null) { back?.invoke() }
    val selected = state.selected
    var returnTile by remember(selected?.id) { mutableStateOf<Rect?>(null) }
    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = if (selected == null) Modifier else Modifier.clearAndSetSemantics { invisibleToUser() },
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                if (state.marked.isNotEmpty()) SelectionActions(state, model, onTrash = { confirmBatchTrash = true })
            },
            topBar = {
                if (state.marked.isNotEmpty()) {
                    TopAppBar(
                        title = { Text(pluralStringResource(R.plurals.selection_count, state.marked.size, state.marked.size)) },
                        navigationIcon = {
                            IconButton(onClick = model::clearMarked, enabled = state.canBrowse) {
                                Icon(Icons.Filled.Close, stringResource(R.string.selection_clear))
                            }
                        },
                    )
                } else if (state.screen == Screen.Demo || state.screen == Screen.Cloud) {
                    val search = state.search
                    if (search != null) {
                        LibrarySearchBar(search, state.busy == null, onSearch = { query ->
                            searchGridState.requestScrollToItem(0)
                            model.search(query)
                        }, onClose = model::closeSearch)
                    } else {
                        Column {
                            LibraryHeader(
                                state, model, gridZoom, originalAspect, hideScreenshots,
                                onGridZoom = { requestZoom(it) },
                                onOriginalAspect = {
                                    originalAspect = !originalAspect
                                    options.edit { putBoolean("original-aspect", originalAspect) }
                                },
                                onHideScreenshots = {
                                    hideScreenshots = !hideScreenshots
                                    options.edit { putBoolean("hide-screenshots", hideScreenshots) }
                                },
                                onSearch = {
                                    searchGridState.requestScrollToItem(0)
                                    model.openSearch()
                                },
                            )
                            LibraryNavigation(gridZoom, state.canBrowse, state.busy == null, { requestZoom(it) }) {
                                val anchor = gridState.layoutInfo.visibleItemsInfo.galleryAnchor(Offset.Unspecified)
                                val photo = photos.firstOrNull { it.galleryKey == anchor?.key }
                                jumpYear = photo?.captureYear(zone)
                                    ?: LocalDate.now().year
                            }
                        }
                    }
                } else {
                    TopAppBar(
                        title = { Text(stringResource(if (state.screen == Screen.Verification) R.string.two_factor else R.string.app_name)) },
                        navigationIcon = {
                            if (state.screen == Screen.Login || state.screen == Screen.Verification) {
                                IconButton(onClick = model::signOut, enabled = state.busy == null) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                                }
                            }
                        },
                    )
                }
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (state.busy != null && state.busy != Action.Prefetch && !state.cachedGallery) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (state.busy == Action.DateJump || state.busy == Action.Search) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(requireNotNull(state.busy).title), Modifier.weight(1f))
                        TextButton(onClick = model::cancelLibraryLookup) { Text(stringResource(R.string.cancel)) }
                    }
                }
                if (state.marked.isNotEmpty()) {
                    state.feedback?.let { Box(Modifier.padding(12.dp)) { FeedbackCard(it) } }
                }
                when (state.screen) {
                    Screen.Welcome, Screen.Login, Screen.Verification -> Landing(state, model)
                    Screen.Demo, Screen.Cloud -> Gallery(
                        state, model, gridState, zoom, entries, originalAspect,
                        onTileBounds = { returnTile = it },
                        onZoom = { target, focus, destination -> changeZoom(target, focus, destination) },
                        onOpenPeriod = ::openPeriod,
                    )
                }
            }
        }
        if (selected != null) {
            DisposableEffect(window, darkTheme) {
                val bars = WindowCompat.getInsetsController(window, window.decorView)
                val lightStatus = bars.isAppearanceLightStatusBars
                val lightNavigation = bars.isAppearanceLightNavigationBars
                bars.isAppearanceLightStatusBars = !darkTheme
                bars.isAppearanceLightNavigationBars = !darkTheme
                onDispose {
                    bars.isAppearanceLightStatusBars = lightStatus
                    bars.isAppearanceLightNavigationBars = lightNavigation
                }
            }
            PhotoViewer(
                state = state, photos = remember(photos, selected.id, state.confirmations) { photos.confirmedAround(selected.id) },
                selected = selected, library = model.library, previews = model.previews,
                darkTheme = darkTheme,
                onSelect = model::select,
                onClose = { model.select(null) },
                returnTarget = returnTile,
                onExport = { photo ->
                    model.beginExport(photo)
                    picker.launch(null)
                },
                onCancelExport = model::cancelExport,
                canMoveToTrash = model.trash::canMoveToTrash,
                onMoveToTrash = model::moveToTrash,
            )
        }
    }
}

@Composable
private fun Landing(state: PhotoState, model: PhotoViewModel) {
    val enabled = state.busy == null
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 530.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            state.feedback?.let { FeedbackCard(it) }
            when (state.screen) {
                Screen.Welcome -> {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(28.dp)) {
                        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.welcome_title), style = MaterialTheme.typography.displaySmall)
                            Text(stringResource(R.string.welcome_detail), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    Button(onClick = model::showDemo, enabled = enabled || state.busy == Action.Restore, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.open_demo))
                    }
                    OutlinedButton(onClick = model::showLogin, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.sign_in))
                    }
                    if (state.feedback?.action == Action.Restore && state.feedback.reason != FailureReason.Reauthenticate) {
                        TextButton(onClick = model::restore, enabled = enabled) { Text(stringResource(R.string.restore)) }
                    }
                }
                Screen.Login -> Login(enabled, model::login)
                Screen.Verification -> Verify(state, model)
                else -> Unit
            }
        }
    }
}

@Composable
private fun Login(enabled: Boolean, onLogin: (String, CharArray) -> Unit) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Text(stringResource(R.string.sign_in), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.experimental))
    OutlinedTextField(
        value = username, onValueChange = { username = it }, singleLine = true, enabled = enabled,
        label = { Text(stringResource(R.string.account)) }, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
    )
    OutlinedTextField(
        value = password, onValueChange = { password = it }, singleLine = true, enabled = enabled,
        label = { Text(stringResource(R.string.password)) }, modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
    Button(enabled = enabled && username.isNotBlank() && password.isNotEmpty(), onClick = {
        val secret = password.toCharArray()
        password = ""
        onLogin(username, secret)
    }) { Text(stringResource(R.string.sign_in)) }
}

@Composable
private fun Verify(state: PhotoState, model: PhotoViewModel) {
    var code by remember { mutableStateOf("") }
    val enabled = state.busy == null
    val challenge = state.challenge ?: return
    Text(stringResource(if (state.codeSent) R.string.enter_code else R.string.choose_code))
    if (challenge.supportsDevice) {
        OutlinedButton(onClick = { model.sendCode(null) }, enabled = enabled) { Text(stringResource(R.string.trusted_device)) }
    }
    challenge.phones.forEachIndexed { index, phone ->
        val label = phone.label ?: (index + 1).toString()
        OutlinedButton(onClick = { model.sendCode(phone.id) }, enabled = enabled) {
            Text(stringResource(R.string.send_sms, label))
        }
    }
    if (state.codeSent) {
        OutlinedTextField(
            value = code, onValueChange = { code = it.filter { digit -> digit in '0'..'9' }.take(6) },
            singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.code)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        )
        Button(onClick = {
            val secret = code.toCharArray()
            code = ""
            model.verify(secret)
        }, enabled = enabled && code.length == 6) { Text(stringResource(R.string.verify)) }
    }
    TextButton(onClick = model::signOut, enabled = enabled) { Text(stringResource(R.string.cancel_sign_in)) }
}

@Composable
private fun LibraryHeader(
    state: PhotoState, model: PhotoViewModel, zoom: GalleryZoom, originalAspect: Boolean, hideScreenshots: Boolean,
    onGridZoom: (GalleryZoom) -> Unit, onOriginalAspect: () -> Unit, onHideScreenshots: () -> Unit, onSearch: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val count = state.page.photos.size
    val locale = LocalConfiguration.current.locales[0]
    val countText = remember(count, locale) { NumberFormat.getIntegerInstance(locale).format(count) }

    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.screen == Screen.Demo) {
                IconButton(onClick = model::leaveDemo, enabled = state.busy == null) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    stringResource(if (state.screen == Screen.Demo) R.string.demo_library else R.string.library_heading),
                    style = MaterialTheme.typography.headlineMedium,
                )
                if (zoom != GalleryZoom.Years) Text(
                    pluralStringResource(R.plurals.library_loaded, count, countText),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            IconButton(onClick = onSearch, enabled = state.busy == null) {
                Icon(Icons.Filled.Search, stringResource(R.string.library_search))
            }
            Box {
                FilledTonalIconButton(onClick = { menuOpen = true }, enabled = state.busy == null) {
                    Icon(Icons.Filled.MoreVert, stringResource(R.string.library_options))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    GalleryZoom.entries.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(stringResource(option.title)) },
                            leadingIcon = {
                                if (option == zoom) Icon(Icons.Filled.Check, contentDescription = null)
                            },
                            modifier = Modifier.semantics { selected = option == zoom },
                            onClick = {
                                menuOpen = false
                                onGridZoom(option)
                            },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_original_aspect)) },
                        leadingIcon = { if (originalAspect) Icon(Icons.Filled.Check, contentDescription = null) },
                        modifier = Modifier.semantics { selected = originalAspect },
                        onClick = { menuOpen = false; onOriginalAspect() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_hide_screenshots)) },
                        leadingIcon = { if (hideScreenshots) Icon(Icons.Filled.Check, contentDescription = null) },
                        modifier = Modifier.semantics { selected = hideScreenshots },
                        onClick = { menuOpen = false; onHideScreenshots() },
                    )
                    if (state.screen == Screen.Cloud) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.refresh)) },
                            enabled = state.busy == null,
                            onClick = {
                                menuOpen = false
                                model.refresh()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.sign_out)) },
                            enabled = state.busy == null,
                            onClick = {
                                menuOpen = false
                                model.signOut()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectionActions(state: PhotoState, model: PhotoViewModel, onTrash: () -> Unit) {
    val canTrash = state.page.photos.filter { it.id in state.marked }.all(model.trash::canMoveToTrash)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            if (state.busy == Action.Share) {
                TextButton(onClick = model::cancelShare) { Text(stringResource(R.string.cancel)) }
            } else {
                TextButton(onClick = model::shareMarked, enabled = state.busy == null) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.share_action))
                }
                TextButton(onClick = onTrash, enabled = canTrash && state.busy == null) {
                    Icon(Icons.Outlined.Delete, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.trash_short))
                }
            }
        }
    }
}

@Composable
internal fun VideoBadge(modifier: Modifier = Modifier, compact: Boolean = false) {
    Surface(
        modifier = modifier.padding(3.dp), shape = RoundedCornerShape(4.dp),
        color = Color.Black.copy(alpha = 0.72f), contentColor = Color.White,
    ) {
        if (compact) {
            Icon(Icons.Filled.PlayArrow, stringResource(R.string.video), Modifier.padding(2.dp).size(12.dp))
        } else {
            Text(stringResource(R.string.video), Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall)
        }
    }
}

private data class PreviewResult(val image: Bitmap? = null, val failure: Feedback? = null, val loaded: Boolean = false)

@Composable
internal fun Preview(
    previews: PreviewCache, library: PhotoLibrary, photo: Photo, size: PreviewSize, description: Boolean = true,
    zoom: PhotoZoom? = null, thumbnail: ThumbnailSize = ThumbnailSize.Standard,
    originalAspect: Boolean = false, allowLoad: Boolean = true, animateAppearance: Boolean = true,
    retryVisible: Boolean = false, localOnly: Boolean = false,
) {
    var displayed by remember(previews, library, photo.id, photo.previewRevision ?: photo, size) { mutableStateOf<Bitmap?>(null) }
    var result by remember(previews, library, photo, size, thumbnail) {
        val cached = previews.cached(library, photo, size, thumbnail)
        val available = cached ?: if (size == PreviewSize.Thumbnail) previews.cachedThumbnail(library, photo) ?: displayed
        else null
        mutableStateOf(PreviewResult(available, loaded = cached != null))
    }
    LaunchedEffect(previews, library, photo, size, thumbnail, allowLoad, localOnly) {
        if (result.loaded || !allowLoad) return@LaunchedEffect
        if (size == PreviewSize.Thumbnail && result.image == null) {
            // Any local size is better than an empty tile while the matching one is on its way.
            previews.localThumbnail(library, photo, thumbnail, onlySmaller = !localOnly)?.let { result = PreviewResult(it) }
        }
        if (localOnly) return@LaunchedEffect
        result = try {
            val loaded = if (retryVisible) retryGalleryPreview { previews.load(library, photo, size, thumbnail) }
                else previews.load(library, photo, size, thumbnail)
            PreviewResult(loaded ?: result.image, loaded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PreviewResult(result.image, failure = Feedback(Action.Preview, failure), loaded = true)
        }
    }
    val bitmap = result.image
    if (size == PreviewSize.Thumbnail && bitmap != null) SideEffect { displayed = bitmap }
    val alpha = if (animateAppearance) animateFloatAsState(
        targetValue = if (bitmap == null && size == PreviewSize.Thumbnail) 0f else 1f,
        animationSpec = tween(120), label = "Thumbnail visibility",
    ).value else 1f
    val label = if (description) photo.filename ?: stringResource(R.string.unnamed_photo) else null
    when {
        bitmap != null && zoom != null -> ZoomablePhoto(bitmap, label, zoom)
        bitmap != null -> Image(
            bitmap.asImageBitmap(), label,
            Modifier.fillMaxSize().then(if (animateAppearance) Modifier.graphicsLayer { this.alpha = alpha } else Modifier),
            contentScale = if (size == PreviewSize.Thumbnail && !originalAspect) ContentScale.Crop else ContentScale.Fit,
        )
        !result.loaded && size == PreviewSize.Detail -> CircularProgressIndicator(Modifier.size(28.dp))
        result.failure != null && size == PreviewSize.Detail -> FeedbackCard(requireNotNull(result.failure))
        result.loaded && !photo.isVideo && thumbnail >= ThumbnailSize.Standard ->
            Text(stringResource(R.string.no_preview), Modifier.padding(8.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun FeedbackCard(feedback: Feedback) {
    val context = LocalContext.current
    val operation = stringResource(feedback.action.title)
    val phase = feedback.phase?.let { stringResource(when (it) {
        ApplePhase.Setup -> R.string.phase_setup
        ApplePhase.SignIn -> R.string.sign_in
        ApplePhase.Verification -> R.string.verify
        ApplePhase.Trust -> R.string.phase_trust
        ApplePhase.Restore -> R.string.restore
        ApplePhase.Photos -> R.string.library
        ApplePhase.Approval -> R.string.approve
        ApplePhase.Media -> R.string.phase_media
        ApplePhase.Trash -> R.string.trash_action
        ApplePhase.Upload -> R.string.upload_title
    }) } ?: operation
    val message = stringResource(feedback.localMessage ?: when (feedback.reason) {
        FailureReason.SignInRejected -> R.string.error_sign_in
        FailureReason.AccountConfirmation -> R.string.error_account
        FailureReason.InvalidCode -> R.string.error_code
        FailureReason.Reauthenticate -> R.string.error_reauth
        FailureReason.WebAccess -> R.string.error_web_access
        FailureReason.ApprovalRequired -> R.string.error_approval
        FailureReason.PhotoAccessDenied -> R.string.error_denied
        FailureReason.ServiceUnavailable -> R.string.error_service
        FailureReason.InvalidResponse -> R.string.error_response
        FailureReason.Network -> R.string.error_network
        FailureReason.TrashRejected -> R.string.error_trash_rejected
        FailureReason.TrashUnconfirmed -> R.string.error_trash_unconfirmed
        FailureReason.UploadUnavailable -> R.string.upload_unavailable
        FailureReason.UploadRejected -> R.string.upload_rejected
        FailureReason.UploadUnconfirmed -> R.string.upload_unconfirmed
        null -> when (feedback.action) {
            Action.Export -> R.string.error_export
            Action.Share -> R.string.error_share
            Action.Upload -> R.string.upload_unreadable
            Action.PlayVideo -> R.string.video_unavailable
            else -> R.string.error_generic
        }
    })
    val status = feedback.status?.let { stringResource(R.string.diagnosis_http, it) }
    val diagnosis = listOfNotNull(
        stringResource(R.string.diagnosis_operation, operation), stringResource(R.string.diagnosis_phase, phase), status,
    ).joinToString("\n")
    val label = stringResource(R.string.copy_diagnosis)
    Surface(
        modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = RoundedCornerShape(14.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text(message)
            if (status != null) Text(status, style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, diagnosis))
            }) { Text(label) }
        }
    }
}
