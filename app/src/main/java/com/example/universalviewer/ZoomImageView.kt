package com.example.universalviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pinch / double-tap / drag image surface with 90° rotation and two fit modes.
 *
 * The drawable is placed by a base matrix (rotation + fit) and then transformed by the user's zoom and pan.
 * Panning is allowed whenever the picture is larger than the view in either direction.
 */
// Not AppCompatImageView on purpose: the picture is drawn through this view's own matrix; srcCompat and compat tinting are unused.
@android.annotation.SuppressLint("AppCompatCustomView")
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ImageView(context, attrs, defStyleAttr) {

    private val baseMatrix = Matrix()
    private val userMatrix = Matrix()
    private var userScale = 1f
    private val minUserScale = 1f
    private val maxUserScale = 8f
    private var downAtLeftEdge = true
    private var downAtRightEdge = true
    private var lastX = 0f
    private var lastY = 0f

    /** 0, 90, 180 or 270 clockwise. */
    var rotationQuarter = 0
        private set

    /** Called after a confirmed single tap (not the first half of a double tap). */
    var onSingleTap: (() -> Unit)? = null

    /** Same tap, reported as the horizontal position across the view (0 = left edge, 1 = right edge). */
    var onTapFraction: ((Float) -> Unit)? = null

    /**
     * Optional full-resolution source for pictures that were decoded smaller than the file (very large photos). When the user
     * zooms past the decoded picture's own sharpness, the visible part is decoded from the file at the resolution the screen
     * can use and drawn over the base picture. Left unset, nothing changes.
     */
    interface DetailSource {
        val sourceWidth: Int
        val sourceHeight: Int
        /** Decodes [region] (in source pixels) at 1/[sampleSize] size. Called on a worker thread. */
        fun decode(region: Rect, sampleSize: Int): Bitmap?
    }

    var detailSource: DetailSource? = null
        set(value) { field = value; clearDetail() }

    /** Called when the user flicks sideways while the picture can't pan any further that way: +1 = next, -1 = previous. */
    var onSwipe: ((Int) -> Unit)? = null

    /** Called whenever the zoom changes, with the zoom relative to the fitted picture. */
    var onZoomChanged: ((Float) -> Unit)? = null

    private var detailBitmap: Bitmap? = null
    private val detailRect = RectF()
    private var detailGeneration = 0
    private val detailPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val detailRunnable = Runnable { loadDetail() }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (userScale * detector.scaleFactor).coerceIn(minUserScale, maxUserScale)
            val factor = if (userScale == 0f) 1f else next / userScale
            userScale = next
            userMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
            applyMatrix()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            // Remember whether the picture was already against each side when the finger landed. A swipe to the next picture
            // counts only if there was nothing left to pan in that direction *before* the gesture, not because the very drag
            // that is now ending carried the picture to its edge.
            val rect = displayedRect()
            downAtLeftEdge = rect == null || rect.left >= -1f
            downAtRightEdge = rect == null || rect.right <= width + 1f
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTap?.invoke()
            if (width > 0) onTapFraction?.invoke((e.x / width).coerceIn(0f, 1f))
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val callback = onSwipe ?: return false
            if (e1 == null || scaleDetector.isInProgress) return false
            val dx = e2.x - e1.x
            val dy = e2.y - e1.y
            val minDistance = 80f * resources.displayMetrics.density
            if (abs(velocityX) < 900f || abs(dx) < minDistance || abs(dx) < 1.5f * abs(dy)) return false
            val rect = displayedRect() ?: return false
            val direction = if (dx < 0) 1 else -1
            // Only when there is nothing more to pan to in that direction, so zoomed-in browsing still pans first.
            val atLeftEdge = downAtLeftEdge && rect.left >= -1f
            val atRightEdge = downAtRightEdge && rect.right <= width + 1f
            if (direction == 1 && !atRightEdge) return false
            if (direction == -1 && !atLeftEdge) return false
            callback(direction)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (userScale > 1.05f) {
                resetZoom(true)
            } else {
                userScale = 2.5f
                userMatrix.setScale(userScale, userScale, e.x, e.y)
                applyMatrix()
            }
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
        adjustViewBounds = false
    }

    override fun setImageDrawable(drawable: Drawable?) {
        clearDetail()
        super.setImageDrawable(drawable)
        post { resetZoom(false) }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val detail = detailBitmap ?: return
        if (rotationQuarter != 0 || detail.isRecycled) return
        canvas.save()
        canvas.concat(imageMatrix)
        canvas.drawBitmap(detail, null, detailRect, detailPaint)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(detailRunnable)
        super.onDetachedFromWindow()
    }

    private fun clearDetail() {
        removeCallbacks(detailRunnable)
        detailGeneration++
        detailBitmap = null
        invalidate()
    }

    /** Schedules a sharper decode of the visible part once the gesture settles, only when the base picture is being enlarged. */
    private fun scheduleDetail() {
        val source = detailSource ?: return
        val d = drawable ?: return
        if (rotationQuarter != 0 || d.intrinsicWidth <= 0 || width <= 0) { if (detailBitmap != null) clearDetail(); return }
        val values = FloatArray(9)
        imageMatrix.getValues(values)
        val screenPerDrawable = values[Matrix.MSCALE_X]
        val sourcePerDrawable = source.sourceWidth.toFloat() / d.intrinsicWidth
        if (screenPerDrawable <= 1.05f || sourcePerDrawable <= 1.05f) {
            if (detailBitmap != null) clearDetail()
            return
        }
        removeCallbacks(detailRunnable)
        postDelayed(detailRunnable, 140)
    }

    private fun loadDetail() {
        val source = detailSource ?: return
        val d = drawable ?: return
        if (width <= 0 || height <= 0 || d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
        val inverse = Matrix()
        if (!imageMatrix.invert(inverse)) return
        val visible = RectF(0f, 0f, width.toFloat(), height.toFloat())
        inverse.mapRect(visible)
        // a little margin so small pans don't immediately show the soft base picture
        val marginX = visible.width() * 0.12f
        val marginY = visible.height() * 0.12f
        visible.inset(-marginX, -marginY)
        if (!visible.intersect(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())) return
        val rx = source.sourceWidth.toFloat() / d.intrinsicWidth
        val ry = source.sourceHeight.toFloat() / d.intrinsicHeight
        val region = Rect(
            (visible.left * rx).toInt().coerceIn(0, source.sourceWidth - 1),
            (visible.top * ry).toInt().coerceIn(0, source.sourceHeight - 1),
            (visible.right * rx).toInt().coerceIn(1, source.sourceWidth),
            (visible.bottom * ry).toInt().coerceIn(1, source.sourceHeight)
        )
        if (region.width() < 2 || region.height() < 2) return
        val values = FloatArray(9)
        imageMatrix.getValues(values)
        val screenPerSource = values[Matrix.MSCALE_X] / rx
        var sample = 1
        // largest power of two that still gives at least one source pixel per screen pixel
        while (screenPerSource * sample * 2f <= 1f && sample < 64) sample *= 2
        val generation = ++detailGeneration
        // never ask for more pixels than the screen can show twice over
        val maxPixels = 2L * width * height
        while (region.width().toLong() / sample * (region.height().toLong() / sample) > maxPixels && sample < 64) sample *= 2
        executor.execute {
            val bitmap = try { source.decode(region, max(1, sample)) } catch (_: Throwable) { null }
            post {
                if (generation == detailGeneration && bitmap != null) {
                    detailBitmap = bitmap
                    detailRect.set(region.left / rx, region.top / ry, region.right / rx, region.bottom / ry)
                    invalidate()
                }
            }
        }
    }

    private companion object {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-detail").apply { isDaemon = true } }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) post { resetZoom(false) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)

        val pannable = canPan()
        parent?.requestDisallowInterceptTouchEvent(event.pointerCount > 1 || scaleDetector.isInProgress || pannable)

        // When one finger of a pinch lifts (or a second lands), re-anchor the pan on the finger that stays so the picture
        // does not jump by the distance the fingers travelled.
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val skip = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
            val keep = (0 until event.pointerCount).firstOrNull { it != skip } ?: 0
            lastX = event.getX(keep)
            lastY = event.getY(keep)
        }
        if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (pannable) {
                        userMatrix.postTranslate(dx, dy)
                        applyMatrix()
                    }
                    lastX = event.x
                    lastY = event.y
                }
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            parent?.requestDisallowInterceptTouchEvent(false)
            performClick()
        } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    /** True when the picture currently extends beyond the view. */
    private fun canPan(): Boolean {
        val rect = displayedRect() ?: return false
        return rect.width() > width + 1f || rect.height() > height + 1f
    }

    private fun displayedRect(): RectF? {
        val d = drawable ?: return null
        val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        val m = Matrix(baseMatrix)
        m.postConcat(userMatrix)
        m.mapRect(rect)
        return rect
    }

    fun resetZoom(@Suppress("UNUSED_PARAMETER") animate: Boolean) {
        userScale = 1f
        userMatrix.reset()
        fitBaseMatrix()
        applyMatrix()
    }

    fun rotateClockwise() {
        rotationQuarter = (rotationQuarter + 90) % 360
        resetZoom(false)
    }

    fun setRotationQuarter(degrees: Int) {
        rotationQuarter = ((degrees % 360) + 360) % 360
        resetZoom(false)
    }

    private fun fitBaseMatrix() {
        val d = drawable ?: return
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (dw <= 0f || dh <= 0f || width <= 0 || height <= 0) return

        val turned = rotationQuarter == 90 || rotationQuarter == 270
        val shownW = if (turned) dh else dw
        val shownH = if (turned) dw else dh
        // One fit for every picture: the whole picture on screen. Pinch or double-tap to look closer.
        val scale = min(width / shownW, height / shownH)
        baseMatrix.reset()
        baseMatrix.postTranslate(-dw / 2f, -dh / 2f)
        baseMatrix.postRotate(rotationQuarter.toFloat())
        baseMatrix.postScale(scale, scale)
        baseMatrix.postTranslate(width / 2f, height / 2f)
    }

    private fun applyMatrix() {
        val d = drawable
        if (d != null && width > 0 && height > 0) {
            val combined = Matrix(baseMatrix)
            combined.postConcat(userMatrix)
            val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            combined.mapRect(rect)
            var dx = 0f
            var dy = 0f
            if (rect.width() <= width) dx = width / 2f - rect.centerX()
            else if (rect.left > 0f) dx = -rect.left
            else if (rect.right < width) dx = width - rect.right
            if (rect.height() <= height) dy = height / 2f - rect.centerY()
            else if (rect.top > 0f) dy = -rect.top
            else if (rect.bottom < height) dy = height - rect.bottom
            // Fold the correction into the user matrix so the pan never drifts outside the picture.
            userMatrix.postTranslate(dx, dy)
        }
        val shown = Matrix(baseMatrix)
        shown.postConcat(userMatrix)
        imageMatrix = shown
        scheduleDetail()
        onZoomChanged?.invoke(userScale)
    }

    /** Zoom in or out around the centre of the view (dock buttons). [factor] > 1 zooms in. */
    fun zoomBy(factor: Float) {
        val next = (userScale * factor).coerceIn(minUserScale, maxUserScale)
        val f = if (userScale == 0f) 1f else next / userScale
        userScale = next
        userMatrix.postScale(f, f, width / 2f, height / 2f)
        applyMatrix()
    }

    fun canZoomIn(): Boolean = userScale < maxUserScale - 0.01f

    fun canZoomOut(): Boolean = userScale > minUserScale + 0.01f

    /** Current zoom relative to the fitted picture (1 = fitted). */
    val zoomLevel: Float get() = userScale
}
