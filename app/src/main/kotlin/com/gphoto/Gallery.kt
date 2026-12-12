package com.gphoto

import android.text.format.DateFormat
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PreviewSize
import java.text.NumberFormat
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class GalleryZoom(val tileWidth: Int, val title: Int, val datePattern: String? = null) {
    Large(116, R.string.library_large_tiles),
    Standard(72, R.string.library_standard_tiles),
    Months(34, R.string.library_month_grid, "yMMM"),
    Years(144, R.string.library_year_grid);

    val isOverview get() = datePattern != null
}

private const val PHOTO_KEY_PREFIX = "photo:"
private const val YEAR_KEY_PREFIX = "year:"
private const val GALLERY_FOOTER_KEY = "gallery-footer"
internal val Photo.galleryKey get() = PHOTO_KEY_PREFIX + id

internal fun Photo.galleryAspectRatio(): Float {
    val width = metadata.width?.takeIf { it > 0 } ?: return 1f
    val height = metadata.height?.takeIf { it > 0 } ?: return 1f
    return (width.toFloat() / height).coerceIn(0.2f, 5f)
}

private fun Photo.galleryThumbnail(tileWidth: Int, keepAspect: Boolean): ThumbnailSize {
    val aspect = galleryAspectRatio()
    val factor = if (keepAspect) maxOf(1f, 1f / aspect) else maxOf(aspect, 1f / aspect)
    return ThumbnailSize.forEdge((tileWidth * factor).roundToInt())
}

internal fun galleryLookahead(
    entries: List<GalleryEntry>, first: Int, last: Int, columns: Int, backwards: Boolean,
    tileWidth: Int, originalAspect: Boolean,
): List<ThumbnailRequest> {
    fun requests(indices: IntProgression) = indices.asSequence()
        .mapNotNull { (entries[it] as? GalleryEntry.Media)?.photo }
        .filterNot(Photo::isVideo)
        .take(minOf(columns * 2, 12))
        .map { ThumbnailRequest(it, it.galleryThumbnail(tileWidth, originalAspect)) }
        .toList()
    if (backwards) {
        val previous = requests((first.coerceAtMost(entries.size) - 1) downTo 0)
        if (previous.isNotEmpty()) return previous
    }
    return requests((last + 1).coerceAtLeast(0) until entries.size)
}

internal sealed interface GalleryEntry {
    val key: String

    data class Media(val photo: Photo) : GalleryEntry {
        override val key = photo.galleryKey
    }

    data class Period(val firstPhotoId: String, val label: String) : GalleryEntry {
        override val key = "period:$firstPhotoId"
    }

    data class Year(val value: Int) : GalleryEntry {
        override val key = "$YEAR_KEY_PREFIX$value"
    }
}

internal fun Photo.captureYear(zone: ZoneId): Int? =
    metadata.capturedAt?.atZone(zone)?.year?.takeIf { it in 1..9999 }

internal fun knownYearEntries(photos: List<Photo>, zone: ZoneId): List<GalleryEntry.Year> =
    photos.asSequence().mapNotNull { it.captureYear(zone) }.distinct().map(GalleryEntry::Year).toList()

internal fun galleryEntries(photos: List<Photo>, zoom: GalleryZoom, locale: Locale): List<GalleryEntry> {
    val pattern = zoom.datePattern ?: return photos.map(GalleryEntry::Media)
    val formatter = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, pattern), locale)
    val zone = ZoneId.systemDefault()
    return buildList {
        var previousPeriod: YearMonth? = null
        photos.forEach { photo ->
            val period = photo.metadata.capturedAt?.atZone(zone)?.let(YearMonth::from)
            if (period != null) {
                if (period != previousPeriod) add(GalleryEntry.Period(photo.id, formatter.format(period)))
                previousPeriod = period
            }
            add(GalleryEntry.Media(photo))
        }
    }
}

