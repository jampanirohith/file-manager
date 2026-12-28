package com.filemanager.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.animation.ValueAnimator
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.ImageView
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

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

    /**
     * Two fingers twisting turn the picture freely, around the point between them. Off unless set: a comic page must not turn by accident.
     * Near a quarter turn the picture snaps straight when the fingers lift (see [TwistMath]); double-tap straightens a turned picture.
     */
    var rotateWithFingers = false

    /** Free turn in degrees, clockwise, on top of [rotationQuarter]. 0 when the picture is straight. */
    var freeAngle = 0f
        private set

    private var twistLast = 0f
    private var twistTravelled = 0f
    private var twisting = false
    private var straightenAnimator: ValueAnimator? = null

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

    /**
     * Paging between pictures. While a one-finger drag is clearly sideways and the picture cannot pan any further that way,
     * [onPageDrag] reports how far the finger has travelled (px, signed) so the host can slide the picture with it; on release
     * [onPageRelease] gets that distance and the sideways velocity (px/s) and decides whether the page turns. Off unless [pagingEnabled].
     */
    var pagingEnabled = false
    var onPageDrag: ((Float) -> Unit)? = null
    var onPageRelease: ((Float, Float) -> Unit)? = null

    /** Same idea for a clearly downward drag while the whole picture is on screen: the host moves it and decides whether to close. */
    var onDismissDrag: ((Float) -> Unit)? = null
    var onDismissRelease: ((Float, Float) -> Unit)? = null

    /** Called whenever the zoom changes, with the zoom relative to the fitted picture. */
    var onZoomChanged: ((Float) -> Unit)? = null

    private var detailBitmap: Bitmap? = null
    private val detailRect = RectF()
    private var detailGeneration = 0
    private val detailPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val detailRunnable = Runnable { loadDetail() }

    private var pinchFx = 0f
    private var pinchFy = 0f
    private var zoomAnimator: ValueAnimator? = null

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            zoomAnimator?.cancel()
            pinchFx = detector.focusX; pinchFy = detector.focusY
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            var f = detector.scaleFactor
            // Past either limit the picture resists, then springs back on release.
            if ((userScale >= maxUserScale && f > 1f) || (userScale <= minUserScale && f < 1f)) f = f.pow(0.45f)
            val next = (userScale * f).coerceIn(minUserScale * 0.7f, maxUserScale * 1.25f)
            val factor = if (userScale == 0f) 1f else next / userScale
            userScale = next
            userMatrix.postScale(factor, factor, pinchFx, pinchFy)
            // the pinch also pans: the point that was under the fingers' centre follows the centre
            userMatrix.postTranslate(detector.focusX - pinchFx, detector.focusY - pinchFy)
            pinchFx = detector.focusX; pinchFy = detector.focusY
            applyMatrix()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            if (userScale < minUserScale || userScale > maxUserScale) animateScaleTo(userScale.coerceIn(minUserScale, maxUserScale), detector.focusX, detector.focusY)
        }
    })

    /** A soft, decelerating zoom of the picture around ([fx], [fy]) to [target] times the fitted size. */
    private fun animateScaleTo(target: Float, fx: Float, fy: Float) {
        zoomAnimator?.cancel()
        val from = userScale
        if (from <= 0f || abs(target - from) < 0.002f) { settleScale(target); return }
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                val next = from * (target / from).pow(it.animatedFraction)
                val factor = next / userScale
                userScale = next
                userMatrix.postScale(factor, factor, fx, fy)
                applyMatrix()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { if (zoomAnimator === animation) { zoomAnimator = null; settleScale(target) } }
            })
            start()
        }
    }

    /** The animation's last frame: land exactly on the target (and exactly centred at fit size). */
    private fun settleScale(target: Float) {
        if (target <= 1.001f) {
            if (abs(freeAngle) > 0.5f) {
                // Back to the fitted size, but keep the turn the person made: only the zoom and the pan go.
                userScale = 1f; userMatrix.reset(); userMatrix.postRotate(freeAngle, width / 2f, height / 2f); applyMatrix()
            } else resetZoom(false)
        } else { userScale = target; applyMatrix() }
    }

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

        override fun onDoubleTap(e: MotionEvent): Boolean {
            // A picture that was turned by hand is put straight first; the next double-tap zooms as usual.
            if (abs(freeAngle) > 0.5f) { straightenTo(0f); return true }
            if (userScale > 1.05f) animateScaleTo(1f, width / 2f, height / 2f) else animateScaleTo(2.5f, e.x, e.y)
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
        // Fit straight away when the view already has a size, so the first frame is never drawn with a stale matrix.
        if (width > 0 && height > 0) resetZoom(false) else post { resetZoom(false) }
    }

    /**
     * Swaps in a sharper version of the same picture (same shape, more pixels) without touching the zoom or the pan, so a page that
     * first showed a quick preview can upgrade to the full decode while the finger is already pinching.
     */
    fun replaceDrawable(drawable: Drawable) {
        clearDetail()
        super.setImageDrawable(drawable)
        if (width > 0 && height > 0) { fitBaseMatrix(); applyMatrix() } else post { resetZoom(false) }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val detail = detailBitmap ?: return
        if (rotationQuarter != 0 || abs(freeAngle) > 0.01f || detail.isRecycled) return
        canvas.save()
        canvas.concat(imageMatrix)
        canvas.drawBitmap(detail, null, detailRect, detailPaint)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        zoomAnimator?.cancel()
        straightenAnimator?.cancel()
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
        if (rotationQuarter != 0 || abs(freeAngle) > 0.01f || d.intrinsicWidth <= 0 || width <= 0) { if (detailBitmap != null) clearDetail(); return }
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
        const val DRAG_NONE = 0
        const val DRAG_PAN = 1
        const val DRAG_PAGE = 2
        const val DRAG_DISMISS = 3
        const val DRAG_PINCHED = 4
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-detail").apply { isDaemon = true } }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Synchronous on purpose: this runs inside layout, before the first draw, so a new page never flashes at the wrong size.
        if (w > 0 && h > 0) resetZoom(false)
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragMode = DRAG_NONE
    private var tracker: VelocityTracker? = null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            zoomAnimator?.cancel()
            tracker?.recycle(); tracker = VelocityTracker.obtain()
            dragMode = DRAG_NONE
            downX = event.x; downY = event.y
        }
        tracker?.addMovement(event)
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        if (rotateWithFingers) twist(event)

        val pannable = canPan()
        // Only gestures this view really owns lock its parent out. A drag that cannot pan (the picture fits) must stay open to a scrolling
        // parent such as the comic strip's RecyclerView, even when the finger started diagonally.
        parent?.requestDisallowInterceptTouchEvent(event.pointerCount > 1 || scaleDetector.isInProgress || pannable ||
            dragMode == DRAG_PAGE || dragMode == DRAG_DISMISS)

        // When one finger of a pinch lifts (or a second lands), re-anchor the pan on the finger that stays so the picture
        // does not jump by the distance the fingers travelled.
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val skip = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
            val keep = (0 until event.pointerCount).firstOrNull { it != skip } ?: 0
            lastX = event.getX(keep)
            lastY = event.getY(keep)
            // a second finger turns any page / dismiss drag into a pinch: let the host put the picture back
            if (dragMode == DRAG_PAGE) { dragMode = DRAG_PINCHED; onPageRelease?.invoke(0f, 0f) }
            else if (dragMode == DRAG_DISMISS) { dragMode = DRAG_PINCHED; onDismissRelease?.invoke(0f, 0f) }
        }
        if (event.pointerCount == 1 && !scaleDetector.isInProgress && dragMode != DRAG_PINCHED) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (dragMode == DRAG_NONE) {
                        val tx = event.x - downX
                        val ty = event.y - downY
                        if (kotlin.math.hypot(tx, ty) > touchSlop) {
                            val sideways = abs(tx) > abs(ty) * 1.2f
                            val edgeOk = if (tx < 0) downAtRightEdge else downAtLeftEdge
                            dragMode = when {
                                pagingEnabled && sideways && edgeOk -> DRAG_PAGE
                                onDismissDrag != null && userScale <= 1.05f && abs(freeAngle) < 0.5f && ty > 0 && abs(ty) > abs(tx) * 1.2f -> DRAG_DISMISS
                                else -> DRAG_PAN
                            }
                        }
                    }
                    when (dragMode) {
                        DRAG_PAGE -> onPageDrag?.invoke(event.x - downX)
                        DRAG_DISMISS -> onDismissDrag?.invoke(event.y - downY)
                        else -> if (pannable) {
                            userMatrix.postTranslate(dx, dy)
                            applyMatrix()
                        }
                    }
                    lastX = event.x
                    lastY = event.y
                }
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
            tracker?.computeCurrentVelocity(1000)
            val vx = tracker?.xVelocity ?: 0f
            val vy = tracker?.yVelocity ?: 0f
            when (dragMode) {
                DRAG_PAGE -> onPageRelease?.invoke(if (cancelled) 0f else event.x - downX, if (cancelled) 0f else vx)
                DRAG_DISMISS -> onDismissRelease?.invoke(if (cancelled) 0f else event.y - downY, if (cancelled) 0f else vy)
            }
            dragMode = DRAG_NONE
            tracker?.recycle(); tracker = null
            parent?.requestDisallowInterceptTouchEvent(false)
            if (!cancelled) performClick()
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
        straightenAnimator?.cancel()
        twisting = false; freeAngle = 0f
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

    // ---- Turning with two fingers ----------------------------------------------------------------------

    private fun pairAngle(e: MotionEvent): Float =
        Math.toDegrees(kotlin.math.atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()

    private fun twist(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                straightenAnimator?.cancel()
                twistLast = pairAngle(e); twistTravelled = 0f; twisting = false
            } else twisting = false
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 2) {
                val now = pairAngle(e)
                val d = TwistMath.delta(twistLast, now)
                twistLast = now
                if (!twisting) {
                    // Pinching to zoom wobbles the fingers a little: the picture starts to follow only after a deliberate turn.
                    twistTravelled += d
                    if (abs(twistTravelled) >= TwistMath.START_DEGREES) { twisting = true; parent?.requestDisallowInterceptTouchEvent(true) }
                } else if (d != 0f) {
                    val fx = (e.getX(0) + e.getX(1)) / 2f
                    val fy = (e.getY(0) + e.getY(1)) / 2f
                    userMatrix.postRotate(d, fx, fy)
                    freeAngle = TwistMath.normalise(freeAngle + d)
                    applyMatrix()
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (twisting) {
                twisting = false
                settleTwist()
            }
        }
    }

    /** After a twist: a picture left near a quarter turn is straightened to it; otherwise it stays where the fingers put it. */
    private fun settleTwist() {
        val target = TwistMath.snapTarget(freeAngle)
        if (target != null) straightenTo(target)
    }

    /** Turns the picture the rest of the way to [target] degrees (a multiple of 90) around the middle of the view. */
    private fun straightenTo(target: Float) {
        straightenAnimator?.cancel()
        val start = freeAngle
        val delta = TwistMath.normalise(target - start)
        if (abs(delta) < 0.01f) { finishTurn(target); return }
        var applied = 0f
        straightenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                val now = delta * (it.animatedValue as Float)
                userMatrix.postRotate(now - applied, width / 2f, height / 2f)
                applied = now
                freeAngle = TwistMath.normalise(start + now)
                applyMatrix()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled && straightenAnimator === animation) finishTurn(target) }
            })
            start()
        }
    }

    /** The turn has ended at [target]. A picture that is not zoomed in takes it as a proper quarter turn, so it is fitted to the screen again. */
    private fun finishTurn(target: Float) {
        if (userScale <= 1.05f) {
            rotationQuarter = (((rotationQuarter + target.toInt()) % 360) + 360) % 360
            resetZoom(false)
        } else { freeAngle = TwistMath.normalise(target); applyMatrix() }
    }

    /** Zoom in or out around the centre of the view (dock buttons). [factor] > 1 zooms in. */
    fun zoomBy(factor: Float) {
        animateScaleTo((userScale * factor).coerceIn(minUserScale, maxUserScale), width / 2f, height / 2f)
    }

    fun canZoomIn(): Boolean = userScale < maxUserScale - 0.01f

    fun canZoomOut(): Boolean = userScale > minUserScale + 0.01f

    /** Current zoom relative to the fitted picture (1 = fitted). */
    val zoomLevel: Float get() = userScale
}

/** The arithmetic of turning a picture with two fingers. Pure; unit tested. */
object TwistMath {
    /** How far the fingers must have turned before the picture follows them. */
    const val START_DEGREES = 8f
    /** A picture within this many degrees of a quarter turn is straightened to it when the fingers lift. */
    const val SNAP_DEGREES = 10f

    /** The signed change from angle [from] to angle [to], each in degrees, taking the short way round (-180 to 180). */
    fun delta(from: Float, to: Float): Float {
        var d = to - from
        while (d > 180f) d -= 360f
        while (d <= -180f) d += 360f
        return d
    }

    /** [degrees] brought into -180 (exclusive) to 180 (inclusive). */
    fun normalise(degrees: Float): Float {
        var d = degrees % 360f
        if (d > 180f) d -= 360f
        if (d <= -180f) d += 360f
        return d
    }

    /** The multiple of 90 the picture snaps to from [angle], or null when it is too far from every quarter turn. */
    fun snapTarget(angle: Float): Float? {
        val a = normalise(angle)
        val nearest = Math.round(a / 90f) * 90f
        return if (abs(a - nearest) <= SNAP_DEGREES) normalise(nearest) else null
    }
}
