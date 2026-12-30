package com.gphoto

import android.text.format.DateFormat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.scrollable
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
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PreviewSize
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class GalleryZoom(val tileWidth: Int, val title: Int, val datePattern: String? = null) {
    Large(116, R.string.library_large_tiles),
    Standard(72, R.string.library_standard_tiles),
    Months(30, R.string.library_month_grid, "yMMM"),
    Years(27, R.string.library_year_grid, "y");

    val isOverview get() = datePattern != null
}

private const val PERIOD_KEY_PREFIX = "period:"
private const val PHOTO_KEY_PREFIX = "photo:"
private const val GALLERY_FOOTER_KEY = "gallery-footer"
internal val Photo.galleryKey get() = PHOTO_KEY_PREFIX + id

internal fun Photo.galleryAspectRatio(): Float {
    val width = metadata.width?.takeIf { it > 0 } ?: return 1f
    val height = metadata.height?.takeIf { it > 0 } ?: return 1f
    return (width.toFloat() / height).coerceIn(0.2f, 5f)
}

internal fun Photo.galleryThumbnail(tileWidth: Int, keepAspect: Boolean): ThumbnailSize {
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
        .take(minOf(columns * 3, 36))
        .map { ThumbnailRequest(it, it.galleryThumbnail(tileWidth, originalAspect)) }
        .toList()
    val previous = (first.coerceAtMost(entries.size) - 1) downTo 0
    val next = (last + 1).coerceAtLeast(0) until entries.size
    val ahead = requests(if (backwards) previous else next)
    return ahead.ifEmpty { requests(if (backwards) next else previous) }
}

internal sealed interface GalleryEntry {
    val key: String

    data class Media(val photo: Photo, val monthLabel: String? = null) : GalleryEntry {
        override val key = photo.galleryKey
    }

    data class Period(val year: Int, val firstPhotoId: String, val label: String) : GalleryEntry {
        override val key = PERIOD_KEY_PREFIX + year
    }
}

internal fun Photo.captureYear(zone: ZoneId): Int? =
    metadata.capturedAt?.atZone(zone)?.year?.takeIf { it in 1..9999 }

internal fun List<Photo>.inGalleryOrder(): List<Photo> {
    val displayOrder = asReversed()
    var previousDate = Instant.MIN
    val datesInOrder = displayOrder.all { photo ->
        val date = photo.metadata.capturedAt ?: return@all true
        val inOrder = date >= previousDate
        previousDate = date
        inOrder
    }
    if (datesInOrder) return displayOrder

    // Keep undated objects in their existing slots while sorting dated objects across pages.
    val dated = displayOrder.filter { it.metadata.capturedAt != null }
        .sortedBy { it.metadata.capturedAt }.iterator()
    return displayOrder.map { photo -> if (photo.metadata.capturedAt == null) photo else dated.next() }
}

/** The viewer pages through photos with current links. Stop at the first saved one instead of skipping it. */
internal fun List<Photo>.confirmedAround(photoId: String): List<Photo> {
    if (none { it.awaitingCloud }) return this
    val index = indexOfFirst { it.id == photoId }
    if (index < 0) return emptyList()
    val start = subList(0, index).indexOfLast { it.awaitingCloud } + 1
    val end = subList(index, size).indexOfFirst { it.awaitingCloud }.let { if (it < 0) size else index + it }
    return subList(start, end)
}

/** Scoped to one filtered, ordered snapshot and its date formatting settings. */
internal class GalleryProjection(val photos: List<Photo>, locale: Locale, zone: ZoneId) {
    private val standard by lazy { galleryEntries(photos, GalleryZoom.Standard, locale, zone) }
    private val months by lazy { galleryEntries(photos, GalleryZoom.Months, locale, zone) }
    private val years by lazy { galleryEntries(photos, GalleryZoom.Years, locale, zone) }

    fun entries(zoom: GalleryZoom) = when (zoom) {
        GalleryZoom.Years -> years
        GalleryZoom.Months -> months
        else -> standard
    }
}

