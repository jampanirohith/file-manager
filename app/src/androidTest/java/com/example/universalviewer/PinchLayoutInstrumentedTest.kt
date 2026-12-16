package com.example.universalviewer

import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real MotionEvents through [PinchLayout]'s dispatch path on a device: every event reaches the scale detector exactly once, the
 * child is cancelled when a pinch takes over, one-finger gestures are untouched, and a cancelled or finished gesture leaves no
 * stuck pinch state behind.
 */
@RunWith(AndroidJUnit4::class)
class PinchLayoutInstrumentedTest {

    private lateinit var context: Context
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    /** A child that consumes touches and records what it was sent. */
    private class RecordingChild(context: Context) : View(context) {
        val actions = ArrayList<Int>()
        override fun onTouchEvent(event: MotionEvent): Boolean { actions.add(event.actionMasked); return true }
    }

    private var begins = 0
    private var ends = 0
    private val factors = ArrayList<Float>()
    private lateinit var child: RecordingChild
    private lateinit var layout: PinchLayout
    private var downTime = 0L

    @Before fun setUp() {
        context = instrumentation.targetContext
        begins = 0; ends = 0; factors.clear()
        instrumentation.runOnMainSync {
            child = RecordingChild(context)
            layout = PinchLayout(context, child, onBegin = { begins++ }, onEnd = { ends++ }) { factors.add(it) }
            layout.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
            layout.layout(0, 0, 1080, 1920)
        }
        downTime = SystemClock.uptimeMillis()
    }

    private fun event(action: Int, time: Long, vararg points: Pair<Float, Float>): MotionEvent {
        val props = Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f } }
        return MotionEvent.obtain(downTime, time, action, points.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    private fun dispatch(e: MotionEvent) { instrumentation.runOnMainSync { layout.dispatchTouchEvent(e) }; e.recycle() }

    private val secondDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    private val secondUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    /** Two fingers spreading apart from 300 px to 600 px, then lifting. */
    private fun spread(t0: Long = downTime) {
        dispatch(event(MotionEvent.ACTION_DOWN, t0, 390f to 900f))
        dispatch(event(secondDown, t0 + 10, 390f to 900f, 690f to 900f))
        for (step in 1..8) {
            val d = step * 40f
            dispatch(event(MotionEvent.ACTION_MOVE, t0 + 10 + step * 10L, (390f - d / 2) to 900f, (690f + d / 2) to 900f))
        }
        dispatch(event(secondUp, t0 + 200, 70f to 900f, 1010f to 900f))
        dispatch(event(MotionEvent.ACTION_UP, t0 + 210, 70f to 900f))
    }

    @Test fun spreadingTwoFingersZoomsInAndBracketsThePinch() {
        spread()
        assertEquals(1, begins)
        assertEquals(1, ends)
        assertTrue("a spread must produce scale steps", factors.isNotEmpty())
        assertTrue("fingers moving apart means factor > 1", factors.all { it > 1f })
    }

    @Test fun theChildIsCancelledExactlyOnceWhenThePinchTakesOver() {
        spread()
        assertEquals(1, child.actions.count { it == MotionEvent.ACTION_CANCEL })
        assertEquals(MotionEvent.ACTION_DOWN, child.actions.first())
        // After the takeover the child gets nothing more from this gesture.
        assertEquals(MotionEvent.ACTION_CANCEL, child.actions.last())
    }

    @Test fun eachMoveProducesAtMostOneScaleStep() {
        spread()
        // 8 moves were sent; a detector fed twice per event would produce more steps than moves.
        assertTrue("steps=${factors.size}", factors.size <= 8)
    }

    @Test fun aOneFingerGestureIsLeftToTheChild() {
        dispatch(event(MotionEvent.ACTION_DOWN, downTime, 500f to 900f))
        for (i in 1..5) dispatch(event(MotionEvent.ACTION_MOVE, downTime + i * 10L, 500f to (900f - i * 30f)))
        dispatch(event(MotionEvent.ACTION_UP, downTime + 80, 500f to 700f))
        assertEquals(0, begins)
        assertEquals(0, ends)
        assertTrue(factors.isEmpty())
        assertEquals(listOf(MotionEvent.ACTION_DOWN) + List(5) { MotionEvent.ACTION_MOVE } + MotionEvent.ACTION_UP, child.actions)
    }

    @Test fun aCancelledPinchEndsCleanlyAndTheNextGestureWorks() {
        dispatch(event(MotionEvent.ACTION_DOWN, downTime, 390f to 900f))
        dispatch(event(secondDown, downTime + 10, 390f to 900f, 690f to 900f))
        dispatch(event(MotionEvent.ACTION_MOVE, downTime + 20, 300f to 900f, 780f to 900f))
        assertEquals(1, begins)
        dispatch(event(MotionEvent.ACTION_CANCEL, downTime + 30, 300f to 900f, 780f to 900f))
        assertEquals("the pinch is over after ACTION_CANCEL", 1, ends)
        assertFalse(layout.isPinching)

        child.actions.clear()
        downTime = SystemClock.uptimeMillis()
        dispatch(event(MotionEvent.ACTION_DOWN, downTime, 500f to 900f))
        dispatch(event(MotionEvent.ACTION_UP, downTime + 20, 500f to 900f))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), child.actions)
    }

    @Test fun twoPinchesInARowEachGetTheirOwnBeginAndEnd() {
        spread()
        downTime = SystemClock.uptimeMillis() + 1000
        spread(downTime)
        assertEquals(2, begins)
        assertEquals(2, ends)
    }

    @Test fun layoutParamsAndChildFillTheLayout() {
        val params = child.layoutParams as ViewGroup.LayoutParams
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, params.width)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, params.height)
    }
}