internal fun List<LazyGridItemInfo>.galleryAnchor(focus: Offset): LazyGridItemInfo? {
    val photos = filter {
        val key = it.key as? String
        key != null && (key.startsWith(PHOTO_KEY_PREFIX) || key.startsWith(YEAR_KEY_PREFIX))
    }
    if (focus == Offset.Unspecified) return photos.firstOrNull()
    return photos.minByOrNull { item ->
        val bounds = Rect(
            item.offset.x.toFloat(), item.offset.y.toFloat(),
            (item.offset.x + item.size.width).toFloat(), (item.offset.y + item.size.height).toFloat(),
        )
        val nearest = Offset(focus.x.coerceIn(bounds.left, bounds.right), focus.y.coerceIn(bounds.top, bounds.bottom))
        (focus - nearest).getDistanceSquared()
    }
}

private data class GalleryTransform(
    val scale: Float = 1f,
    val origin: Offset = Offset.Zero,
    val focus: Offset = origin,
)
private val IdleGalleryTransform = GalleryTransform()

private fun DrawScope.drawGridFrame(layer: GraphicsLayer, transform: GalleryTransform) {
    val pan = transform.focus - transform.origin
    withTransform({
        translate(pan.x, pan.y)
        scale(transform.scale, transform.scale, transform.origin)
    }) { drawLayer(layer) }
}

private fun Modifier.galleryPinch(
    onTransform: (GalleryTransform) -> Unit,
    onEnd: (GalleryTransform, Boolean) -> Unit,
): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var transform: GalleryTransform? = null
        var pinching = false
        var scale = 1f
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val hasTwoFingers = event.changes.count { it.pressed } > 1
                if (hasTwoFingers && !pinching) {
                    val fingers = event.changes.filter { it.pressed }
                    val focus = fingers.fold(Offset.Zero) { sum, finger -> sum + finger.position } / fingers.size.toFloat()
                    val initial = GalleryTransform(origin = focus)
                    transform = initial
                    pinching = true
                    onTransform(initial)
                } else if (hasTwoFingers && transform != null) {
                    val focus = event.calculateCentroid()
                    if (focus != Offset.Unspecified) {
                        scale *= event.calculateZoom()
                        transform = transform.copy(
                            scale = scale.coerceIn(0.72f, 1.42f),
                            focus = focus,
                        )
                        onTransform(transform)
                    }
                } else if (!hasTwoFingers && transform != null) {
                    onEnd(transform, true)
                    transform = null
                }
                if (pinching) event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        } finally {
            transform?.let { onEnd(it, false) }
        }
    }
}