/** Estimate the target rows and visit the anchor row first, then its neighbours. */
internal fun switchWindow(
    photos: List<Photo>, anchorKey: Any?, atNewest: Boolean, anchorY: Int,
    columns: Int, rowHeight: Int, viewportHeight: Int,
): List<Photo> {
    if (photos.isEmpty() || viewportHeight <= 0) return emptyList()
    val rows = viewportHeight / rowHeight + 2
    val count = minOf(photos.size, columns * rows)
    if (atNewest) return photos.subList(photos.size - count, photos.size).asReversed()
    val anchor = photos.indexOfFirst { it.galleryKey == anchorKey }
    if (anchor < 0) return emptyList()
    val row = anchor - anchor % columns
    val above = (anchorY / rowHeight + 1).coerceIn(0, rows - 1)
    val start = (row - above * columns).coerceIn(0, photos.size - count)
    val end = start + count
    return buildList(count) {
        add(photos[anchor])
        fun appendRow(first: Int) {
            for (i in maxOf(start, first) until minOf(first + columns, end)) {
                if (i != anchor) add(photos[i])
            }
        }
        appendRow(row)
        for (distance in 1..rows) {
            appendRow(row + distance * columns)
            appendRow(row - distance * columns)
        }
    }
}

internal fun galleryEntries(
    photos: List<Photo>, zoom: GalleryZoom, locale: Locale, zone: ZoneId = ZoneId.systemDefault(),
): List<GalleryEntry> {
    val pattern = zoom.datePattern ?: return photos.map(GalleryEntry::Media)
    val formatter = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, pattern), locale)
    val groupByYear = zoom == GalleryZoom.Years
    return buildList {
        var previousPeriod: Int? = null
        photos.forEach { photo ->
            val date = photo.metadata.capturedAt?.atZone(zone)
            var monthLabel: String? = null
            if (date != null) {
                val period = if (groupByYear) date.year else date.year * 12 + date.monthValue
                if (period != previousPeriod) {
                    val label = formatter.format(date)
                    if (groupByYear) add(GalleryEntry.Period(date.year, photo.id, label)) else monthLabel = label
                }
                previousPeriod = period
            }
            add(GalleryEntry.Media(photo, monthLabel))
        }
    }
}

internal fun List<LazyGridItemInfo>.galleryAnchor(focus: Offset): LazyGridItemInfo? {
    val photos = filter {
        val key = it.key as? String
        key != null && key.startsWith(PHOTO_KEY_PREFIX)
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

// Several pages can fit in a single year viewport. A new cursor alone must not
// trigger another fetch once the grid is scrollable. Dragging and flinging both count as movement.
private class YearPaging : NestedScrollConnection {
    var allowOlder by mutableStateOf(true)

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available.y > 0f) allowOlder = true
        return Offset.Zero
    }
}

