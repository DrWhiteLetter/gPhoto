package com.gphoto

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val darkViewerColors = darkColorScheme(
    primary = Color(0xFFA8DECE),
    onPrimary = Color(0xFF10382E),
    secondaryContainer = Color(0xFF254238),
    onSecondaryContainer = Color(0xFFCCEFE2),
    background = Color(0xFF101A18),
    surface = Color(0xFF192923),
    surfaceContainerLowest = Color(0xFF0C1513),
    surfaceContainerLow = Color(0xFF1F312B),
    onSurface = Color(0xFFE7F0EA),
    onSurfaceVariant = Color(0xFFAFCDC3),
)

private val lightViewerColors = lightColorScheme(
    primary = Color(0xFF205D50),
    onPrimary = Color.White,
    secondaryContainer = Color(0xFFD8EADF),
    onSecondaryContainer = Color(0xFF163C33),
    background = Color(0xFFF4F5EE),
    surface = Color(0xFFFAFAF3),
    surfaceContainerLowest = Color(0xFFE6EBE1),
    surfaceContainerLow = Color(0xFFE9EFE6),
    onSurface = Color(0xFF1E2D27),
    onSurfaceVariant = Color(0xFF496259),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhotoViewer(
    state: PhotoState,
    photos: List<Photo>,
    selected: Photo,
    library: PhotoLibrary,
    previews: PreviewCache,
    darkTheme: Boolean,
    onSelect: (Photo) -> Unit,
    onClose: () -> Unit,
    returnTarget: Rect?,
    onExport: (Photo) -> Unit,
    onCancelExport: () -> Unit,
    canMoveToTrash: (Photo) -> Boolean,
    onMoveToTrash: (Photo) -> Unit,
) {
    val initialPage = photos.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = initialPage) { photos.size }
    val photo = photos.getOrNull(pager.currentPage) ?: selected
    val zoom = remember(photo.id) { PhotoZoom() }
    val scope = rememberCoroutineScope()
    var infoOpen by rememberSaveable { mutableStateOf(false) }
    var trashCandidate by remember { mutableStateOf<Photo?>(null) }
    val navigationEnabled = state.canBrowse && state.pendingExport == null

    val density = LocalDensity.current
    val dragRange = with(density) { 360.dp.toPx() }
    var viewport by remember(photo.id) { mutableStateOf<Rect?>(null) }
    var drag by remember(photo.id) { mutableFloatStateOf(0f) }
    var returnProgress by remember { mutableFloatStateOf(0f) }
    var returnBitmap by remember(photo.id) { mutableStateOf<Bitmap?>(null) }
    var startBounds by remember(photo.id) { mutableStateOf<Rect?>(null) }
    var closing by remember { mutableStateOf(false) }
    var settle by remember { mutableStateOf<Job?>(null) }
    var viewerOrigin by remember { mutableStateOf(Offset.Zero) }
    val interactionEnabled = navigationEnabled && drag == 0f && !closing

    fun pull(distance: Float) {
        if (closing) return
        settle?.cancel()
        drag = distance.coerceAtLeast(0f)
        if (drag == 0f) return
        if (returnBitmap == null) {
            val bitmap = previews.cached(library, photo, PreviewSize.Detail)
                ?: previews.cached(library, photo, PreviewSize.Thumbnail)
                ?: return
            val area = viewport ?: return
            if (area.width <= 0f || area.height <= 0f) return
            returnBitmap = bitmap
            startBounds = area.fit(bitmap)
        }
    }

    fun finishPull(dismiss: Boolean) {
        if (closing || drag == 0f) return
        settle?.cancel()
        if (dismiss) {
            closing = true
            settle = scope.launch {
                animate(0f, 1f, animationSpec = tween(290, easing = FastOutSlowInEasing)) { progress, _ ->
                    returnProgress = progress
                }
                onClose()
            }
        } else {
            settle = scope.launch {
                animate(drag, 0f, animationSpec = tween(190, easing = FastOutSlowInEasing)) { distance, _ ->
                    drag = distance
                }
                returnBitmap = null
                startBounds = null
            }
        }
    }

    LaunchedEffect(pager.settledPage) {
        photos.getOrNull(pager.settledPage)?.takeUnless { it.id == selected.id }?.let(onSelect)
    }

    MaterialTheme(colorScheme = if (darkTheme) darkViewerColors else lightViewerColors) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) {}.onGloballyPositioned {
            viewerOrigin = it.boundsInRoot().topLeft
        }) {
            Surface(
                color = MaterialTheme.colorScheme.background,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    alpha = (1f - (drag / dragRange).coerceIn(0f, 1f) * 0.62f) * (1f - returnProgress)
                },
            ) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onClose, enabled = interactionEnabled) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                        }
                        Column(Modifier.weight(1f).padding(start = 4.dp)) {
                            Text(
                                captureDate(photo, FormatStyle.MEDIUM) ?: photoTitle(photo),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                stringResource(R.string.viewer_position, pager.currentPage + 1, photos.size),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }

                    HorizontalPager(
                        state = pager, key = { photos[it].id }, userScrollEnabled = navigationEnabled && !zoom.isZoomed && !closing,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) { index ->
                        val shown = photos[index]
                        val current = shown.id == photo.id
                        Box(
                            Modifier.fillMaxSize().viewerVerticalSwipe(
                                enabled = navigationEnabled && current && !zoom.isZoomed && !pager.isScrollInProgress &&
                                    !infoOpen && trashCandidate == null,
                                onInfo = { infoOpen = true },
                                onPull = { if (!shown.isVideo && photo.id == selected.id) pull(it) },
                                onRelease = { finishPull(it) },
                            ).padding(horizontal = 12.dp)
                                .onGloballyPositioned { if (current) viewport = it.boundsInRoot() }
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (shown.isVideo) {
                                VideoViewer(
                                    library, previews, shown,
                                    current = index == pager.settledPage,
                                    allowPlayback = !pager.isScrollInProgress && !infoOpen &&
                                        trashCandidate == null && navigationEnabled,
                                )
                            } else {
                                Box(Modifier.fillMaxSize().graphicsLayer {
                                    alpha = if (current && drag > 0f && returnBitmap != null) 0f else 1f
                                }) {
                                    Preview(previews, library, shown, PreviewSize.Detail, zoom = zoom.takeIf { current })
                                }
                            }
                        }
                    }

                    Filmstrip(photos, photo, library, previews, interactionEnabled) { index ->
                        scope.launch { pager.animateScrollToPage(index) }
                    }
                    if (state.busy == Action.Export || state.busy == Action.Trash) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (state.exported) {
                        Text(
                            stringResource(R.string.export_done), color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    state.feedback?.let {
                        Box(Modifier.padding(horizontal = 16.dp)) { FeedbackCard(it) }
                    }
                    Row(
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val actionsEnabled = interactionEnabled && state.busy == null && !pager.isScrollInProgress
                        ViewerAction(
                            icon = rememberVectorPainter(Icons.Outlined.Info),
                            label = stringResource(R.string.viewer_info),
                            enabled = actionsEnabled,
                            onClick = { infoOpen = true },
                        )
                        when {
                            state.busy == Action.Export -> ViewerAction(
                                icon = rememberVectorPainter(Icons.Filled.Close),
                                label = stringResource(R.string.cancel_export),
                                enabled = true,
                                onClick = onCancelExport,
                            )
                            !photo.isVideo -> ViewerAction(
                                icon = painterResource(R.drawable.ic_download),
                                label = stringResource(R.string.export),
                                enabled = actionsEnabled,
                                onClick = { onExport(photo) },
                            )
                        }
                        if (state.busy != Action.Export && canMoveToTrash(photo)) {
                            ViewerAction(
                                icon = rememberVectorPainter(Icons.Outlined.Delete),
                                label = stringResource(R.string.trash_action),
                                enabled = actionsEnabled,
                                onClick = { trashCandidate = photo },
                            )
                        }
                    }
                }
            }

            if (drag > 0f) {
                val bitmap = returnBitmap
                val origin = startBounds
                if (bitmap != null && origin != null) {
                    val pullFraction = (drag / dragRange).coerceIn(0f, 1f)
                    val pulled = origin.scaled(1f - pullFraction * 0.34f).translate(Offset(0f, drag * 0.72f))
                    val target = returnTarget?.takeIf { it.width > 0f && it.height > 0f }
                        ?: pulled.scaled(0.35f)
                    val bounds = pulled.interpolate(target, returnProgress).translate(-viewerOrigin)
                    Image(
                        remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = null,
                        modifier = Modifier.offset { IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()) }
                            .requiredSize(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
                            .clip(RoundedCornerShape(4.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
        }

        if (infoOpen) PhotoInfoSheet(photo, darkTheme) { infoOpen = false }
        trashCandidate?.let { candidate ->
            AlertDialog(
                onDismissRequest = { trashCandidate = null },
                icon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                title = { Text(stringResource(R.string.trash_action)) },
                text = {
                    val message = if (state.screen == Screen.Demo) R.string.trash_confirm_demo else R.string.trash_confirm_cloud
                    Text(stringResource(message, photoTitle(candidate)))
                },
                dismissButton = {
                    TextButton(onClick = { trashCandidate = null }) { Text(stringResource(R.string.cancel)) }
                },
                confirmButton = {
                    TextButton(onClick = {
                        trashCandidate = null
                        onMoveToTrash(candidate)
                    }) { Text(stringResource(R.string.trash_confirm)) }
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ViewerAction(icon: Painter, label: String, enabled: Boolean, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
        enableUserInput = enabled,
    ) {
        IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(24.dp))
        }
    }
}

private fun Rect.fit(bitmap: Bitmap): Rect {
    val scale = minOf(width / bitmap.width, height / bitmap.height)
    return Rect(center - Offset(bitmap.width * scale / 2f, bitmap.height * scale / 2f),
        Size(bitmap.width * scale, bitmap.height * scale))
}

private fun Rect.scaled(scale: Float): Rect =
    Rect(center - Offset(width * scale / 2f, height * scale / 2f), Size(width * scale, height * scale))

private fun Rect.interpolate(to: Rect, fraction: Float): Rect =
    Rect(topLeft + (to.topLeft - topLeft) * fraction, bottomRight + (to.bottomRight - bottomRight) * fraction)

@Composable
private fun Modifier.viewerVerticalSwipe(
    enabled: Boolean,
    onInfo: () -> Unit,
    onPull: (Float) -> Unit,
    onRelease: (Boolean) -> Unit,
): Modifier {
    val latestInfo by rememberUpdatedState(onInfo)
    val latestPull by rememberUpdatedState(onPull)
    val latestRelease by rememberUpdatedState(onRelease)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        var travel = 0f
        detectVerticalDragGestures(
            onDragStart = { travel = 0f },
            onDragEnd = {
                if (travel < -44.dp.toPx()) latestInfo()
                latestRelease(travel >= 84.dp.toPx())
            },
            onDragCancel = { latestRelease(false) },
        ) { _, delta ->
            travel += delta
            latestPull(travel)
        }
    }
}

@Composable
private fun Filmstrip(
    photos: List<Photo>,
    current: Photo,
    library: PhotoLibrary,
    previews: PreviewCache,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    val currentIndex = photos.indexOfFirst { it.id == current.id }.coerceAtLeast(0)
    val strip = rememberLazyListState(initialFirstVisibleItemIndex = (currentIndex - 3).coerceAtLeast(0))
    LaunchedEffect(currentIndex) {
        if (strip.layoutInfo.visibleItemsInfo.none { it.index == currentIndex }) {
            strip.animateScrollToItem((currentIndex - 2).coerceAtLeast(0))
        }
    }
    LazyRow(
        state = strip, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
            val highlighted = photo.id == current.id
            val shape = RoundedCornerShape(7.dp)
            val label = stringResource(R.string.viewer_select, photoTitle(photo), index + 1)
            Box(
                Modifier.size(48.dp, 44.dp).clip(shape).background(MaterialTheme.colorScheme.surface)
                    .border(2.dp, if (highlighted) MaterialTheme.colorScheme.primary else Color.Transparent, shape)
                    .clickable(enabled = enabled, role = Role.Button) { onSelect(index) }
                    .semantics { contentDescription = label; selected = highlighted }
                    .padding(3.dp).clip(RoundedCornerShape(4.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Preview(previews, library, photo, PreviewSize.Thumbnail, description = false)
                if (photo.isVideo) VideoBadge(Modifier.align(Alignment.BottomEnd), compact = true)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhotoInfoSheet(photo: Photo, darkTheme: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val metadata = photo.metadata
    val date = captureDate(photo, FormatStyle.LONG)
    val format = photo.mimeType.takeUnless { it == "application/octet-stream" }
        ?.substringAfter('/')?.uppercase(Locale.ROOT)
    val width = metadata.width
    val height = metadata.height
    val dimensions = if (width != null && height != null) {
        stringResource(R.string.viewer_dimensions_value, width, height)
    } else null

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        scrimColor = Color.Black.copy(alpha = 0.32f),
    ) {
        val view = LocalView.current
        LaunchedEffect(view, darkTheme) {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
            val bars = WindowCompat.getInsetsController(window, view)
            bars.isAppearanceLightStatusBars = !darkTheme
            bars.isAppearanceLightNavigationBars = !darkTheme
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.viewer_info), style = MaterialTheme.typography.headlineSmall)
            Text(photoTitle(photo), style = MaterialTheme.typography.titleMedium)
            if (date != null) Text(date, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    InfoRow(stringResource(R.string.viewer_kind), stringResource(if (photo.isVideo) R.string.video else R.string.viewer_photo))
                    format?.let { InfoRow(stringResource(R.string.viewer_format), it) }
                    dimensions?.let { InfoRow(stringResource(R.string.viewer_dimensions), it) }
                    metadata.bytes?.let { InfoRow(stringResource(R.string.viewer_size), Formatter.formatFileSize(context, it)) }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun photoTitle(photo: Photo) = photo.filename ?: stringResource(R.string.unnamed_photo)

@Composable
private fun captureDate(photo: Photo, style: FormatStyle): String? {
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(style, locale) {
        DateTimeFormatter.ofLocalizedDateTime(style, FormatStyle.SHORT).withLocale(locale)
    }
    return photo.metadata.capturedAt?.let { formatter.format(it.atZone(ZoneId.systemDefault())) }
}
