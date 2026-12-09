package com.example.universalviewer

import android.content.Context
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout

/**
 * Wraps a scrolling child and turns a two-finger pinch into a zoom factor, without disturbing one-finger scrolling.
 * [onScale] receives the incremental factor of each pinch step (> 1 = fingers moving apart).
 */
class PinchLayout(context: Context, child: View, private val onScale: (Float) -> Unit) : FrameLayout(context) {

    private val detector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            onScale(d.scaleFactor)
            return true
        }
    })

    init {
        addView(child, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.pointerCount > 1) {
            detector.onTouchEvent(ev)
            return true
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        detector.onTouchEvent(ev)
        return true
    }
}
