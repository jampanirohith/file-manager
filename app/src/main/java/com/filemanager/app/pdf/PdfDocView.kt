package com.filemanager.app.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.EdgeEffect
import android.widget.OverScroller
import com.filemanager.app.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Supplies page geometry, pixels, text and links to [PdfDocView]. Render calls happen on the view's render thread. */
interface PdfPageProvider {
    val pageCount: Int
    /**
     * Page size in points with rotation applied. A page whose real size is not known yet ([isSizeKnown]) reports an estimate;
     * once known the size never changes again.
     */
    fun pageSize(page: Int): Pair<Float, Float>
    fun pageWidth(page: Int): Float = pageSize(page).first
    fun pageHeight(page: Int): Float = pageSize(page).second
    /** Every page's size for a re-layout, each page's width and height read together. */
    fun sizesInto(widths: FloatArray, heights: FloatArray) {
        for (i in 0 until minOf(pageCount, widths.size, heights.size)) { val (w, h) = pageSize(i); widths[i] = w; heights[i] = h }
    }
    fun isSizeKnown(page: Int): Boolean = true
    /** Called (from any thread) when sizes became known without a page being opened (read from the file structure); the layout should be refreshed. */
    fun setSizesListener(listener: (() -> Unit)?) {}
    /** Learns the real size of [page]. True when it differs from the estimate, i.e. the layout must be refreshed. Render thread only. */
    fun measure(page: Int): Boolean = false
    /** The nearest page to [around] whose size is still unknown, or -1 when all are known. */
    fun nextUnmeasured(around: Int): Int = -1
    /** Renders the region (left, top, width, height) of [page] at [scale] pixels per point. May return null on failure/cancel. */
    fun renderRegion(page: Int, scale: Float, left: Int, top: Int, width: Int, height: Int): Bitmap?
    /** Text of the page (blocking, called off the UI thread), or null when the page has no usable text layer. */
    fun textOf(page: Int): PdfPageText?
    fun linksOf(page: Int): List<PdfLink>
}

/** Where the reader is: restorable across recreation, rotation and later opens. */
class PdfViewState(val page: Int, val yFraction: Float, val xFraction: Float, val zoom: Float)

/**
 * One scrolling, zooming surface for a whole PDF. Pages keep their real proportions (the view never stretches a page) and are
 * always as wide as the screen ([PdfLayoutMath]); there is no layout choice. Pixels come from tiles rendered on demand at the
 * current zoom, so memory stays bounded however far the user zooms. Search hits and the text selection are drawn transiently on top.
 *
 * Page sizes arrive progressively (see [PdfPageProvider.measure]): the view starts with an estimate for every page and the render
 * thread corrects it page by page, nearest first. Each correction re-lays out the pages and puts the reader's position back on
 * the page they were reading, so nothing visible jumps.
 *
 * Chrome floats over the document instead of shrinking it: [contentInsetTop] / [contentInsetBottom] leave room above the first and
 * below the last page for bars that cover the view, so showing or hiding them never resizes the view, re-lays out the pages or
 * discards a rendered tile. The view also draws its own fast-scroll handle and the selection handles.
 */
class PdfDocView(context: Context) : View(context) {

    var provider: PdfPageProvider? = null
        private set

    var onPageChanged: ((Int) -> Unit)? = null
    var onLink: ((PdfLink) -> Unit)? = null
    var onSelectionChanged: ((String?) -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onTapEmpty: (() -> Unit)? = null
    var onRenderError: ((Int) -> Unit)? = null
    var onNoTextLayer: (() -> Unit)? = null

    /** Screen-space room (px) kept free above the first page and below the last one for bars that float over this view. */
    var contentInsetTop = 0
        set(value) { if (field != value) { field = value; clamp(); invalidate(); scheduleTiles() } }
    var contentInsetBottom = 0
        set(value) { if (field != value) { field = value; clamp(); invalidate(); scheduleTiles() } }

    /** Colours supplied by the host's theme. */
    var thumbColor: Int = 0xFF8A8A8A.toInt()
    var handleColor: Int = 0xFF0DDC96.toInt()
    /** The page indicator beside the scroll handle: a raised chip in the app's surface colours, readable over white pages and dark backdrops. */
    var indicatorFill: Int = 0xFF1A1A1A.toInt()
    var indicatorText: Int = 0xFFFFFFFF.toInt()

    var zoom = 1f
        private set

    private val density = resources.displayMetrics.density
    private val margin = 8f * density
    private val gap = 10f * density
    private val handler = Handler(Looper.getMainLooper())

    // layout at zoom = 1, in px (see PdfLayoutMath)
    private var tops = FloatArray(0)
    private var dispW = FloatArray(0)
    private var dispH = FloatArray(0)
    private var scales = FloatArray(0)   // px per point at zoom 1
    private var contentW = 0f
    private var contentH = 0f
    private var layoutModel: PdfLayoutMath.Layout? = null

    private var scrollXf = 0f
    private var scrollYf = 0f
    private val scroller = OverScroller(context)
    @Volatile private var lastReportedPage = -1
    private var pendingState: PdfViewState? = null

    private val paper = Paint().apply { color = Color.WHITE }
    private val shadow = Paint().apply { color = 0x33000000; isAntiAlias = false }
    private val bitmapPaint = Paint().apply { isFilterBitmap = true }
    private val searchPaint = Paint().apply { color = context.getColor(R.color.uv_search_hit) }
    private val currentSearchPaint = Paint().apply { color = 0x99FF9800.toInt() }
    // Selection uses the same selected-text colour as editable fields and other themed controls.
    private val selectionPaint = Paint().apply { color = context.getColor(R.color.uv_selection) }
    private val thumbPaint = Paint().apply { isAntiAlias = true }
    private val handlePaint = Paint().apply { isAntiAlias = true }

    // ---- caches and render worker ---------------------------------------------------------------------------

    private class TileKey(val page: Int, val bucket: Int, val tx: Int, val ty: Int) {
        override fun equals(other: Any?) = other is TileKey && other.page == page && other.bucket == bucket && other.tx == tx && other.ty == ty
        override fun hashCode() = ((page * 31 + bucket) * 31 + tx) * 31 + ty
    }

    private val tileBytes: Int = (Runtime.getRuntime().maxMemory() / 6L).coerceIn(24L * 1024 * 1024, 96L * 1024 * 1024).toInt()
    private val tiles = object : LruCache<TileKey, Bitmap>(tileBytes) {
        override fun sizeOf(key: TileKey, value: Bitmap) = value.byteCount
    }
    private val baseCache = object : LruCache<Int, Bitmap>((tileBytes / 2)) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }

    private val lock = Object()
    private var wanted: List<Any> = emptyList()   // TileKey or Int (base page)
    private var wantedSet: HashSet<Any> = HashSet()
    /** Pages around the screen whose previews are worth keeping when they arrive; anything further is stale by the time it is drawn. */
    @Volatile private var usefulFirst = 0
    @Volatile private var usefulLast = -1
    private val oomAttempts = HashMap<Any, Int>()

