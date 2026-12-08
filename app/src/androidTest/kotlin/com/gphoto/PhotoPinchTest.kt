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
            tap(awaitNode { it.text?.toString() in setOf("Open demo", "Demo öffnen") })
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

    private fun awaitNode(match: (AccessibilityNodeInfo) -> Boolean): Rect {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            val pending = ArrayDeque<AccessibilityNodeInfo>()
            if (root != null) pending.add(root)
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (match(node)) return Rect().also(node::getBoundsInScreen)
                repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
            }
            SystemClock.sleep(40)
        }
        throw AssertionError("Expected demo control was not visible")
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
