package com.gphoto

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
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
        ActivityScenario.launch(MainActivity::class.java).use {
            openDemo()
            tap(awaitNode { it.contentDescription?.toString() == "gPhoto-01.jpg" })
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
        }
    }

    @Test
    fun libraryPinchStepsThroughMonthYearAndLargeGrids() {
        val context = instrumentation.targetContext
        assumeFalse(File(context.noBackupFilesDir, "session-apple-photos").exists())
        ActivityScenario.launch(MainActivity::class.java).use {
            openDemo()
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

            val standard = firstPhoto().width()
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

    private fun openDemo() {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < deadline) {
            automation.waitForIdle(300, 5_000)
            val nodes = visibleNodes()
            if (nodes.any { it.text?.toString() in setOf("Demo library", "Demo-Mediathek") }) return
            val label = nodes.firstOrNull { it.text?.toString() in setOf("Open demo", "Demo öffnen") } ?: continue
            tap(Rect().also(label::getBoundsInScreen))
            SystemClock.sleep(200)
        }
        throw AssertionError("The demo library did not open")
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

    private fun pinch(bounds: Rect, from: Float, to: Float) {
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
        send(down, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), y,
            floatArrayOf(x - to, x + to))
        send(down, MotionEvent.ACTION_UP, y, floatArrayOf(x - to))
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
