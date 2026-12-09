package com.gphoto

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gphoto.core.ApplePhase
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterNotNull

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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        photos.receivePhotos(intent)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhotoApp(model: PhotoViewModel, window: Window, darkTheme: Boolean) {
    val state by model.state.collectAsStateWithLifecycle()
    val incoming by model.incomingPhotos.collectAsStateWithLifecycle()
    UploadDialog(incoming, state, model)
    val gridState = key(state.screen) { rememberLazyGridState() }
    var compactGrid by rememberSaveable { mutableStateOf(true) }
    val snackbar = remember { SnackbarHostState() }
    val trashedMessage = stringResource(if (state.screen == Screen.Demo) R.string.trash_demo_done else R.string.trash_done)
    LaunchedEffect(state.trashed) {
        if (state.trashed) {
            snackbar.showSnackbar(trashedMessage)
            model.dismissTrashNotice()
        }
    }
    val context = LocalContext.current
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
        state.screen == Screen.Demo -> model::leaveDemo
        state.screen in listOf(Screen.Login, Screen.Verification) -> model::signOut
        else -> null
    }
    BackHandler(enabled = back != null) { back?.invoke() }
    val selected = state.selected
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
            state = state, selected = selected, library = model.library, previews = model.previews, darkTheme = darkTheme,
            onSelect = model::select,
            onClose = { model.select(null) },
            onExport = { photo ->
                model.beginExport(photo)
                picker.launch(null)
            },
            onCancelExport = model::cancelExport,
            canMoveToTrash = model.trash::canMoveToTrash,
            onMoveToTrash = model::moveToTrash,
        )
        return
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (state.marked.isNotEmpty()) SelectionActions(state, model, onTrash = { confirmBatchTrash = true })
        },
        topBar = {
            if (state.marked.isNotEmpty()) {
                TopAppBar(
                    title = { Text(pluralStringResource(R.plurals.selection_count, state.marked.size, state.marked.size)) },
                    navigationIcon = {
                        IconButton(onClick = model::clearMarked, enabled = state.busy == null) {
                            Icon(Icons.Filled.Close, stringResource(R.string.selection_clear))
                        }
                    },
                )
            } else if (state.screen == Screen.Demo || state.screen == Screen.Cloud) {
                LibraryHeader(state, model, compactGrid, onGridDensityChange = { compactGrid = !compactGrid })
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
            state.busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (state.marked.isNotEmpty()) {
                state.feedback?.let { Box(Modifier.padding(12.dp)) { FeedbackCard(it) } }
            }
            when (state.screen) {
                Screen.Welcome, Screen.Login, Screen.Verification -> Landing(state, model)
                Screen.Demo, Screen.Cloud -> Gallery(state, model, gridState, compactGrid)
            }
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
private fun LibraryHeader(state: PhotoState, model: PhotoViewModel, compact: Boolean, onGridDensityChange: () -> Unit) {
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
                Text(
                    pluralStringResource(R.plurals.library_loaded, count, countText),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Box {
                FilledTonalIconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Filled.MoreVert, stringResource(R.string.library_options))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(if (compact) R.string.library_large_tiles else R.string.library_compact_tiles)) },
                        onClick = {
                            menuOpen = false
                            onGridDensityChange()
                        },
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Gallery(state: PhotoState, model: PhotoViewModel, gridState: LazyGridState, compact: Boolean) {
    val photos = state.page.photos
    val latestState by rememberUpdatedState(state)
    LaunchedEffect(gridState, model) {
        snapshotFlow {
            val current = latestState
            val count = current.page.photos.size
            val layout = gridState.layoutInfo
            current.page.nextCursor?.takeIf {
                count > 0 && current.autoFillAllowed && current.busy == null && current.feedback == null &&
                    current.marked.isEmpty() && gridState.firstVisibleItemIndex == 0 &&
                    gridState.firstVisibleItemScrollOffset == 0 && layout.totalItemsCount == count + 1 &&
                    layout.visibleItemsInfo.any { item ->
                        item.index == count - 1 && item.offset.y + item.size.height <= layout.viewportEndOffset
                    }
            }
        }.filterNotNull().collect(model::fillVisibleGallery)
    }
    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(if (compact) 72.dp else 116.dp),
        contentPadding = PaddingValues(horizontal = 3.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        state.feedback?.takeIf { state.marked.isEmpty() }?.let { feedback ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FeedbackCard(feedback)
                    if (feedback.reason == FailureReason.ApprovalRequired || feedback.reason == FailureReason.WebAccess) {
                        Button(onClick = model::approve, enabled = state.busy == null) {
                            Text(stringResource(R.string.approve))
                        }
                    }
                }
            }
        }
        items(photos, key = Photo::id) { photo ->
            val shape = RoundedCornerShape(if (compact) 3.dp else 7.dp)
            val selectionActive = state.marked.isNotEmpty()
            val marked = photo.id in state.marked
            Box(
                Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)
                    .combinedClickable(
                        enabled = state.busy == null,
                        onClickLabel = stringResource(if (selectionActive) R.string.selection_toggle else R.string.detail),
                        onLongClickLabel = stringResource(R.string.selection_toggle),
                        onLongClick = { model.toggleMarked(photo) },
                        onClick = { if (selectionActive) model.toggleMarked(photo) else model.select(photo) },
                    )
                    .then(if (selectionActive) Modifier.semantics { selected = marked } else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Preview(model.previews, model.library, photo, PreviewSize.Thumbnail)
                if (photo.isVideo) VideoBadge(Modifier.align(Alignment.BottomEnd))
                if (marked) {
                    Surface(
                        modifier = Modifier.align(Alignment.TopStart).padding(5.dp).size(24.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ) {
                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.padding(4.dp))
                    }
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                when {
                    state.busy != null -> Text(stringResource(state.busy.title))
                    state.feedback?.reason in setOf(FailureReason.ApprovalRequired, FailureReason.WebAccess) -> Unit
                    state.feedback != null -> TextButton(onClick = model::nextPage) { Text(stringResource(R.string.retry)) }
                    state.page.nextCursor != null -> OutlinedButton(onClick = model::nextPage) {
                        Text(stringResource(R.string.load_more))
                    }
                    photos.isEmpty() -> Text(stringResource(R.string.empty))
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
    zoom: PhotoZoom? = null,
) {
    var result by remember(previews, library, photo, size) {
        val cached = previews.cached(library, photo, size)
        mutableStateOf(PreviewResult(cached, loaded = cached != null))
    }
    LaunchedEffect(previews, library, photo, size) {
        if (result.loaded) return@LaunchedEffect
        result = try {
            PreviewResult(previews.load(library, photo, size), loaded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PreviewResult(failure = Feedback(Action.Preview, failure), loaded = true)
        }
    }
    val bitmap = result.image
    val label = if (description) photo.filename ?: stringResource(R.string.unnamed_photo) else null
    when {
        bitmap != null && zoom != null -> ZoomablePhoto(bitmap, label, zoom)
        bitmap != null -> Image(
            bitmap.asImageBitmap(), label,
            Modifier.fillMaxSize(),
            contentScale = if (size == PreviewSize.Thumbnail) ContentScale.Crop else ContentScale.Fit,
        )
        !result.loaded && size == PreviewSize.Detail -> CircularProgressIndicator(Modifier.size(28.dp))
        result.failure != null && size == PreviewSize.Detail -> FeedbackCard(requireNotNull(result.failure))
        result.loaded && !photo.isVideo -> Text(stringResource(R.string.no_preview), Modifier.padding(8.dp), style = MaterialTheme.typography.labelMedium)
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
