package com.gphoto

import android.text.format.DateFormat
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PreviewSize
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

internal enum class GalleryZoom(val tileWidth: Int, val title: Int, val datePattern: String? = null) {
    Large(116, R.string.library_large_tiles),
    Standard(72, R.string.library_standard_tiles),
    Months(34, R.string.library_month_grid, "yMMM"),
    Years(18, R.string.library_year_grid, "y");

    val isOverview get() = datePattern != null
}

private const val PHOTO_KEY_PREFIX = "photo:"

internal sealed interface GalleryEntry {
    val key: String

    data class Media(val photo: Photo) : GalleryEntry {
        override val key = PHOTO_KEY_PREFIX + photo.id
    }

    data class Period(val firstPhotoId: String, val label: String) : GalleryEntry {
        override val key = "period:$firstPhotoId"
    }
}

internal fun galleryEntries(photos: List<Photo>, zoom: GalleryZoom, locale: Locale): List<GalleryEntry> {
    val pattern = zoom.datePattern ?: return photos.map(GalleryEntry::Media)
    val formatter = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, pattern), locale)
    val zone = ZoneId.systemDefault()
    return buildList {
        var previousPeriod: YearMonth? = null
        photos.forEach { photo ->
            val month = photo.metadata.capturedAt?.atZone(zone)?.let(YearMonth::from)
            val period = if (zoom == GalleryZoom.Years) month?.withMonth(1) else month
            if (period != null) {
                if (period != previousPeriod) add(GalleryEntry.Period(photo.id, formatter.format(period)))
                previousPeriod = period
            }
            add(GalleryEntry.Media(photo))
        }
    }
}

internal fun List<LazyGridItemInfo>.galleryAnchor(focus: Offset): LazyGridItemInfo? {
    val photos = filter { (it.key as? String)?.startsWith(PHOTO_KEY_PREFIX) == true }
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
    onTileBounds: (Rect) -> Unit,
    onZoom: (GalleryZoom, Offset, Offset) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val photos = state.page.photos
    val entries = remember(photos, zoom, locale) { galleryEntries(photos, zoom, locale) }
    val latestState by rememberUpdatedState(state)
    val latestEntries by rememberUpdatedState(entries)
    val scope = rememberCoroutineScope()
    val frame = rememberGraphicsLayer()
    var transform by remember { mutableStateOf(GalleryTransform()) }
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
        val target = GalleryZoom.entries.getOrNull(zoom.ordinal + step)
        settle = if (finished && target != null && target != zoom) {
            // Keep the frame under the fingers visible while the grid lays out the new columns.
            blend = 0f
            outgoing = current
            transform = GalleryTransform()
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
                transform = GalleryTransform()
            }
        }
    }
    LaunchedEffect(gridState, model) {
        snapshotFlow {
            val current = latestState
            val last = latestEntries.lastOrNull()
            val layout = gridState.layoutInfo
            current.page.nextCursor?.takeIf {
                last != null && current.autoFillAllowed && current.busy == null && current.feedback == null &&
                    current.marked.isEmpty() && gridState.firstVisibleItemIndex == 0 &&
                    gridState.firstVisibleItemScrollOffset == 0 && layout.totalItemsCount == latestEntries.size + 1 &&
                    layout.visibleItemsInfo.any { item ->
                        item.key == last.key && item.offset.y + item.size.height <= layout.viewportEndOffset
                    }
            }
        }.filterNotNull().collect(model::fillVisibleGallery)
    }
    val selectedKey = state.selected?.let { PHOTO_KEY_PREFIX + it.id }
    LaunchedEffect(gridState, selectedKey, entries) {
        if (selectedKey == null || gridState.layoutInfo.visibleItemsInfo.any { it.key == selectedKey }) return@LaunchedEffect
        val index = entries.indexOfFirst { it.key == selectedKey }
        if (index >= 0) {
            val feedbackItems = if (state.feedback != null && state.marked.isEmpty()) 1 else 0
            gridState.scrollToItem(index + feedbackItems)
        }
    }
    val gap = if (zoom.isOverview) 1.dp else 3.dp
    val background = MaterialTheme.colorScheme.background
    Box(
        Modifier.fillMaxSize().clipToBounds()
            .galleryPinch({ onTransform(it) }, { current, finished -> onEnd(current, finished) }),
    ) {
        LazyVerticalGrid(
            modifier = Modifier.fillMaxSize().drawWithContent {
                val previous = outgoing
                if (previous != null) {
                    drawContent()
                    frame.alpha = 1f - blend
                    val drift = if (previous.scale > 1f) 0.08f else -0.08f
                    drawGridFrame(frame, previous.copy(scale = previous.scale * (1f + blend * drift)))
                } else {
                    frame.alpha = 1f
                    frame.record {
                        drawRect(background)
                        this@drawWithContent.drawContent()
                    }
                    drawGridFrame(frame, transform)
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
            items(
                entries, key = GalleryEntry::key,
                span = { GridItemSpan(if (it is GalleryEntry.Period) maxLineSpan else 1) },
                contentType = { it is GalleryEntry.Period },
            ) { entry ->
                when (entry) {
                    is GalleryEntry.Period -> GalleryDateLabel(entry.label)
                    is GalleryEntry.Media -> GalleryTile(
                        entry.photo, state, model, zoom,
                        returnBounds = onTileBounds.takeIf { entry.key == selectedKey },
                    )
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
                        entries.isEmpty() -> Text(stringResource(R.string.empty))
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryDateLabel(label: String) {
    Box {
        Surface(
            modifier = Modifier.padding(start = 7.dp, top = 7.dp, bottom = 3.dp),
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
        Modifier.fillMaxWidth().aspectRatio(1f)
            .then(if (returnBounds == null) Modifier else Modifier.onGloballyPositioned { returnBounds(it.boundsInRoot()) }
                .graphicsLayer { alpha = 0f })
            .clip(RoundedCornerShape(radius))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .combinedClickable(
                enabled = state.busy == null && state.selected == null,
                onClickLabel = stringResource(if (selectionActive) R.string.selection_toggle else R.string.detail),
                onLongClickLabel = stringResource(R.string.selection_toggle),
                onLongClick = { model.toggleMarked(photo) },
                onClick = { if (selectionActive) model.toggleMarked(photo) else model.select(photo) },
            )
            .then(if (selectionActive) Modifier.semantics { selected = marked } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Preview(model.previews, model.library, photo, PreviewSize.Thumbnail, smallThumbnail = zoom.isOverview)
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
