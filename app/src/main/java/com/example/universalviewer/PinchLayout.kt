package com.example.universalviewer

import android.content.Context
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout

/**
 * Wraps a scrolling child and turns a two-finger pinch into a zoom factor without disturbing one-finger scrolling.
 *
 * Event ownership is explicit so that no touch is ever processed twice:
 *  - [dispatchTouchEvent] is the *only* place the [ScaleGestureDetector] sees events: every event of every gesture, exactly once,
 *    before it travels on to the child;
 *  - [onInterceptTouchEvent] only decides *who owns the gesture*: it takes it away from the child (which then receives
 *    ACTION_CANCEL) the moment a pinch is in progress, and never touches the detector;
 *  - [onTouchEvent] only keeps the stream alive for this layout once it owns it.
 * While a pinch is active the parents are told not to intercept; the flag is released at the end of the gesture, on
 * ACTION_CANCEL, and when the window loses focus, so no scaling state can get stuck.
 *
 * [onScale] receives the incremental factor of each pinch step (> 1 = fingers moving apart). [onBegin] / [onEnd] bracket a pinch
 * so a reader can capture its reading anchor once, at the start, instead of re-deriving it on every step.
 */
class PinchLayout(
    context: Context,
    child: View,
    private val onBegin: (() -> Unit)? = null,
    private val onEnd: (() -> Unit)? = null,
    private val onScale: (Float) -> Unit
) : FrameLayout(context) {

    private var pinching = false

    private val detector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            pinching = true
            parent?.requestDisallowInterceptTouchEvent(true)
            onBegin?.invoke()
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val factor = d.scaleFactor
            if (factor.isNaN() || factor <= 0f) return false
            onScale(factor)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            finishPinch()
        }
    })

    init {
        // A double-tap followed by a drag must stay a selection / scroll gesture, not become a one-finger zoom.
        detector.isQuickScaleEnabled = false
        detector.isStylusScaleEnabled = false
        addView(child, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** True while two fingers are scaling. Exposed for tests and for children that must not react to touches meanwhile. */
    val isPinching: Boolean get() = pinching

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            // A new gesture always starts clean, whatever the previous one left behind.
            if (pinching) finishPinch()
        }
        detector.onTouchEvent(ev)
        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (pinching) finishPinch()
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return handled
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // Ownership only: the detector has already seen this event in dispatchTouchEvent.
        return pinching || detector.isInProgress
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        // Unclaimed streams (a child that handles nothing) end here; consuming them keeps the pinch working on short, non-scrolling text.
        return true
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus && pinching) finishPinch()
    }

    override fun onDetachedFromWindow() {
        if (pinching) finishPinch()
        super.onDetachedFromWindow()
    }

    private fun finishPinch() {
        if (!pinching) return
        pinching = false
        parent?.requestDisallowInterceptTouchEvent(false)
        onEnd?.invoke()
    }

    // Touch is the pinch gesture only; there is no click to perform.
    override fun performClick(): Boolean = super.performClick()
}