@Composable
internal fun Gallery(
    state: PhotoState, model: PhotoViewModel, gridState: LazyGridState, zoom: GalleryZoom,
    entries: List<GalleryEntry>, originalAspect: Boolean,
    onTileBounds: (Rect) -> Unit,
    onZoom: suspend (GalleryZoom, Offset, Offset) -> Unit,
    onOpenPeriod: (String) -> Unit,
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val latestState by rememberUpdatedState(state)
    val latestEntries by rememberUpdatedState(entries)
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
            scope.launch {
                onZoom(target, current.origin, current.focus)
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
    val years = zoom == GalleryZoom.Years && state.search == null
    val paging = remember(gridState, zoom, state.dateTarget) { YearPaging() }
    if (years && !state.newestPending && state.dateTarget == null && state.feedback == null) {
        SideEffect {
            val layout = gridState.layoutInfo
            // A year heading stays at the start of its section when older photos arrive.
            // Anchor its first visible photo instead, before Compose measures the new rows.
            if (layout.totalItemsCount > entries.size) return@SideEffect
            val visible = layout.visibleItemsInfo
            if ((visible.firstOrNull()?.key as? String)?.startsWith(PERIOD_KEY_PREFIX) != true) return@SideEffect
            val anchor = visible.galleryAnchor(Offset.Unspecified) ?: return@SideEffect
            val index = entries.indexOfFirst { it.key == anchor.key }
            if (index <= anchor.index) return@SideEffect
            if (!gridState.canScrollBackward && !gridState.canScrollForward) {
                // The first page to overflow a short grid must keep the newest photos visible.
                gridState.requestScrollToItem(entries.size)
            } else {
                gridState.requestScrollToItem(index, -anchor.offset.y)
            }
        }
    }
    val fill = state.fillingStartup && state.busy == null && state.feedback == null &&
        state.selected == null && state.marked.isEmpty() && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(model, state.page, fill) {
        if (fill) model.extendStartup(state.page)
    }
    LaunchedEffect(gridState, model, lifecycle.isAtLeast(Lifecycle.State.RESUMED)) {
        if (!lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        snapshotFlow {
            val current = latestState
            if (!current.canConfirm) return@snapshotFlow emptyList()
            val visible = gridState.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                (latestEntries.getOrNull(item.index - current.gridLeadingItems) as? GalleryEntry.Media)
                    ?.takeIf { it.key == item.key }?.photo
            }
            val middle = visible.size / 2
            (visible.drop(middle) + visible.take(middle).asReversed())
                .filter { it.awaitingCloud && it.id !in current.unresolved }
        }.conflate().collect { if (it.isNotEmpty()) model.confirmVisible(it) }
    }
    LaunchedEffect(gridState, model, paging) {
        snapshotFlow {
            val current = latestState
            val layout = gridState.layoutInfo
            val visible = layout.visibleItemsInfo
            val prefetchDistance = (visible.size / 3).coerceIn(3, model.library.pageSize)
            // Stay ahead of a fling. The next pages are only photo records, not images.
            val olderDistance = (visible.size * 2).coerceIn(prefetchDistance, model.library.pageSize * 2)
            if (visible.isEmpty() || current.fillingStartup || !current.canAutoLoad || current.busy != null || current.feedback != null ||
                current.selected != null || current.marked.isNotEmpty() || current.dateTarget != null ||
                current.newestPending || layout.totalItemsCount != latestEntries.size + current.gridLeadingItems + 1
            ) return@snapshotFlow null

            val first = visible.first().index
            val last = visible.last().index
            val nearEnd = last >= (layout.totalItemsCount - prefetchDistance).coerceAtLeast(0)
            if (current.search != null) {
                current.visiblePage.nextCursor?.takeIf { nearEnd }?.let { false to it }
            } else {
                val older = current.page.nextCursor?.takeIf {
                    first <= current.gridLeadingItems + olderDistance &&
                        (!years || paging.allowOlder || (!gridState.canScrollForward && !gridState.canScrollBackward))
                }
                val newer = current.pageStart.takeIf { current.hasNewerPhotos && nearEnd }
                when {
                    newer != null && (older == null || gridState.lastScrolledForward) -> true to newer
                    older != null -> false to older
                    else -> null
                }
            }
        }.filterNotNull().collect { (newer, cursor) ->
            if (newer) model.loadNewer(cursor) else {
                if (years) paging.allowOlder = false
                model.loadNearEnd(cursor)
            }
        }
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
        LaunchedEffect(gridState, model, source, columns, tileWidth, originalAspect) {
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
                if (requests.isNotEmpty()) model.previews.preheat(source, requests)
            }
        }
        Box(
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
        ) {
            LazyVerticalGrid(
                modifier = if (years) Modifier.fillMaxSize().nestedScroll(paging) else Modifier.fillMaxSize(),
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
                            } else if (feedback.action == Action.Prefetch) {
                                TextButton(onClick = model::retryGallery) { Text(stringResource(R.string.retry)) }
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
                            is GalleryEntry.Media -> "media"
                        }
                    },
                ) { entry ->
                    when (entry) {
                        is GalleryEntry.Period -> GalleryDateLabel(entry.label, state.canBrowse && state.marked.isEmpty()) {
                            onOpenPeriod(entry.firstPhotoId)
                        }
                        is GalleryEntry.Media -> GalleryTile(
                            entry.photo, state, model, zoom, originalAspect,
                            thumbnail = entry.photo.galleryThumbnail(tileWidth, originalAspect),
                            loadPreview = state.selected == null &&
                                lifecycle.isAtLeast(Lifecycle.State.RESUMED) && entry.key in visibleKeys.value,
                            returnBounds = onTileBounds.takeIf { entry.key == selectedKey },
                        )
                    }
                }
                item(key = GALLERY_FOOTER_KEY, span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        when {
                            state.cachedGallery && state.feedback == null -> Unit
                            state.busy in setOf(Action.DateJump, Action.Search, Action.Prefetch) -> Unit
                            state.busy != null -> Text(stringResource(state.busy.title))
                            state.feedback?.reason in setOf(FailureReason.ApprovalRequired, FailureReason.WebAccess) -> Unit
                            state.feedback != null -> TextButton(onClick = model::retryGallery) { Text(stringResource(R.string.retry)) }
                            state.search != null && state.visiblePage.nextCursor != null -> OutlinedButton(onClick = model::nextPage) {
                                Text(stringResource(R.string.load_more))
                            }
                            entries.isEmpty() && state.search?.query != null -> Text(stringResource(R.string.library_no_search_matches))
                            state.search != null -> Unit
                            entries.isEmpty() -> Text(stringResource(R.string.empty))
                        }
                    }
                }
            }
            if (zoom == GalleryZoom.Months) {
                MonthLabels(gridState, entries, state.gridLeadingItems, state.canBrowse && state.marked.isEmpty(), onOpenPeriod)
            }
        }
        if (state.search == null && state.selected == null && state.marked.isEmpty() &&
            !state.newestPending && entries.isNotEmpty() && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            OlderPhotosStatus(
                gridState, state, fill, model::retryGallery,
                Modifier.align(Alignment.TopCenter).padding(top = 6.dp),
            )
        }
    }
}

