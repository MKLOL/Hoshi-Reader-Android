package moe.antimony.hoshi

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.graphics.PointF
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue

/** A finger or pen tap through the window, including any overlay above the target. */
internal fun tapWindowAt(surface: View, fractionX: Double, fractionY: Double, stylus: Boolean = false): Long {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val point = windowPoint(surface, fractionX, fractionY)
    val automation = instrumentation.uiAutomation
    var down = 0L
    var downElapsedNs = 0L
    val actions = if (stylus) {
        listOf(
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_EXIT,
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP,
        )
    } else {
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    }
    val pointer = MotionEvent.PointerProperties().apply {
        id = 0
        toolType = if (stylus) MotionEvent.TOOL_TYPE_STYLUS else MotionEvent.TOOL_TYPE_FINGER
    }
    val source = if (stylus) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN
    for (action in actions) {
        val coords = MotionEvent.PointerCoords().apply {
            x = point.x
            y = point.y
            pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
        }
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) down = now
        val event = MotionEvent.obtain(
            down, now, action, 1, arrayOf(pointer), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, source, 0,
        )
        try {
            if (action == MotionEvent.ACTION_DOWN) downElapsedNs = SystemClock.elapsedRealtimeNanos()
            val accepted = automation.injectInputEvent(event, true)
            assertTrue("Window should accept touch at $point", accepted)
        } finally {
            event.recycle()
        }
    }
    return downElapsedNs
}

/** Swipe inside the reader using the touchscreen clock and the same window route as a user's finger. */
internal fun swipeWindowAcross(surface: View, right: Boolean) {
    val start = windowPoint(surface, if (right) 0.25 else 0.75, 0.5)
    val end = windowPoint(surface, if (right) 0.75 else 0.25, 0.5)
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val down = SystemClock.uptimeMillis()
    for (step in 0..8) {
        val action = when (step) {
            0 -> MotionEvent.ACTION_DOWN
            8 -> MotionEvent.ACTION_UP
            else -> MotionEvent.ACTION_MOVE
        }
        val x = start.x + (end.x - start.x) * step / 8
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, start.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            assertTrue("Window should accept swipe at ($x,${start.y})", automation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
        if (step < 8) SystemClock.sleep(16)
    }
}

/** Android's first full-screen hint on a device takes the window focus, so Back would only close the hint. */
internal fun skipFullScreenHint() {
    val output = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand("settings put secure immersive_mode_confirmations confirmed")
    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
}

private fun windowPoint(surface: View, fractionX: Double, fractionY: Double): PointF {
    val point = PointF()
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        val origin = IntArray(2).also(surface::getLocationOnScreen)
        point.set(origin[0] + (fractionX * surface.width).toFloat(), origin[1] + (fractionY * surface.height).toFloat())
    }
    return point
}