@Composable
internal fun Gallery(
    state: PhotoState, model: PhotoViewModel, gridState: LazyGridState, zoom: GalleryZoom,
    entries: List<GalleryEntry>, originalAspect: Boolean,
    onTileBounds: (Rect) -> Unit,
    onZoom: (GalleryZoom, Offset, Offset) -> Unit,
    onOpenPeriod: (String) -> Unit,
    onOpenYear: (Int) -> Unit,
    onRetryYears: () -> Unit,
) {
    val latestState by rememberUpdatedState(state)
    val latestEntries by rememberUpdatedState(entries)
    val years = zoom == GalleryZoom.Years
    val latestYears by rememberUpdatedState(years)
    val visibleKeys = remember(gridState) {
        derivedStateOf { gridState.layoutInfo.visibleItemsInfo.mapTo(HashSet()) { it.key } }
    }
    val scope = rememberCoroutineScope()
    val frame = rememberGraphicsLayer()
    var transform by remember { mutableStateOf(IdleGalleryTransform) }
    var outgoing by remember { mutableStateOf<GalleryTransform?>(null) }
    var blend by remember { mutableFloatStateOf(0f) }
    var settle by remember { mutableStateOf<Job?>(null) }
    val onTransform by rememberUpdatedState<(GalleryTransform) -> Unit> { current ->
        settle?.cancel()
        settle = null
        outgoing = null
        transform = current
    }
    val onEnd by rememberUpdatedState<(GalleryTransform, Boolean) -> Unit> { current, finished ->
        val step = when {
            current.scale >= 1.18f -> -1
            current.scale <= 1f / 1.18f -> 1
            else -> 0
        }
        val target = GalleryZoom.entries.getOrNull(zoom.ordinal + step).takeIf { state.search == null }
        settle = if (finished && target != null && target != zoom) {
            // Keep the frame under the fingers visible while the grid lays out the new columns.
            blend = 0f
            outgoing = current
            transform = IdleGalleryTransform
            onZoom(target, current.origin, current.focus)
            scope.launch {
                withFrameNanos { }
                animate(0f, 1f, animationSpec = tween(220, easing = FastOutSlowInEasing)) { value, _ -> blend = value }
                outgoing = null
            }
        } else {
            scope.launch {
                animate(0f, 1f, animationSpec = tween(180, easing = FastOutSlowInEasing)) { progress, _ ->
                    transform = current.copy(
                        scale = current.scale + (1f - current.scale) * progress,
                        focus = current.focus + (current.origin - current.focus) * progress,
                    )
                }
                transform = IdleGalleryTransform
            }
        }
    }
    LaunchedEffect(gridState, model) {
        snapshotFlow {
            val current = latestState
            val layout = gridState.layoutInfo
            val visibleEnd = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
            current.visiblePage.nextCursor?.takeIf {
                !latestYears && current.canAutoLoad && current.busy == null && current.feedback == null && current.selected == null &&
                    current.marked.isEmpty() && current.dateTarget == null &&
                    layout.totalItemsCount == latestEntries.size + current.gridLeadingItems + 1 &&
                    visibleEnd >= (layout.totalItemsCount - 3).coerceAtLeast(0)
            }
        }.filterNotNull().collect(model::loadNearEnd)
    }
    LaunchedEffect(gridState, model) {
        snapshotFlow {
            val current = latestState
            if (latestYears || current.screen != Screen.Cloud || current.cachedGallery || current.search != null ||
                current.selected != null || current.marked.isNotEmpty() ||
                current.busy != null && current.busy != Action.Prefetch
            ) {
                emptyList()
            } else {
                gridState.layoutInfo.visibleItemsInfo.mapNotNull {
                    (it.key as? String)?.takeIf { key -> key.startsWith(PHOTO_KEY_PREFIX) }?.removePrefix(PHOTO_KEY_PREFIX)
                }.take(GalleryDiskCache.MAX_SNAPSHOT_PHOTOS)
            }
        }.collectLatest { visible ->
            if (visible.isNotEmpty()) {
                delay(225)
                model.rememberViewport(visible)
            }
        }
    }
    LaunchedEffect(gridState, state.cachedGallery) {
        if (state.cachedGallery && !years) gridState.requestScrollToItem(0)
    }
    val selectedKey = state.selected?.galleryKey
    LaunchedEffect(gridState, selectedKey, entries) {
        if (selectedKey == null || gridState.layoutInfo.visibleItemsInfo.any { it.key == selectedKey }) return@LaunchedEffect
        val index = entries.indexOfFirst { it.key == selectedKey }
        if (index >= 0) {
            gridState.scrollToItem(index + state.gridLeadingItems)
        }
    }
    val gap = if (zoom.isOverview) 1.dp else 3.dp
    val background = MaterialTheme.colorScheme.background
    BoxWithConstraints(
        Modifier.fillMaxSize().clipToBounds()
            .then(if (state.search == null) Modifier.galleryPinch(
                { onTransform(it) }, { current, finished -> onEnd(current, finished) },
            ) else Modifier),
    ) {
        val density = LocalDensity.current
        val gapPixels = with(density) { gap.roundToPx() }
        val available = (constraints.maxWidth - 2 * gapPixels).coerceAtLeast(1)
        val minTile = with(density) { zoom.tileWidth.dp.roundToPx() }.coerceAtLeast(1)
        val columns = ((available + gapPixels) / (minTile + gapPixels)).coerceAtLeast(1)
        val tileWidth = ((available + gapPixels) / columns - gapPixels).coerceAtLeast(1)
        val source = model.library
        LaunchedEffect(gridState, model, source, years, columns, tileWidth, originalAspect) {
            if (years) return@LaunchedEffect
            snapshotFlow {
                val current = latestState
                val layout = gridState.layoutInfo
                val visible = layout.visibleItemsInfo
                if (current.cachedGallery || !current.canBrowse || current.selected != null ||
                    current.marked.isNotEmpty() || visible.isEmpty() ||
                    layout.totalItemsCount != latestEntries.size + current.gridLeadingItems + 1
                ) {
                    emptyList()
                } else {
                    galleryLookahead(
                        latestEntries, visible.first().index - current.gridLeadingItems,
                        visible.last().index - current.gridLeadingItems, columns,
                        gridState.lastScrolledBackward, tileWidth, originalAspect,
                    )
                }
            }.collectLatest { requests ->
                if (requests.isNotEmpty()) {
                    delay(120)
                    model.previews.preheat(source, requests)
                }
            }
        }
        LazyVerticalGrid(
            modifier = Modifier.fillMaxSize().drawWithContent {
                val previous = outgoing
                if (previous != null) {
                    drawContent()
                    frame.alpha = 1f - blend
                    val drift = if (previous.scale > 1f) 0.08f else -0.08f
                    drawGridFrame(frame, previous.copy(scale = previous.scale * (1f + blend * drift)))
                } else if (transform != IdleGalleryTransform) {
                    frame.alpha = 1f
                    frame.record {
                        drawRect(background)
                        this@drawWithContent.drawContent()
                    }
                    drawGridFrame(frame, transform)
                } else {
                    drawContent()
                }
            },
            state = gridState,
            userScrollEnabled = selectedKey == null,
            columns = GridCells.Adaptive(zoom.tileWidth.dp),
            contentPadding = PaddingValues(horizontal = gap, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            state.feedback?.takeIf { state.marked.isEmpty() }?.let { feedback ->
                item(key = "gallery-feedback", span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FeedbackCard(feedback)
                        if (feedback.reason == FailureReason.ApprovalRequired || feedback.reason == FailureReason.WebAccess) {
                            Button(onClick = model::approve, enabled = state.busy == null) {
                                Text(stringResource(R.string.approve))
                            }
                        } else if (years) {
                            TextButton(onClick = model::retryGallery, enabled = state.busy == null) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    }
                }
            }
            if (!years && state.hasPreviousPage) {
                item(key = "gallery-previous", span = { GridItemSpan(maxLineSpan) }) {
                    if (state.marked.isEmpty()) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = model::previousPage, enabled = state.busy == null) {
                                Text(stringResource(R.string.library_previous))
                            }
                        }
                    }
                }
            }
            items(
                entries, key = GalleryEntry::key,
                span = { GridItemSpan(if (it is GalleryEntry.Period) maxLineSpan else 1) },
                contentType = {
                    when (it) {
                        is GalleryEntry.Period -> "period"
                        is GalleryEntry.Year -> "year"
                        is GalleryEntry.Media -> "media"
                    }
                },
            ) { entry ->
                when (entry) {
                    is GalleryEntry.Period -> GalleryDateLabel(entry.label, state.canBrowse && state.marked.isEmpty()) {
                        onOpenPeriod(entry.firstPhotoId)
                    }
                    is GalleryEntry.Year -> YearTile(entry.value, state.canBrowse && state.busy == null) {
                        onOpenYear(entry.value)
                    }
                    is GalleryEntry.Media -> GalleryTile(
                        entry.photo, state, model, zoom, originalAspect,
                        thumbnail = entry.photo.galleryThumbnail(tileWidth, originalAspect),
                        loadPreview = !state.cachedGallery && entry.key in visibleKeys.value,
                        returnBounds = onTileBounds.takeIf { entry.key == selectedKey },
                    )
                }
            }
            if (years) {
                item(key = "year-footer", span = { GridItemSpan(maxLineSpan) }) {
                    YearOverviewStatus(state, entries.isEmpty(), onRetryYears, onApprove = {
                        onRetryYears()
                        model.approve()
                    })
                }
            } else item(key = GALLERY_FOOTER_KEY, span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                    when {
                        state.cachedGallery && state.feedback == null -> Unit
                        state.busy in setOf(Action.DateJump, Action.Search) -> Unit
                        state.busy != null -> Text(stringResource(state.busy.title))
                        state.feedback?.reason in setOf(FailureReason.ApprovalRequired, FailureReason.WebAccess) -> Unit
                        state.feedback != null -> TextButton(onClick = model::retryGallery) { Text(stringResource(R.string.retry)) }
                        state.visiblePage.nextCursor != null -> OutlinedButton(onClick = model::nextPage) {
                            Text(stringResource(R.string.load_more))
                        }
                        entries.isEmpty() && state.search?.query != null -> Text(stringResource(R.string.library_no_search_matches))
                        state.search != null -> Unit
                        entries.isEmpty() -> Text(stringResource(R.string.empty))
                    }
                }
            }
        }
    }
}