    /** Renders thrown away because the reader had already moved on; for diagnostics and tests. */
    @Volatile var discardedStale = 0
        private set
    private val failed = HashSet<Any>()
    @Volatile private var released = false
    private var worker: Thread? = null

    private val textExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "uv-pdf-text").apply { isDaemon = true } }
    private val textCache = HashMap<Int, PdfPageText?>()
    private val linkCache = HashMap<Int, List<PdfLink>>()
    private val textLoading = HashSet<Int>()

    // ---- search / selection overlay ---------------------------------------------------------------------------

    private var highlights: Map<Int, List<PdfRect>> = emptyMap()
    private var currentHighlightPage = -1
    private var currentHighlightRect: PdfRect? = null

    private var selPage = -1
    private var selStart = -1
    private var selEnd = -1   // inclusive char indices, selStart <= selEnd after normalisation
    private var selAnchor = -1       // first char of the word the long-press started on
    private var selAnchorEnd = -1    // last char of that word
    private var selecting = false

    // ---- public API -------------------------------------------------------------------------------------------

    fun attach(p: PdfPageProvider) {
        provider = p
        p.setSizesListener { noteSizesChanged() }
        worker = Thread({ renderLoop() }, "uv-pdf-render").apply { isDaemon = true; start() }
        relayout()
    }

    fun release() {
        released = true
        synchronized(lock) { lock.notifyAll() }
        worker?.interrupt()
        provider?.setSizesListener(null)
        zoomAnimator?.cancel()
        handler.removeCallbacks(sizesRunnable); handler.removeCallbacks(scheduleRunnable)
        textExecutor.shutdownNow()
        tiles.evictAll(); baseCache.evictAll()
    }

    fun state(): PdfViewState {
        val p = provider ?: return PdfViewState(0, 0f, 0.5f, 1f)
        if (p.pageCount == 0 || tops.isEmpty()) return PdfViewState(0, 0f, 0.5f, 1f)
        val page = pageAtContentY(scrollYf / zoom)
        val h = dispH[page].coerceAtLeast(1f)
        val frac = ((scrollYf / zoom - tops[page]) / h).coerceIn(0f, 1f)
        val maxX = max(0f, contentW * zoom - width)
        val xf = if (maxX <= 0f) 0.5f else (scrollXf / maxX).coerceIn(0f, 1f)
        return PdfViewState(page, frac, xf, zoom)
    }

    fun restore(s: PdfViewState) {
        if (width == 0 || height == 0 || tops.isEmpty()) { pendingState = s; return }
        zoom = s.zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val page = s.page.coerceIn(0, tops.size - 1)
        scrollYf = (tops[page] + s.yFraction * dispH[page]) * zoom
        val maxX = max(0f, contentW * zoom - width)
        scrollXf = maxX * s.xFraction
        clamp(); onViewportChanged(); invalidate()
    }

    /** Height of the part of the view not covered by the floating bars. */
    private val bandHeight: Float get() = max(1f, (height - contentInsetTop - contentInsetBottom).toFloat())

    fun currentPage(): Int =
        if (tops.isEmpty() || contentH * zoom <= bandHeight) 0   // everything is on screen: the first page is "where the reader is"
        else pageAtContentY((scrollYf + bandHeight / 2f) / zoom)

    fun scrollToPage(page: Int, yFractionInPage: Float = 0f) {
        if (tops.isEmpty()) return
        val p = page.coerceIn(0, tops.size - 1)
        scroller.forceFinished(true)
        scrollYf = (tops[p] + yFractionInPage * dispH[p] - gap / 2f) * zoom
        clamp(); onViewportChanged(); invalidate()
    }

    /** Scrolls so that [rect] (display points of [page]) is comfortably visible. */
    fun scrollToRect(page: Int, rect: PdfRect) {
        if (tops.isEmpty()) return
        val p = page.coerceIn(0, tops.size - 1)
        val s = scales[p] * zoom
        val pageTop = tops[p] * zoom
        val y = pageTop + rect.top * s
        val x = rect.left * s + (contentW * zoom - dispW[p] * zoom) / 2f
        scroller.forceFinished(true)
        val band = bandHeight
        if (y < scrollYf + band * 0.15f || y + rect.height * s > scrollYf + band * 0.85f) scrollYf = y - band * 0.3f
        if (contentW * zoom > width && (x < scrollXf || x + rect.width * s > scrollXf + width)) scrollXf = x - width * 0.2f
        clamp(); onViewportChanged(); invalidate()
    }

    fun setHighlights(all: Map<Int, List<PdfRect>>, currentPage: Int, current: PdfRect?) {
        highlights = all; currentHighlightPage = currentPage; currentHighlightRect = current
        invalidate()
    }

    fun clearHighlights() = setHighlights(emptyMap(), -1, null)

    /** Zoom in or out around the centre of the visible area. [factor] > 1 zooms in. */
    fun zoomBy(factor: Float) = animateZoomTo(zoom * factor, width / 2f, contentInsetTop + bandHeight / 2f)

    /** Back to the layout's own scale. */
    fun resetZoom() = animateZoomTo(1f, width / 2f, contentInsetTop + bandHeight / 2f)

    private var zoomAnimator: ValueAnimator? = null
    private var animatingZoom = false
    private var pinching = false

    /** True while a pinch or a zoom animation is moving: the content is stretched from what is cached and nothing new is rendered. */
    private val zooming: Boolean get() = pinching || animatingZoom

    /** A smooth, decelerating zoom around ([fx], [fy]); any touch takes over from it. */
    private fun animateZoomTo(target: Float, fx: Float, fy: Float) {
        val to = target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val from = zoom
        zoomAnimator?.cancel()
        scroller.forceFinished(true)
        if (abs(to - from) < 0.001f || released) { endZoomGesture(); return }
        animatingZoom = true
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ZOOM_ANIM_MS
            // The "emphasised decelerate" curve of the system: quick off the finger, long soft landing.
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            // Zoom is multiplicative, so interpolate its logarithm: the motion looks even instead of rushing at the start.
            addUpdateListener { zoomAround(from * (to / from).pow(it.animatedFraction), fx, fy, overshoot = true) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (zoomAnimator === animation) { animatingZoom = false; if (!pinching) endZoomGesture() }
                }
            })
            start()
        }
    }

    /** A pinch or animation finished: ask for the sharp tiles of where the reader ended up. */
    private fun endZoomGesture() {
        if (released) return
        handler.removeCallbacks(scheduleRunnable)
        scheduled = false
        scheduleTiles()
        invalidate()
    }

    /** Bounds (screen px) of the selected text, for the floating action toolbar. Null without a selection. */
    fun selectionBounds(): RectF? {
        if (!hasSelection() || selPage !in tops.indices) return null
        val t = textCache[selPage] ?: return null
        val rects = t.rectsFor(min(selStart, selEnd), max(selStart, selEnd) + 1)
        if (rects.isEmpty()) return null
        val r = pageRect(selPage)
        val eff = scales[selPage] * zoom
        val out = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (h in rects) {
            out.left = min(out.left, r.left + h.left * eff); out.top = min(out.top, r.top + h.top * eff)
            out.right = max(out.right, r.left + h.right * eff); out.bottom = max(out.bottom, r.top + h.bottom * eff)
        }
        return out
    }

    fun canZoomIn(): Boolean = zoom < MAX_ZOOM - 0.001f

    fun canZoomOut(): Boolean = zoom > MIN_ZOOM + 0.001f

    fun hasSelection() = selPage >= 0 && selStart >= 0

    fun selectedText(): String? {
        if (!hasSelection()) return null
        val t = textCache[selPage] ?: return null
        val a = min(selStart, selEnd).coerceIn(0, t.text.length)
        val b = (max(selStart, selEnd) + 1).coerceIn(0, t.text.length)
        return t.text.substring(a, b).trim().ifEmpty { null }
    }

    fun clearSelection() {
        if (selPage < 0 && selStart < 0) return
        selPage = -1; selStart = -1; selEnd = -1; selAnchor = -1; selAnchorEnd = -1; selecting = false
        onSelectionChanged?.invoke(null)
        invalidate()
    }

    /** Selects all text of the page nearest the centre of the view. Returns false if that page has no text layer. */
    fun selectAllOnPage(): Boolean {
        val page = currentPage()
        val t = textFor(page) ?: return false
        if (t.text.isEmpty()) return false
        selPage = page; selStart = 0; selEnd = t.text.length - 1
        onSelectionChanged?.invoke(selectedText()); invalidate()
        return true
    }

    /** Text of [page] if already extracted, otherwise starts extraction and returns null (the view invalidates when done). */
    fun textFor(page: Int): PdfPageText? {
        if (textCache.containsKey(page)) return textCache[page]
        loadTextAsync(page)
        return null
    }

    /** True once asynchronous extraction completed, including pages whose result has no text layer. */
    fun isTextLoaded(page: Int): Boolean = textCache.containsKey(page)

    /** True while extraction for this page is still in flight. */
    fun isTextLoading(page: Int): Boolean = page in textLoading

    // ---- layout -----------------------------------------------------------------------------------------------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val keep = if (tops.isNotEmpty() && oldw > 0) state() else pendingState
        relayout()
        if (keep != null) { pendingState = null; restore(keep) }
        else { clamp(); onViewportChanged() }
    }

    private fun relayout() {
        val p = provider ?: return
        val n = p.pageCount
        if (n == 0 || width == 0 || height == 0) return
        val widths = FloatArray(n)
        val heights = FloatArray(n)
        p.sizesInto(widths, heights)
        val l = PdfLayoutMath.layout(widths, heights, width.toFloat(), margin, gap)
        layoutModel = l
        tops = l.tops; dispW = l.dispW; dispH = l.dispH; scales = l.scales
        contentW = l.contentW
        contentH = l.contentH
        // Tiles are keyed by page, scale bucket and position in page points, so they stay valid across a relayout (rotation, a
        // page whose real size arrived): the old ones keep standing in until the new ones arrive instead of the page flashing blank.
        synchronized(lock) { failed.clear() }
    }

    // ---- progressive page sizes -----------------------------------------------------------------------------------

    private val sizesPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val sizesRunnable = Runnable { sizesPending.set(false); if (!released) onSizesChanged() }

    /** Render thread: some page's real size differs from the estimate. Coalesced, so a burst of pages causes one re-layout. */
    private fun noteSizesChanged() {
        if (sizesPending.compareAndSet(false, true)) handler.postDelayed(sizesRunnable, SIZES_COALESCE_MS)
    }

    /** Main thread. Re-lays out with the newly learned sizes and keeps the reader on the same page, the same fraction down it. */
    private fun onSizesChanged() {
        val old = layoutModel
        if (old == null || width == 0) { relayout(); return }
        val anchor = PdfLayoutMath.anchorOf(old, gap, scrollYf / zoom)
        scroller.forceFinished(true)
        relayout()
        val now = layoutModel ?: return
        scrollYf = PdfLayoutMath.offsetOf(now, anchor) * zoom
        clamp(); onViewportChanged(); invalidate()
    }

    private fun pageAtContentY(cy: Float): Int = PdfLayoutMath.pageAt(tops, gap, cy)

    private fun clamp() {
        val maxX = max(0f, contentW * zoom - width)
        val maxY = maxScrollY()
        scrollXf = scrollXf.coerceIn(0f, maxX)
        scrollYf = scrollYf.coerceIn(0f, maxY)
    }

    private fun maxScrollY(): Float = max(0f, contentH * zoom - bandHeight)

    private fun contentLeft(): Float = if (contentW * zoom < width) (width - contentW * zoom) / 2f else 0f

    /** When everything fits on screen (zoomed out, or a short document) the pages sit in the middle of the band instead of its top. */
    private fun contentTop(): Float = if (contentH * zoom < bandHeight) (bandHeight - contentH * zoom) / 2f else 0f

    private fun pageRect(i: Int): RectF {
        val z = zoom
        val x = contentLeft() - scrollXf + (contentW - dispW[i]) / 2f * z
        val y = tops[i] * z - scrollYf + contentInsetTop + contentTop()
        return RectF(x, y, x + dispW[i] * z, y + dispH[i] * z)
    }

    private fun visiblePages(): IntRange {
        if (tops.isEmpty()) return IntRange.EMPTY
        val off = scrollYf - contentInsetTop - contentTop()
        val first = pageAtContentY(off / zoom)
        val last = pageAtContentY((off + height) / zoom)
        return first..last
    }

    // ---- drawing ----------------------------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(pageBackdrop)
        val p = provider ?: return
        if (tops.isEmpty()) return
        val vis = visiblePages()
        for (i in vis) {
            val r = pageRect(i)
            if (r.bottom < 0 || r.top > height) continue
            canvas.drawRect(r.left + 2f, r.top + 2f, r.right + 2f, r.bottom + 2f, shadow)
            canvas.drawRect(r, paper)
            val base = baseCache.get(i)
            if (base != null) canvas.drawBitmap(base, null, r, bitmapPaint)
            drawTiles(canvas, i, r)
            drawOverlays(canvas, i, r)
        }
        drawSelectionHandles(canvas)
        drawEdgeEffects(canvas)
        drawThumb(canvas)
        if (scroller.computeScrollOffset()) {
            scrollXf = scroller.currX.toFloat(); scrollYf = scroller.currY.toFloat()
            clamp()
            // A fling that runs into either end of the document gives the same soft glow / stretch as any system list.
            val speed = scroller.currVelocity
            if (speed > FLING_ABSORB_MIN_PX_S && maxScrollY() > 0f) {
                if (scrollYf <= 0f) { edgeTop.onAbsorb(speed.toInt()); scroller.forceFinished(true) }
                else if (scrollYf >= maxScrollY()) { edgeBottom.onAbsorb(speed.toInt()); scroller.forceFinished(true) }
            }
            onViewportChanged(); postInvalidateOnAnimation()
        }
    }

    // ---- edge effects ---------------------------------------------------------------------------------------------

    private val edgeTop = EdgeEffect(context)
    private val edgeBottom = EdgeEffect(context)

    private fun drawEdgeEffects(canvas: Canvas) {
        var more = false
        val bandW = width
        val bandH = bandHeight.toInt()
        if (!edgeTop.isFinished) {
            canvas.save()
            canvas.translate(0f, contentInsetTop.toFloat())
            edgeTop.setSize(bandW, bandH)
            more = edgeTop.draw(canvas) or more
            canvas.restore()
        }
        if (!edgeBottom.isFinished) {
            canvas.save()
            canvas.translate(width.toFloat(), (height - contentInsetBottom).toFloat())
            canvas.rotate(180f)
            edgeBottom.setSize(bandW, bandH)
            more = edgeBottom.draw(canvas) or more
            canvas.restore()
        }
        if (more) postInvalidateOnAnimation()
    }

    private fun releaseEdges() {
        edgeTop.onRelease(); edgeBottom.onRelease()
        if (!edgeTop.isFinished || !edgeBottom.isFinished) postInvalidateOnAnimation()
    }

    private fun bucketFor(effectiveScale: Float): Int = (ln(effectiveScale.coerceAtLeast(0.05f).toDouble()) / ln(2.0) * 2.0).roundToInt()
    private fun scaleOfBucket(b: Int): Float = 2.0.pow(b / 2.0).toFloat()

    /**
     * Draws what is cached for [page]. Tiles of nearby zoom levels (still in the cache from before a pinch or a relayout) go down
     * first as stand-ins, the exact level last, so zooming sharpens in place instead of dropping to the blurry preview in between.
     */
    private fun drawTiles(canvas: Canvas, page: Int, r: RectF) {
        val eff = scales[page] * zoom
        val bucket = bucketFor(scales[page] * zoom.coerceIn(MIN_ZOOM, MAX_ZOOM))
        for (offset in STAND_IN_ORDER) drawBucket(canvas, page, r, eff, bucket + offset)
        drawBucket(canvas, page, r, eff, bucket)
    }

    private val tileSrc = Rect()
    private val tileDst = RectF()

    private fun drawBucket(canvas: Canvas, page: Int, r: RectF, eff: Float, bucket: Int) {
        val s = scaleOfBucket(bucket)
        val ptPerTile = TILE / s
        val pw = provider!!.pageWidth(page); val ph = provider!!.pageHeight(page)
        val vx0 = max(0f, (0f - r.left) / eff); val vy0 = max(0f, (0f - r.top) / eff)
        val vx1 = min(pw, (width - r.left) / eff); val vy1 = min(ph, (height - r.top) / eff)
        if (vx1 <= vx0 || vy1 <= vy0) return
        val tx0 = floor(vx0 / ptPerTile).toInt(); val tx1 = ceil(vx1 / ptPerTile).toInt() - 1
        val ty0 = floor(vy0 / ptPerTile).toInt(); val ty1 = ceil(vy1 / ptPerTile).toInt() - 1
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            val bmp = tiles.get(TileKey(page, bucket, tx, ty)) ?: continue
            val l = tx * ptPerTile; val t = ty * ptPerTile
            val wPt = bmp.width / s; val hPt = bmp.height / s
            tileDst.set(r.left + l * eff, r.top + t * eff, r.left + (l + wPt) * eff, r.top + (t + hPt) * eff)
            canvas.drawBitmap(bmp, null, tileDst, bitmapPaint)
        }
    }

    private fun drawOverlays(canvas: Canvas, page: Int, r: RectF) {
        val eff = scales[page] * zoom
        highlights[page]?.let { list ->
            for (h in list) {
                val paint = if (page == currentHighlightPage && h === currentHighlightRect) currentSearchPaint else searchPaint
                canvas.drawRect(r.left + h.left * eff, r.top + h.top * eff, r.left + h.right * eff, r.top + h.bottom * eff, paint)
            }
        }
        if (page == selPage && selStart >= 0) {
            val t = textCache[page] ?: return
            val a = min(selStart, selEnd); val b = max(selStart, selEnd) + 1
            for (h in t.rectsFor(a, b)) canvas.drawRect(r.left + h.left * eff, r.top + h.top * eff, r.left + h.right * eff, r.top + h.bottom * eff, selectionPaint)
        }
    }

    // ---- tile scheduling ----------------------------------------------------------------------------------------

    private fun onViewportChanged() {
        val page = currentPage()
        if (page != lastReportedPage) { lastReportedPage = page; onPageChanged?.invoke(page) }
        lastScrollAt = SystemClock.uptimeMillis()
        updateGestureExclusion()
        scheduleTiles()
    }

    private var scheduled = false
    private val scheduleRunnable = Runnable { scheduled = false; computeWanted() }
    private fun scheduleTiles() {
        if (zooming) {
            // Every frame of a pinch moves the finish line: render once, after the fingers have settled.
            handler.removeCallbacks(scheduleRunnable)
            scheduled = true
            handler.postDelayed(scheduleRunnable, ZOOM_SETTLE_MS)
            return
        }
        if (scheduled) return
        scheduled = true
        handler.postDelayed(scheduleRunnable, 40)
    }

    private fun computeWanted() {
        val p = provider ?: return
        if (tops.isEmpty() || released) return
        val vis = visiblePages()
        val list = ArrayList<Pair<Float, Any>>()
        val centerY = contentInsetTop + bandHeight / 2f
        for (i in max(0, vis.first - 1)..min(tops.size - 1, vis.last + 1)) {
            val r = pageRect(i)
            val dist = abs((r.top + r.bottom) / 2f - centerY)
            val visible = i >= vis.first && i <= vis.last
            // Three tiers, each ordered by distance from the middle of the screen:
            //  1. previews of the pages on screen: cheap to render and they fill a page at once, so a fast scroll never shows white;
            //  2. the sharp tiles of those pages;
            //  3. previews of the pages just outside, so the next page is already there when it scrolls in.
            list.add((if (visible) dist else TIER_NEIGHBOUR_PREVIEW + dist) to i)
            if (!visible) continue
            val eff = scales[i] * zoom
            val bucket = bucketFor(scales[i] * zoom.coerceIn(MIN_ZOOM, MAX_ZOOM))
            val s = scaleOfBucket(bucket)
            val ptPerTile = TILE / s
            val pw = p.pageWidth(i); val ph = p.pageHeight(i)
            val vx0 = max(0f, (0f - r.left) / eff); val vy0 = max(0f, (0f - r.top) / eff)
            val vx1 = min(pw, (width - r.left) / eff); val vy1 = min(ph, (height - r.top) / eff)
            if (vx1 <= vx0 || vy1 <= vy0) continue
            for (ty in floor(vy0 / ptPerTile).toInt()..ceil(vy1 / ptPerTile).toInt() - 1)
                for (tx in floor(vx0 / ptPerTile).toInt()..ceil(vx1 / ptPerTile).toInt() - 1) {
                    val cx = r.left + (tx + 0.5f) * ptPerTile * eff; val cy = r.top + (ty + 0.5f) * ptPerTile * eff
                    list.add((TIER_TILE + abs(cx - width / 2f) + abs(cy - centerY)) to TileKey(i, bucket, tx, ty))
                }
        }
        list.sortBy { it.first }
        val nextWanted = list.map { it.second }
        usefulFirst = max(0, vis.first - USEFUL_PAGE_MARGIN)
        usefulLast = min(tops.size - 1, vis.last + USEFUL_PAGE_MARGIN)
        synchronized(lock) {
            wantedSet = nextWanted.toHashSet()
            // A transient render failure is retried when its page/tile leaves and later re-enters the wanted set.
            // Do not hot-loop on a failing tile while the user remains stationary.
            val previouslyWanted = wanted.toHashSet()
            nextWanted.forEach { if (it !in previouslyWanted) failed.remove(it) }
            wanted = nextWanted
            lock.notifyAll()
        }
    }

    private fun pageOf(job: Any): Int = when (job) { is TileKey -> job.page; is Int -> job; else -> 0 }

    /** True when some wanted tile or preview is still missing: the render loop prefers it to background size measuring. */
    private fun hasPendingWork(): Boolean = synchronized(lock) {
        for (w in wanted) {
            if (w in failed) continue
            val have = when (w) { is TileKey -> tiles.get(w) != null; is Int -> baseCache.get(w) != null; else -> true }
            if (!have) return true
        }
        false
    }

    /** Idle time: learn the real size of the pages nearest the reader, a few at a time, stopping the moment there is drawing to do. */
    private fun measureIdle(p: PdfPageProvider) {
        var changed = false
        val deadline = SystemClock.uptimeMillis() + IDLE_MEASURE_BUDGET_MS
        var done = 0
        while (!released && done < IDLE_MEASURE_BATCH && SystemClock.uptimeMillis() < deadline) {
            val page = p.nextUnmeasured(lastReportedPage.coerceAtLeast(0))
            if (page < 0) break
            if (p.measure(page)) changed = true
            done++
            if (hasPendingWork()) break
        }
        if (changed) noteSizesChanged()
    }

    /** A render result is worth keeping only if the reader can still use it: it is wanted now, or it is a nearby page's preview. */
    private fun stillUseful(job: Any): Boolean = when (job) {
        is Int -> job in usefulFirst..usefulLast
        else -> synchronized(lock) { job in wantedSet }
    }

    private fun renderLoop() {
        val p = provider ?: return
        while (!released) {
            var job: Any? = null
            var idle = false
            synchronized(lock) {
                for (w in wanted) {
                    if (w in failed) continue
                    val have = when (w) { is TileKey -> tiles.get(w) != null; is Int -> baseCache.get(w) != null; else -> true }
                    if (!have) { job = w; break }
                }
                if (job == null) {
                    idle = p.nextUnmeasured(lastReportedPage.coerceAtLeast(0)) >= 0
                    if (!idle) { try { lock.wait(500) } catch (_: InterruptedException) { return } }
                }
            }
            val j = job
            if (j == null) {
                if (idle) try { measureIdle(p) } catch (_: Exception) { }
                continue
            }
            try {
                // A page's real size is learned right before it is drawn; the open page then serves the render that follows.
                val pg = pageOf(j)
                if (!p.isSizeKnown(pg)) {
                    if (p.measure(pg)) noteSizesChanged()
                    // Still unknown (the session is closing): park the piece instead of spinning on it.
                    if (!p.isSizeKnown(pg)) synchronized(lock) { failed.add(j) }
                    continue
                }
                when (j) {
                    is Int -> {
                        val pw = p.pageWidth(j); val ph = p.pageHeight(j)
                        val scale = min(BASE_WIDTH / pw.coerceAtLeast(1f), BASE_MAX_HEIGHT / ph.coerceAtLeast(1f))
                        val bmp = p.renderRegion(j, scale, 0, 0, max(1, (pw * scale).roundToInt()), max(1, (ph * scale).roundToInt()))
                        if (bmp == null) { synchronized(lock) { failed.add(j) }; post { onRenderError?.invoke(j) } }
                        else if (stillUseful(j)) baseCache.put(j, bmp)
                        else discardedStale++
                    }
                    is TileKey -> {
                        val s = scaleOfBucket(j.bucket)
                        val pw = p.pageWidth(j.page); val ph = p.pageHeight(j.page)
                        val left = j.tx * TILE; val top = j.ty * TILE
                        val w = min(TILE.toFloat(), pw * s - left).roundToInt(); val h = min(TILE.toFloat(), ph * s - top).roundToInt()
                        if (w > 0 && h > 0) {
                            val bmp = p.renderRegion(j.page, s, left, top, w, h)
                            if (bmp == null) synchronized(lock) { failed.add(j) }
                            else if (stillUseful(j)) tiles.put(j, bmp)
                            else discardedStale++
                        } else synchronized(lock) { failed.add(j) }
                    }
                }
                synchronized(oomAttempts) { oomAttempts.remove(j) }
            } catch (_: OutOfMemoryError) {
                recoverFromOom(j)
            } catch (_: Exception) {
                synchronized(lock) { failed.add(j) }
            }
            if (!released) postInvalidate()
        }
    }

    /**
     * Out of memory while rendering: give memory back (previews and half of the tile cache, farthest-used first) and try the
     * same piece again shortly instead of giving up on it for good. Only a piece that fails repeatedly is parked until the reader
     * moves.
     */
    private fun recoverFromOom(job: Any) {
        baseCache.evictAll()
        tiles.trimToSize(tileBytes / 3)
        val tries = synchronized(oomAttempts) { (oomAttempts[job] ?: 0) + 1 }
        synchronized(oomAttempts) { oomAttempts[job] = tries }
        if (tries > OOM_RETRIES) synchronized(lock) { failed.add(job) }
        else try { Thread.sleep(OOM_BACKOFF_MS) } catch (_: InterruptedException) { }
    }

    private fun post(r: () -> Unit) { handler.post { if (!released) r() } }

    // ---- text loading ---------------------------------------------------------------------------------------------

    private fun loadTextAsync(page: Int) {
        val p = provider ?: return
        if (!textLoading.add(page)) return
        textExecutor.execute {
            val t = try { p.textOf(page) } catch (_: Exception) { null }
            val links = try { p.linksOf(page) } catch (_: Exception) { emptyList() }
            post {
                textLoading.remove(page)
                textCache[page] = t
                linkCache[page] = links
                pendingLongPress?.let { (pg, x, y) ->
                    if (pg == page) {
                        pendingLongPress = null
                        // Text extraction may finish after ACTION_UP. In that case complete a normal selection
                        // and surface its copy/share actions instead of waiting for a second gesture.
                        beginSelectionAt(pg, x, y, allowDrag = touchActive)
                    }
                }
                invalidate()
            }
        }
    }

    // ---- touch --------------------------------------------------------------------------------------------------

    private var pendingLongPress: Triple<Int, Float, Float>? = null
    private var touchActive = false

    private var pinchFx = 0f
    private var pinchFy = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            zoomAnimator?.cancel(); scroller.forceFinished(true)
            pinching = true
            pinchFx = d.focusX; pinchFy = d.focusY
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            var f = d.scaleFactor
            // Past a limit the content resists, then springs back when the fingers lift (see onScaleEnd).
            if ((zoom >= MAX_ZOOM && f > 1f) || (zoom <= MIN_ZOOM && f < 1f)) f = f.pow(RUBBER_BAND)
            // The point that was under the fingers' centre stays under it as the centre moves, so a pinch also pans.
            zoomAround(zoom * f, pinchFx, pinchFy, d.focusX, d.focusY, overshoot = true)
            pinchFx = d.focusX; pinchFy = d.focusY
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            pinching = false
            val settled = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
            if (abs(settled - zoom) > 0.001f) animateZoomTo(settled, d.focusX, d.focusY) else endZoomGesture()
        }
    }).apply {
        // Double-tap is a zoom toggle and long-press is text selection; a one-finger "quick scale" would fight both.
        isQuickScaleEnabled = false
        isStylusScaleEnabled = false
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { zoomAnimator?.cancel(); scroller.forceFinished(true); return true }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (selecting || pendingLongPress != null || scaleDetector.isInProgress) return true
            scrollXf += dx; scrollYf += dy
            // Dragging past the first or last page pulls the system edge effect instead of stopping dead.
            val maxY = maxScrollY()
            if (scrollYf < 0f && dy < 0f) edgeTop.onPull(-dy / bandHeight, (e2.x / width).coerceIn(0f, 1f))
            else if (scrollYf > maxY && dy > 0f) edgeBottom.onPull(dy / bandHeight, 1f - (e2.x / width).coerceIn(0f, 1f))
            clamp(); onViewportChanged(); invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (selecting) return false
            scroller.fling(scrollXf.toInt(), scrollYf.toInt(), (-vx).toInt(), (-vy).toInt(), 0, max(0f, contentW * zoom - width).toInt(), 0, maxScrollY().toInt())
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            // Zoomed in or out: back to fit-width. At fit-width: in, on the spot that was tapped.
            if (zoom < 0.95f || zoom > 1.05f) animateZoomTo(1f, e.x, e.y) else animateZoomTo(DOUBLE_TAP_ZOOM, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (hasSelection()) { clearSelection(); return true }
            val hit = hitTest(e.x, e.y)
            if (hit != null) {
                val link = linkCache[hit.first]?.firstOrNull { it.rect.contains(hit.second, hit.third) }
                if (link != null) { onLink?.invoke(link); return true }
                if (!linkCache.containsKey(hit.first)) loadTextAsync(hit.first)
            }
            onTapEmpty?.invoke()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val hit = hitTest(e.x, e.y) ?: return
            if (textCache.containsKey(hit.first) && textCache[hit.first] == null) { onNoTextLayer?.invoke(); return }
            val t = textFor(hit.first)
            if (t == null) { pendingLongPress = Triple(hit.first, hit.second, hit.third); return }
            beginSelectionAt(hit.first, hit.second, hit.third)
        }
    })

    private fun beginSelectionAt(page: Int, px: Float, py: Float, allowDrag: Boolean = true) {
        val t = textCache[page] ?: return
        // Do not select a far-away character if the long press landed in a blank area.
        val idx = t.nearestChar(px, py, SELECTION_HIT_RADIUS_PT)
        if (idx < 0) return
        val word = t.wordAt(idx)
        selPage = page
        selAnchor = word?.first ?: idx
        selAnchorEnd = word?.last ?: idx
        selStart = selAnchor; selEnd = selAnchorEnd
        selecting = allowDrag
        if (allowDrag) {
            parent?.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        } else {
            onSelectionChanged?.invoke(selectedText())
        }
        invalidate()
    }

    /** (page, x in points, y in points) under the screen position, or null if between pages. */
    private fun hitTest(sx: Float, sy: Float): Triple<Int, Float, Float>? {
        if (tops.isEmpty()) return null
        for (i in visiblePages()) {
            val r = pageRect(i)
            if (sx >= r.left && sx <= r.right && sy >= r.top && sy <= r.bottom) {
                val eff = scales[i] * zoom
                return Triple(i, (sx - r.left) / eff, (sy - r.top) / eff)
            }
        }
        return null
    }

    /**
     * Zooms to [target], keeping the content point that is under ([fx], [fy]) now under ([toFx], [toFy]) afterwards; they differ
     * when the centre of a pinch moves. With [overshoot] the zoom may pass the limits a little (the pinch's rubber band).
     */
    private fun zoomAround(target: Float, fx: Float, fy: Float, toFx: Float = fx, toFy: Float = fy, overshoot: Boolean = false) {
        val next = if (overshoot) target.coerceIn(SOFT_MIN_ZOOM, SOFT_MAX_ZOOM) else target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (abs(next - zoom) < 0.0001f && toFx == fx && toFy == fy) return
        val cx = (scrollXf + fx - contentLeft()) / zoom
        val cy = (scrollYf + (fy - contentInsetTop) - contentTop()) / zoom
        zoom = next
        scrollXf = cx * zoom - toFx + contentLeft()
        scrollYf = cy * zoom - (toFy - contentInsetTop) + contentTop()
        clamp(); onViewportChanged(); onZoomChanged?.invoke(zoom); invalidate()
    }

    /** An assistive-service "click" is the same as a tap on empty page: it shows or hides the controls. */
    override fun performClick(): Boolean {
        onTapEmpty?.invoke()
        return super.performClick()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchActive = true; pendingLongPress = null
                if (startThumbDrag(event) || startHandleDrag(event)) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touchActive = false; releaseEdges() }
        }
        if (thumbDragging) { dragThumb(event); return true }
        if (handleDrag != 0) { dragHandle(event); return true }
        if (selecting && event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1) {
            val hit = hitTest(event.x, event.y)
            if (hit != null && hit.first == selPage) {
                val t = textCache[selPage] ?: return true
                val idx = t.nearestChar(hit.second, hit.third, SELECTION_DRAG_RADIUS_PT)
                if (idx >= 0) {
                    val w = t.wordAt(idx)
                    if (idx > selAnchorEnd) { selStart = selAnchor; selEnd = w?.last ?: idx }
                    else if (idx < selAnchor) { selStart = w?.first ?: idx; selEnd = selAnchorEnd }
                    else { selStart = selAnchor; selEnd = selAnchorEnd }
                    invalidate()
                }
            }
            return true
        }
        val up = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (up) {
            parent?.requestDisallowInterceptTouchEvent(false)
            if (selecting) { selecting = false; onSelectionChanged?.invoke(selectedText()) }
            // Keep a pending long-press until asynchronous extraction completes. A new ACTION_DOWN cancels it.
            if (event.actionMasked == MotionEvent.ACTION_CANCEL) pendingLongPress = null
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val page = bandHeight * 0.9f
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> scrollYf += page
            KeyEvent.KEYCODE_PAGE_UP -> scrollYf -= page
            KeyEvent.KEYCODE_DPAD_DOWN -> scrollYf += height * 0.1f
            KeyEvent.KEYCODE_DPAD_UP -> scrollYf -= height * 0.1f
            KeyEvent.KEYCODE_DPAD_RIGHT -> scrollXf += width * 0.1f
            KeyEvent.KEYCODE_DPAD_LEFT -> scrollXf -= width * 0.1f
            KeyEvent.KEYCODE_MOVE_HOME -> scrollYf = 0f
            KeyEvent.KEYCODE_MOVE_END -> scrollYf = maxScrollY()
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> { zoomBy(1.25f); return true }
            KeyEvent.KEYCODE_MINUS -> { zoomBy(1f / 1.25f); return true }
            else -> return super.onKeyDown(keyCode, event)
        }
        clamp(); onViewportChanged(); invalidate()
        return true
    }

    // ---- fast-scroll handle -----------------------------------------------------------------------------------

    private var lastScrollAt = 0L
    private var thumbDragging = false

    /** 0..1: fully visible while scrolling or dragged, then fades. Zero when the document fits in a couple of screens. */
    private fun thumbAlpha(): Float {
        if (tops.isEmpty() || contentH * zoom < bandHeight * THUMB_MIN_SCREENS) return 0f
        if (thumbDragging) return 1f
        val idle = SystemClock.uptimeMillis() - lastScrollAt
        return when {
            idle < THUMB_HOLD_MS -> 1f
            idle < THUMB_HOLD_MS + THUMB_FADE_MS -> 1f - (idle - THUMB_HOLD_MS) / THUMB_FADE_MS.toFloat()
            else -> 0f
        }
    }

    private fun thumbHeight() = THUMB_HEIGHT_DP * density

    private fun thumbTrack(): Pair<Float, Float> {
        val pad = 6f * density
        val top = contentInsetTop + pad
        val bottom = height - contentInsetBottom - pad
        return top to max(top + thumbHeight(), bottom)
    }

    private fun thumbTop(): Float {
        val (top, bottom) = thumbTrack()
        val range = maxScrollY()
        val f = if (range <= 0f) 0f else (scrollYf / range).coerceIn(0f, 1f)
        return top + f * (bottom - top - thumbHeight())
    }

    private val indicatorPaint = Paint().apply { isAntiAlias = true }
    private val indicatorTextPaint = Paint().apply {
        isAntiAlias = true
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val indicatorRect = RectF()

    private fun drawThumb(canvas: Canvas) {
        val a = thumbAlpha()
        if (a <= 0.01f) {
            if (exclusionActive) clearGestureExclusion()
            return
        }
        val w = (if (thumbDragging) 8f else 4f) * density
        val right = width - 3f * density
        val top = thumbTop()
        thumbPaint.color = withAlpha(thumbColor, a)
        canvas.drawRoundRect(right - w, top, right, top + thumbHeight(), w / 2f, w / 2f, thumbPaint)
        drawPageIndicator(canvas, a, top, right - w)
        if (!thumbDragging) postInvalidateOnAnimation()   // keep animating until it has faded out
    }

    /**
     * "12 / 345" beside the handle while it is visible: it rides along with the handle (never fixed at the bottom of the screen),
     * uses the app's surface colours with a soft shadow so it reads over a white page and a dark backdrop alike, and fades with
     * the handle. It is purely visual: touches pass through it to the document.
     */
    private fun drawPageIndicator(canvas: Canvas, alpha: Float, thumbTop: Float, thumbLeft: Float) {
        val total = provider?.pageCount ?: return
        if (total <= 1) return
        val label = "${currentPage() + 1} / $total"
        indicatorTextPaint.textSize = 14f * density
        indicatorTextPaint.color = withAlpha(indicatorText, alpha)
        val textW = indicatorTextPaint.measureText(label)
        val padX = 14f * density
        val boxW = textW + 2 * padX
        val boxH = 34f * density
        val gapToThumb = 12f * density
        val minTop = contentInsetTop + 6f * density
        val maxTop = (height - contentInsetBottom - boxH - 6f * density).coerceAtLeast(minTop)
        val boxTop = (thumbTop + thumbHeight() / 2f - boxH / 2f).coerceIn(minTop, maxTop)
        val boxRight = thumbLeft - gapToThumb
        indicatorRect.set(boxRight - boxW, boxTop, boxRight, boxTop + boxH)
        indicatorPaint.color = withAlpha(indicatorFill, alpha)
        indicatorPaint.setShadowLayer(6f * density, 0f, 2f * density, withAlpha(0x66000000, alpha))
        canvas.drawRoundRect(indicatorRect, boxH / 2f, boxH / 2f, indicatorPaint)
        indicatorPaint.clearShadowLayer()
        val baseline = indicatorRect.centerY() - (indicatorTextPaint.descent() + indicatorTextPaint.ascent()) / 2f
        canvas.drawText(label, indicatorRect.centerX(), baseline, indicatorTextPaint)
    }

    private fun withAlpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or (((color ushr 24) * a).toInt().coerceIn(0, 255) shl 24)

    // ---- system back-gesture exclusion -------------------------------------------------------------------------

    private val exclusionRect = Rect()
    private var exclusionActive = false

    /**
     * The handle sits at the screen edge where Android's back gesture starts. While the handle is on screen, that strip (just the
     * handle's height) is excluded from the system gesture so dragging it never turns into Back. Cleared again when it fades.
     */
    private fun updateGestureExclusion() {
        if (android.os.Build.VERSION.SDK_INT < 29 || width == 0) return
        if (thumbAlpha() < 0.05f) { if (exclusionActive) clearGestureExclusion(); return }
        val top = thumbTop() - 14f * density
        exclusionRect.set((width - THUMB_GRAB_DP * density).toInt(), top.toInt().coerceAtLeast(0), width, (top + thumbHeight() + 28f * density).toInt().coerceAtMost(height))
        systemGestureExclusionRects = listOf(exclusionRect)
        exclusionActive = true
    }

    private fun clearGestureExclusion() {
        if (android.os.Build.VERSION.SDK_INT >= 29) systemGestureExclusionRects = emptyList()
        exclusionActive = false
    }

    private fun startThumbDrag(e: MotionEvent): Boolean {
        if (thumbAlpha() < 0.05f || e.x < width - THUMB_GRAB_DP * density) return false
        val top = thumbTop()
        val slop = 14f * density
        if (e.y < top - slop || e.y > top + thumbHeight() + slop) return false
        thumbDragging = true
        zoomAnimator?.cancel(); scroller.forceFinished(true)
        parent?.requestDisallowInterceptTouchEvent(true)
        invalidate()
        return true
    }

    private fun dragThumb(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val (top, bottom) = thumbTrack()
                val usable = max(1f, bottom - top - thumbHeight())
                val f = ((e.y - top - thumbHeight() / 2f) / usable).coerceIn(0f, 1f)
                scrollYf = f * maxScrollY()
                clamp(); onViewportChanged(); invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                thumbDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                lastScrollAt = SystemClock.uptimeMillis()
                invalidate()
            }
        }
    }

    // ---- selection handles --------------------------------------------------------------------------------------

    private var handleDrag = 0   // 0 none, 1 start handle, 2 end handle

    /** Screen position of the start (1) or end (2) handle's anchor: the bottom edge of the first / last selected character. */
    private fun handleAnchor(which: Int): Pair<Float, Float>? {
        if (!hasSelection() || selecting || selPage !in tops.indices) return null
        val t = textCache[selPage] ?: return null
        val a = min(selStart, selEnd); val b = max(selStart, selEnd) + 1
        val rects = t.rectsFor(a, b)
        if (rects.isEmpty()) return null
        val r = pageRect(selPage)
        val eff = scales[selPage] * zoom
        return if (which == 1) (r.left + rects.first().left * eff) to (r.top + rects.first().bottom * eff)
        else (r.left + rects.last().right * eff) to (r.top + rects.last().bottom * eff)
    }

    private fun drawSelectionHandles(canvas: Canvas) {
        handlePaint.color = handleColor
        val radius = HANDLE_RADIUS_DP * density
        for (which in 1..2) {
            val (x, y) = handleAnchor(which) ?: continue
            if (y < contentInsetTop - radius || y > height) continue
            canvas.drawRect(x - 1f * density, y, x + 1f * density, y + radius * 0.6f, handlePaint)
            canvas.drawCircle(x, y + radius * 1.4f, radius, handlePaint)
        }
    }

    private fun startHandleDrag(e: MotionEvent): Boolean {
        val reach = HANDLE_REACH_DP * density
        val radius = HANDLE_RADIUS_DP * density
        var best = 0
        var bestDistance = reach
        for (which in 1..2) {
            val (x, y) = handleAnchor(which) ?: continue
            val d = Math.hypot((e.x - x).toDouble(), (e.y - (y + radius * 1.4f)).toDouble()).toFloat()
            if (d <= bestDistance) { best = which; bestDistance = d }
        }
        if (best == 0) return false
        // Normalise so the start index is never after the end index while a handle moves.
        val lo = min(selStart, selEnd); val hi = max(selStart, selEnd)
        selStart = lo; selEnd = hi
        handleDrag = best
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    private fun dragHandle(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                // Aim a little above the finger so the handle does not hide the character being selected.
                val hit = hitTest(e.x, e.y - HANDLE_AIM_DP * density)
                if (hit != null && hit.first == selPage) {
                    val t = textCache[selPage] ?: return
                    val idx = t.nearestChar(hit.second, hit.third, SELECTION_DRAG_RADIUS_PT)
                    if (idx >= 0) {
                        if (handleDrag == 1) selStart = min(idx, selEnd) else selEnd = max(idx, selStart)
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handleDrag = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                onSelectionChanged?.invoke(selectedText())
                invalidate()
            }
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    // ---- accessibility: the scroll handle and page-by-page navigation without touch gestures ----------------------

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.ScrollView"
        val total = provider?.pageCount ?: 0
        if (total > 1) {
            info.isScrollable = true
            // Swipe-with-two-fingers and the screen reader's own scroll actions move by one screenful, like the page-down key.
            info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
        when (action) {
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> scrollByScreen(1)
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> scrollByScreen(-1)
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return true
    }

    private fun scrollByScreen(direction: Int) {
        scroller.forceFinished(true)
        scrollYf += direction * bandHeight * 0.9f
        clamp(); onViewportChanged(); invalidate()
    }

    /** Backdrop behind pages; the host sets it from the theme. Pages themselves are never tinted. */
    var pageBackdrop: Int = 0xFF000000.toInt()
        set(value) { field = value; invalidate() }

    companion object {
        /** Zooming out past fit-width is allowed down to half of it: the pages sit centred on the backdrop, like the Google PDF viewer. */
        const val MIN_ZOOM = 0.5f
        const val MAX_ZOOM = 8f
        /** How far a pinch may stretch past the limits before it stops following the fingers; it springs back on release. */
        private const val SOFT_MIN_ZOOM = 0.4f
        private const val SOFT_MAX_ZOOM = 10f
        /** Resistance past a limit: the pinch factor is raised to this power, so the content follows the fingers only part of the way. */
        private const val RUBBER_BAND = 0.45f
        private const val ZOOM_ANIM_MS = 260L
        /** Sharp tiles are not rendered while a pinch or a zoom animation is moving; this long after it stops they are asked for. */
        private const val ZOOM_SETTLE_MS = 120L
        private const val TILE = 512
        private const val BASE_WIDTH = 560f
        private const val BASE_MAX_HEIGHT = 900f
        private const val TIER_TILE = 1_000_000f
        private const val TIER_NEIGHBOUR_PREVIEW = 2_000_000f
        /** Zoom levels (half-octave buckets) drawn as stand-ins beneath the exact one, lowest quality first. */
        private val STAND_IN_ORDER = intArrayOf(-2, -1, 2, 1)
        const val DOUBLE_TAP_ZOOM = 2.5f
        private const val FLING_ABSORB_MIN_PX_S = 700f
        private const val THUMB_MIN_SCREENS = 2.5f
        private const val THUMB_HEIGHT_DP = 48f
        /** Touch target of the scroll handle: 48 dp wide, however thin it is drawn. */
        private const val THUMB_GRAB_DP = 48f
        private const val THUMB_HOLD_MS = 1100L
        private const val THUMB_FADE_MS = 300L
        private const val HANDLE_RADIUS_DP = 8f
        private const val HANDLE_REACH_DP = 30f
        private const val HANDLE_AIM_DP = 30f
        private const val SELECTION_HIT_RADIUS_PT = 40f
        private const val SELECTION_DRAG_RADIUS_PT = 72f
        private const val SIZES_COALESCE_MS = 48L
        private const val IDLE_MEASURE_BATCH = 6
        private const val IDLE_MEASURE_BUDGET_MS = 24L
        private const val USEFUL_PAGE_MARGIN = 2
        private const val OOM_RETRIES = 2
        private const val OOM_BACKOFF_MS = 350L
    }
}
