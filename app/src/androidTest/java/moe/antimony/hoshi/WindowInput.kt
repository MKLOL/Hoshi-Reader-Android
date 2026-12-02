package moe.antimony.hoshi

import android.os.SystemClock
import android.graphics.PointF
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue

/** A touchscreen tap through the window, including any overlay above the target. */
internal fun tapWindowAt(surface: View, fractionX: Double, fractionY: Double): Long {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val point = windowPoint(surface, fractionX, fractionY)
    val automation = instrumentation.uiAutomation
    val down = SystemClock.uptimeMillis()
    var downElapsedNs = 0L
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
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

private fun windowPoint(surface: View, fractionX: Double, fractionY: Double): PointF {
    val point = PointF()
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        val origin = IntArray(2).also(surface::getLocationOnScreen)
        point.set(origin[0] + (fractionX * surface.width).toFloat(), origin[1] + (fractionY * surface.height).toFloat())
    }
    return point
}
