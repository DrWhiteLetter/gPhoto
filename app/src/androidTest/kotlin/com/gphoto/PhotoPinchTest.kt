package com.gphoto

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityService
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoPinchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation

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
            val months = firstPhoto { it < standard }.width()

            step(out = true)
            awaitNode { it.text?.toString() == "2026" }
            awaitNode { it.text?.toString() == "2025" }
            firstPhoto { it < months }

            step(out = false)
            awaitMonthLabel()
            step(out = false)
            firstPhoto { it == standard }
            step(out = false)
            tap(firstPhoto { it > standard })
            awaitNode { it.contentDescription?.toString() in setOf("Photo info", "Fotoinfo") }
        }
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