@Composable
private fun YearTile(year: Int, enabled: Boolean, onClick: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val label = remember(year, locale) {
        NumberFormat.getIntegerInstance(locale).apply { isGroupingUsed = false }.format(year)
    }
    OutlinedCard(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(4.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 70.dp).padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
private fun YearOverviewStatus(state: PhotoState, empty: Boolean, onRetryYears: () -> Unit, onApprove: () -> Unit) {
    val feedback = state.years.feedback
    when {
        !state.years.loaded -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            LinearProgressIndicator(Modifier.widthIn(max = 160.dp).fillMaxWidth())
        }
        feedback != null && state.feedback == null -> Column(Modifier.fillMaxWidth().padding(12.dp)) {
            FeedbackCard(feedback)
            if (feedback.reason == FailureReason.ApprovalRequired || feedback.reason == FailureReason.WebAccess) {
                TextButton(onClick = onApprove) { Text(stringResource(R.string.approve)) }
            } else {
                TextButton(onClick = onRetryYears) { Text(stringResource(R.string.retry)) }
            }
        }
        empty && state.feedback == null -> Text(
            stringResource(R.string.library_no_years), Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun GalleryDateLabel(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box {
        Surface(
            modifier = Modifier.padding(start = 7.dp, top = 7.dp, bottom = 3.dp)
                .clip(RoundedCornerShape(6.dp)).clickable(enabled = enabled, onClick = onClick),
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Text(
                label,
                Modifier.semantics { heading() }.padding(horizontal = 8.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryTile(
    photo: Photo, state: PhotoState, model: PhotoViewModel, zoom: GalleryZoom,
    originalAspect: Boolean,
    thumbnail: ThumbnailSize,
    loadPreview: Boolean,
    returnBounds: ((Rect) -> Unit)?,
) {
    val radius = when (zoom) {
        GalleryZoom.Large -> 7.dp
        GalleryZoom.Standard -> 3.dp
        GalleryZoom.Months, GalleryZoom.Years -> 0.dp
    }
    val selectionActive = state.marked.isNotEmpty()
    val marked = photo.id in state.marked
    Box(
        Modifier.fillMaxWidth().aspectRatio(if (originalAspect) photo.galleryAspectRatio() else 1f)
            .then(if (returnBounds == null) Modifier else Modifier.onGloballyPositioned { returnBounds(it.boundsInRoot()) }
                .graphicsLayer { alpha = 0f })
            .clip(RoundedCornerShape(radius))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .combinedClickable(
                enabled = state.canBrowse && state.selected == null,
                onClickLabel = stringResource(if (selectionActive) R.string.selection_toggle else R.string.detail),
                onLongClickLabel = stringResource(R.string.selection_toggle),
                onLongClick = { model.toggleMarked(photo) },
                onClick = { if (selectionActive) model.toggleMarked(photo) else model.select(photo) },
            )
            .then(if (selectionActive) Modifier.semantics { selected = marked } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Preview(
            model.previews, model.library, photo, PreviewSize.Thumbnail,
            thumbnail = thumbnail, originalAspect = originalAspect, allowLoad = loadPreview,
        )
        if (photo.isVideo) {
            if (zoom.isOverview) {
                Icon(
                    Icons.Filled.PlayArrow, stringResource(R.string.video),
                    Modifier.align(Alignment.BottomEnd).background(Color.Black.copy(alpha = 0.72f)).size(10.dp),
                    tint = Color.White,
                )
            } else {
                VideoBadge(Modifier.align(Alignment.BottomEnd))
            }
        }
        if (marked) {
            Surface(
                modifier = Modifier.align(Alignment.TopStart)
                    .padding(if (zoom.isOverview) 1.dp else 5.dp).size(if (zoom.isOverview) 14.dp else 24.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.padding(3.dp))
            }
        }
    }
}
