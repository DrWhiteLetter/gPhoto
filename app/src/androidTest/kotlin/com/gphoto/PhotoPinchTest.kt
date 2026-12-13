package com.gphoto

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityService
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gphoto.core.LibraryPage
import com.gphoto.core.Photo
import com.gphoto.core.PhotoMetadata
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoPinchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation

    @Test
    fun prependingWithinTheSameYearKeepsThePhotoBelowTheHeadingInPlace() {
        checkYearPrepend(initialCount = 60) { prepend ->
            val anchor = awaitLabel("tile-13")
            prepend()
            awaitLabel("tile-12")
            assertEquals(anchor.top, awaitLabel("tile-13").top)
        }
    }

    @Test
    fun shortYearGridKeepsNewestPhotoWhenItFirstBecomesScrollable() {
        checkYearPrepend(initialCount = 8) { prepend ->
            awaitLabel("tile-72")
            prepend()
            awaitLabel("tile-64")
            awaitLabel("tile-72")
        }
    }

    private fun checkYearPrepend(initialCount: Int, check: (() -> Unit) -> Unit) {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        val metadata = PhotoMetadata(capturedAt = Instant.parse("2025-01-01T00:00:00Z"))
        val photos = (1..72).map { Photo("demo-$it", "tile-$it", "image/jpeg", metadata = metadata) }
        val state = mutableStateOf(PhotoState(screen = Screen.Demo, page = LibraryPage(photos.takeLast(initialCount), initialCount.toLong()),
            autoFillAllowed = false))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[PhotoViewModel::class.java]
                activity.setContent {
                    val current = state.value
                    Box(Modifier.size(120.dp, 240.dp)) {
                        Gallery(current, model, rememberLazyGridState(), GalleryZoom.Years,
                            galleryEntries(current.page.photos, GalleryZoom.Years, Locale.GERMANY, ZoneOffset.UTC),
                            false, {}, { _, _, _ -> }, {})
                    }
                }
            }
            awaitNode { it.text?.toString() == "2025" }
            check {
                scenario.onActivity { state.value = state.value.copy(page = LibraryPage(photos, 72)) }
            }
        }
    }

    @Test
    fun waitingForOlderPhotosKeepsTheAnchorAndClearsAfterPrependingRows() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        val photos = (1..72).map { Photo("demo-$it", "tile-$it", "image/jpeg") }
        val state = mutableStateOf(PhotoState(screen = Screen.Demo, page = LibraryPage(photos.drop(12), 60),
            autoFillAllowed = false))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[PhotoViewModel::class.java]
                activity.setContent {
                    val current = state.value
                    Gallery(current, model, rememberLazyGridState(), GalleryZoom.Large,
                        current.page.photos.map { GalleryEntry.Media(it) }, false, {}, { _, _, _ -> }, {})
                }
            }
            val anchor = awaitLabel("tile-13")
            scenario.onActivity { state.value = state.value.copy(busy = Action.Prefetch) }
            val message = context.getString(R.string.library_loading_older)
            awaitNode { it.text?.toString() == message }
            assertEquals(anchor, awaitLabel("tile-13"))
            scenario.onActivity { state.value = state.value.copy(page = LibraryPage(photos, 72), busy = null) }
            instrumentation.waitForIdleSync()
            assertEquals(anchor, awaitLabel("tile-13"))
            assertFalse(visibleNodes().any { it.text?.toString() == message || it.contentDescription?.toString() == message })
        }
    }

    @Test
    fun positioningAndRenderingShareEntriesUntilTheSnapshotChanges() {
        val photo = Photo("first", null, "image/jpeg", metadata = PhotoMetadata(capturedAt = Instant.EPOCH))
        val snapshot = GalleryProjection(listOf(photo), Locale.GERMANY, ZoneOffset.UTC)
        for (zoom in GalleryZoom.entries) {
            val target = snapshot.entries(zoom)
            assertSame(target, snapshot.entries(zoom))
        }
        assertSame(snapshot.entries(GalleryZoom.Large), snapshot.entries(GalleryZoom.Standard))
        val changed = GalleryProjection(emptyList(), Locale.GERMANY, ZoneOffset.UTC)
        assertTrue(changed.entries(GalleryZoom.Months).isEmpty())
        assertEquals(1, snapshot.entries(GalleryZoom.Months).size)
    }

    @Test
    fun gallerySortsInterleavedMonthsAcrossPagesBeforeAddingHeadings() {
        fun photo(id: String, date: String? = null) =
            Photo(id, null, "image/jpeg", metadata = PhotoMetadata(capturedAt = date?.let(Instant::parse)))

        val undated = photo("undated")
        val earlyOctober = photo("october-early", "2026-10-01T10:00:00Z")
        val lateOctober = photo("october-late", "2026-10-31T12:00:00Z")
        val earlyNovember = photo("november-early", "2026-11-01T10:00:00Z")
        val lateNovember = photo("november-late", "2026-11-30T12:00:00Z")
        val firstDecember = photo("december-a", "2026-12-01T10:00:00Z")
        val secondDecember = photo("december-b", "2026-12-01T10:00:00Z")
        val firstPage = listOf(secondDecember, lateNovember, firstDecember, lateOctober)
        val nextPage = listOf(earlyNovember, undated, earlyOctober)
        val ordered = (firstPage + nextPage).inGalleryOrder()
        val expected = listOf(earlyOctober, undated, lateOctober, earlyNovember, lateNovember, firstDecember, secondDecember)
        assertEquals(expected, ordered)

        for (zoom in listOf(GalleryZoom.Years, GalleryZoom.Months, GalleryZoom.Standard)) {
            val entries = galleryEntries(ordered, zoom, Locale.GERMANY, ZoneOffset.UTC)
            assertEquals(expected, entries.filterIsInstance<GalleryEntry.Media>().map { it.photo })
            val headings = entries.mapNotNull {
                when (it) {
                    is GalleryEntry.Period -> it.firstPhotoId
                    is GalleryEntry.Media -> if (it.monthLabel != null) it.photo.id else null
                }
            }
            val expectedHeadings = when (zoom) {
                GalleryZoom.Years -> listOf(earlyOctober.id)
                GalleryZoom.Months -> listOf(earlyOctober.id, earlyNovember.id, firstDecember.id)
                else -> emptyList()
            }
            assertEquals(expectedHeadings, headings)
            if (zoom == GalleryZoom.Months) assertEquals(expected.size, entries.size)
        }
    }

    @Test
    fun monthLabelOverlaysThePhotoRowAndOpensItsSectionInAllPhotos() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            tap(awaitLabel("Months", "Monate"))
            val label = awaitNode { node ->
                node.text?.toString()?.let { "2025" in it && it.any(Char::isLetter) } == true
            }
            val photo = awaitNode { node ->
                val bounds = Rect().also(node::getBoundsInScreen)
                node.contentDescription?.toString()?.endsWith(".jpg") == true &&
                    bounds.left >= label.right && label.centerY() in bounds.top until bounds.bottom
            }
            tap(label)
            awaitNode { node ->
                node.contentDescription?.toString() == "gPhoto-18.jpg" &&
                    Rect().also(node::getBoundsInScreen).width() > photo.width()
            }
            assertFalse(visibleNodes().any { it.text?.toString()?.let { text -> "2025" in text && text.any(Char::isLetter) } == true })
        }
    }

    @Test
    fun yearGridOnlyAddsHeadingsForDatedPhotosItContains() {
        val photos = listOf(
            Photo(
                "old", null, "image/jpeg",
                metadata = PhotoMetadata(capturedAt = Instant.parse("2021-12-01T00:00:00Z")),
            ),
            Photo("undated", null, "image/jpeg"),
            Photo(
                "new", null, "image/jpeg",
                metadata = PhotoMetadata(capturedAt = Instant.parse("2026-02-01T00:00:00Z")),
            ),
        )
        val entries = galleryEntries(photos, GalleryZoom.Years, Locale.GERMANY, ZoneOffset.UTC)
        assertEquals(listOf("2021", "2026"), entries.filterIsInstance<GalleryEntry.Period>().map { it.label })
        assertEquals(photos, entries.filterIsInstance<GalleryEntry.Media>().map { it.photo })
    }

    @Test
    fun pinchZoomsInAndBackOutInTheDemoPhotoViewer() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            val tile = awaitNode { it.contentDescription?.toString() == "gPhoto-01.jpg" }
            tap(tile)
            awaitNode { it.contentDescription?.toString() in setOf("Photo info", "Fotoinfo") }
            val image = awaitNode { it.contentDescription?.toString() == "gPhoto-01.jpg" }
            val base = sampleImage(image)
            val narrow = image.width() * 0.1f
            val wide = image.width() * 0.26f
            pinch(image, narrow, wide)
            val zoomed = sampleImage(image)
            assertTrue("Pinch should visibly zoom the photo", differences(base, zoomed) > 30)
            pinch(image, wide, narrow)
            val restored = sampleImage(image)
            assertTrue("Pinching back should restore the fitted photo", differences(base, restored) < 12)

            verticalSwipe(image, image.height() * -0.3f)
            awaitNode { it.text?.toString() in setOf("Media type", "Medientyp") }
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            awaitNode { it.contentDescription?.toString() in setOf("Photo info", "Fotoinfo") }

            val beforePull = sampleImage(image)
            verticalSwipe(image, image.height() * 0.045f)
            SystemClock.sleep(260)
            assertTrue("A short pull should leave the photo open", differences(beforePull, sampleImage(image)) < 12)

            verticalSwipe(image, image.height() * 0.33f, beforeRelease = {
                assertTrue("The photo should move and shrink during the pull",
                    differences(beforePull, sampleImage(image)) > 30)
            })
            awaitNode { it.text?.toString() in setOf("Demo library", "Demo-Mediathek") }
            val returned = awaitNode { it.contentDescription?.toString() == "gPhoto-01.jpg" }
            assertEquals(tile, returned)
        }
    }

    @Test
    fun libraryPinchStepsThroughMonthYearAndLargeGrids() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            fun firstPhoto(expectedWidth: (Int) -> Boolean = { true }) = awaitNode { node ->
                node.contentDescription?.toString() == "gPhoto-01.jpg" &&
                    expectedWidth(Rect().also(node::getBoundsInScreen).width())
            }
            fun awaitMonthLabel() = awaitNode {
                it.text?.toString()?.let { text -> text.contains("2026") && text.any(Char::isLetter) } == true
            }

            val width = context.resources.displayMetrics.widthPixels
            fun step(out: Boolean) {
                val row = firstPhoto().apply { left = 0; right = width }
                val narrow = width * 0.1f
                val wide = width * 0.26f
                if (out) pinch(row, wide, narrow) else pinch(row, narrow, wide)
                instrumentation.waitForIdleSync()
            }

            val initialTile = firstPhoto()
            val standard = initialTile.width()
            assertGridZoomFollowsFingers(initialTile, width)
            step(out = true)
            awaitMonthLabel()
            firstPhoto { it < standard }

            step(out = true)
            awaitLabel("2026")
            awaitLabel("2025")
            firstPhoto { it < standard }

            step(out = false)
            awaitMonthLabel()
            step(out = false)
            firstPhoto { it == standard }
            step(out = false)
            val expanded = awaitNode { node ->
                node.contentDescription?.toString()?.endsWith(".jpg") == true &&
                    Rect().also(node::getBoundsInScreen).width() > standard
            }
            // A centered pinch can focus an adjacent tile in the incomplete newest row.
            verticalSwipe(expanded, -context.resources.displayMetrics.heightPixels * 0.23f)
            tap(firstPhoto { it > standard })
            awaitNode { it.contentDescription?.toString() in setOf("Photo info", "Fotoinfo") }
        }
    }

    @Test
    fun tappingAndReopeningYearKeepsTheLoadedPhotosWithoutSearchingAgain() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            awaitLabel("gPhoto-01.jpg")
            tap(awaitLabel("Years", "Jahre"))
            awaitLabel("gPhoto-11.jpg")
            assertTrue(awaitLabel("2025").centerY() < awaitLabel("2026").centerY())
            tap(awaitLabel("Months", "Monate"))
            awaitLabel("gPhoto-01.jpg")
            tap(awaitLabel("All", "Alle"))
            awaitLabel("gPhoto-01.jpg")
            tap(awaitLabel("Years", "Jahre"))
            repeat(2) {
                tap(awaitLabel("2025"))
                awaitNode { node -> node.text?.toString()?.let { "2025" in it && it.any(Char::isLetter) } == true }
                awaitLabel("gPhoto-11.jpg")
                scenario.onActivity { activity ->
                    val state = ViewModelProvider(activity)[PhotoViewModel::class.java].state.value
                    assertEquals(0L, state.pageStart)
                    assertNull(state.dateRequest)
                    assertNotEquals(Action.DateJump, state.busy)
                }
                assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                awaitLabel("2025")
                awaitLabel("gPhoto-11.jpg")
            }
        }
    }

    @Test
    fun dateJumpAndOriginalAspectWorkFromTheLibraryControls() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            val square = awaitLabel("gPhoto-01.jpg")
            assertEquals(square.width(), square.height())
            tap(awaitLabel("Library options", "Mediathek-Optionen"))
            tap(awaitLabel("Original aspect ratio", "Original-Seitenverhältnis"))
            val original = awaitNode { node ->
                if (node.contentDescription?.toString() != "gPhoto-01.jpg") false
                else Rect().also(node::getBoundsInScreen).let { it.width() > it.height() }
            }
            assertEquals(1.25, original.width().toDouble() / original.height(), 0.02)
            tap(awaitLabel("Library options", "Mediathek-Optionen"))
            tap(awaitLabel("Original aspect ratio", "Original-Seitenverhältnis"))

            tap(awaitLabel("Jump to date", "Zu Datum springen"))
            setField("2025")
            tap(awaitLabel("Jump", "Springen"))
            awaitLabel("gPhoto-11.jpg")
            tap(awaitLabel("Jump to date", "Zu Datum springen"))
            setField("1901")
            tap(awaitLabel("Jump", "Springen"))
            awaitLabel("No photos or videos in this period.", "Keine Fotos oder Videos in diesem Zeitraum.")
            awaitLabel("gPhoto-11.jpg")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            awaitLabel("gPhoto-01.jpg")
            tap(awaitLabel("Years", "Jahre"))
            assertTrue(awaitLabel("2025").centerY() < awaitLabel("2026").centerY())
        }
    }

    @Test
    fun librarySearchFindsDatesFilenamesAndFiltersViewerResults() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            tap(awaitLabel("Search", "Suchen"))
            setField("2025-12")
            tap(awaitLabel("Screenshots", "Bildschirmfotos"))
            tap(awaitLabel("gPhoto-18.jpg"))
            awaitLabel("Photo info", "Fotoinfo")
            awaitLabel("1 / 1")
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            awaitLabel("Close search", "Suche schließen")
            setField("gPhoto-Demo")
            tap(awaitLabel("Videos"))
            awaitLabel("gPhoto-Demo.mp4")
            assertFalse(visibleNodes().any { it.contentDescription?.toString() == "gPhoto-18.jpg" })
        }
    }

    @Test
    fun pausedVideoStaysPausedAfterBackgrounding() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openDemo(scenario)
            tap(awaitLabel("Search", "Suchen"))
            setField("gPhoto-Demo")
            tap(awaitLabel("Videos"))
            tap(awaitLabel("gPhoto-Demo.mp4"))
            tap(awaitLabel("Play video", "Video abspielen"))
            tap(awaitLabel("Pause video", "Video pausieren"))
            awaitLabel("Play video", "Video abspielen")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            awaitLabel("Play video", "Video abspielen")
            SystemClock.sleep(500)
            assertFalse(visibleNodes().any { it.contentDescription?.toString() in setOf("Pause video", "Video pausieren") })
            awaitLabel("Play video", "Video abspielen")
        }
    }

    private fun awaitLabel(vararg labels: String): Rect = awaitNode {
        it.text?.toString() in labels || it.contentDescription?.toString() in labels
    }

    private fun setField(value: String) {
        awaitNode { it.isEditable }
        val field = visibleNodes().first { it.isEditable }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        awaitLabel(value)
    }

    private fun assertGridZoomFollowsFingers(tile: Rect, width: Int) {
        val row = Rect(tile).apply { left = 0; right = width }
        val before = sampleImage(tile)
        val from = width * 0.26f
        val to = from * 0.88f
        pinch(row, from, to, beforeRelease = {
            assertTrue("The raster should visibly zoom while both fingers are down",
                differences(before, sampleImage(tile)) > 20)
        })
        SystemClock.sleep(240)
        assertTrue("A small gesture should settle back to the original raster",
            differences(before, sampleImage(tile)) < 12)
    }

    private fun openDemo(scenario: ActivityScenario<MainActivity>) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        var opened = false
        while (!opened && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[PhotoViewModel::class.java]
                if (model.state.value.busy == null) {
                    model.showDemo()
                    opened = true
                }
            }
            if (!opened) SystemClock.sleep(40)
        }
        try {
            awaitNode { it.text?.toString() in setOf("Demo library", "Demo-Mediathek") }
        } catch (failure: AssertionError) {
            scenario.onActivity { activity ->
                val state = ViewModelProvider(activity)[PhotoViewModel::class.java].state.value
                throw AssertionError("Demo state ${state.screen}, operation ${state.busy}, loaded ${state.page.photos.size}", failure)
            }
        }
    }

    private fun awaitNode(match: (AccessibilityNodeInfo) -> Boolean): Rect {
        var visibleLabels = emptyList<String>()
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < deadline) {
            val nodes = visibleNodes()
            nodes.firstOrNull(match)?.let { return Rect().also(it::getBoundsInScreen) }
            visibleLabels = nodes.mapNotNull { (it.text ?: it.contentDescription)?.toString() }
            SystemClock.sleep(40)
        }
        throw AssertionError("Expected demo control was not visible. Visible labels: $visibleLabels")
    }

    private fun visibleNodes(): List<AccessibilityNodeInfo> = buildList {
        if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        automation.rootInActiveWindow?.let(pending::addLast)
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            add(node)
            repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
        }
    }

    private fun tap(bounds: Rect) {
        val down = SystemClock.uptimeMillis()
        val point = floatArrayOf(bounds.exactCenterX())
        send(down, MotionEvent.ACTION_DOWN, bounds.exactCenterY(), point)
        send(down, MotionEvent.ACTION_UP, bounds.exactCenterY(), point)
    }

    private fun verticalSwipe(bounds: Rect, distance: Float, beforeRelease: () -> Unit = {}) {
        val down = SystemClock.uptimeMillis()
        val point = floatArrayOf(bounds.exactCenterX())
        val y = bounds.exactCenterY() - distance / 2f
        send(down, MotionEvent.ACTION_DOWN, y, point)
        repeat(12) { step ->
            SystemClock.sleep(12)
            send(down, MotionEvent.ACTION_MOVE, y + distance * (step + 1) / 12, point)
        }
        try {
            beforeRelease()
        } finally {
            send(down, MotionEvent.ACTION_UP, y + distance, point)
        }
    }

    private fun pinch(bounds: Rect, from: Float, to: Float, beforeRelease: () -> Unit = {}) {
        val down = SystemClock.uptimeMillis()
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        send(down, MotionEvent.ACTION_DOWN, y, floatArrayOf(x - from))
        send(down, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), y,
            floatArrayOf(x - from, x + from))
        repeat(16) { step ->
            SystemClock.sleep(12)
            val span = from + (to - from) * (step + 1) / 16
            send(down, MotionEvent.ACTION_MOVE, y, floatArrayOf(x - span, x + span))
        }
        try {
            beforeRelease()
        } finally {
            send(down, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), y,
                floatArrayOf(x - to, x + to))
            send(down, MotionEvent.ACTION_UP, y, floatArrayOf(x - to))
        }
    }

    private fun send(down: Long, action: Int, y: Float, positions: FloatArray) {
        val properties = Array(positions.size) { id ->
            MotionEvent.PointerProperties().apply {
                this.id = id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val points = Array(positions.size) { index ->
            MotionEvent.PointerCoords().apply { x = positions[index]; this.y = y; pressure = 1f; size = 1f }
        }
        val event = MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, positions.size, properties, points,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            assertTrue(automation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }

    private fun sampleImage(bounds: Rect): IntArray {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(160)
        val screenshot = requireNotNull(automation.takeScreenshot())
        try {
            return IntArray(100) { index ->
                val x = bounds.exactCenterX() + (index % 10 - 4.5f) * bounds.width() * 0.045f
                val y = bounds.exactCenterY() + (index / 10 - 4.5f) * bounds.width() * 0.045f
                screenshot.getPixel(x.toInt(), y.toInt())
            }
        } finally {
            screenshot.recycle()
        }
    }

    private fun differences(first: IntArray, second: IntArray) = first.indices.count { first[it] != second[it] }
}