// Keep the indicator outside the lazy grid so its appearance never moves the photo anchor.
@Composable
private fun OlderPhotosStatus(
    grid: LazyGridState, state: PhotoState, filling: Boolean, retry: () -> Unit, modifier: Modifier,
) {
    val atTop = !grid.canScrollBackward && (grid.canScrollForward || grid.lastScrolledBackward)
    val feedback = state.feedback
    if (feedback != null) {
        // Stable photo keys can leave the error row just above the viewport.
        val errorJustAbove by remember(grid) { derivedStateOf { grid.firstVisibleItemIndex == 1 } }
        if (feedback.action == Action.Prefetch && feedback.reason != FailureReason.ApprovalRequired &&
            feedback.reason != FailureReason.WebAccess && errorJustAbove
        ) {
            FilledTonalButton(onClick = retry, modifier = modifier) { Text(stringResource(R.string.retry)) }
        }
        return
    }
    if (!atTop || state.cachedGallery) return
    val loading = state.busy == Action.Prefetch || filling
    if (!loading && (state.busy != null || state.page.nextCursor != null)) return

    var visible by remember(loading) { mutableStateOf(false) }
    var showText by remember(loading) { mutableStateOf(false) }
    LaunchedEffect(loading) {
        delay(150)
        visible = true
        if (loading) {
            delay(850)
            showText = true
        } else {
            delay(2000)
            visible = false
        }
    }
    if (!visible) return
    Row(
        modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f), RoundedCornerShape(24.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (loading) {
            val label = stringResource(R.string.library_loading_older)
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp).semantics { if (!showText) contentDescription = label },
                strokeWidth = 2.dp,
            )
        }
        if (showText || !loading) {
            Text(
                stringResource(if (loading) R.string.library_loading_older else R.string.library_oldest),
                color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun MonthLabels(
    gridState: LazyGridState, entries: List<GalleryEntry>, leadingItems: Int, enabled: Boolean,
    onOpenPeriod: (String) -> Unit,
) {
    val visibleRows by remember(gridState, entries, leadingItems) {
        derivedStateOf {
            gridState.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                val entry = entries.getOrNull(item.index - leadingItems) as? GalleryEntry.Media
                if (entry?.monthLabel != null && item.key == entry.key) item.row to entry else null
            }.groupBy({ it.first }, { it.second }).values.toList()
        }
    }
    for (row in visibleRows) {
        key(row.first().key) {
            FlowRow(
                Modifier.offset {
                    val layout = gridState.layoutInfo
                    val item = layout.visibleItemsInfo.firstOrNull { it.key == row.first().key }
                    IntOffset(0, (item?.offset?.y ?: -layout.viewportSize.height) + layout.beforeContentPadding)
                }.padding(start = 8.dp, top = 3.dp, end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (entry in row) {
                    val shape = RoundedCornerShape(6.dp)
                    Surface(
                        modifier = Modifier.scrollable(gridState, Orientation.Vertical, reverseDirection = true)
                            .clip(shape).clickable(enabled = enabled) { onOpenPeriod(entry.photo.id) },
                        shape = shape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            requireNotNull(entry.monthLabel),
                            Modifier.semantics { heading() }.padding(horizontal = 8.dp, vertical = 3.dp),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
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
                enabled = state.canBrowse && state.selected == null && !photo.awaitingCloud,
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
            animateAppearance = false, retryVisible = true, localOnly = photo.awaitingCloud,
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
