package com.example.universalviewer.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import com.example.universalviewer.R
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
    /** Page size in points with rotation applied; must be stable for the lifetime of the document. */
    fun pageSize(page: Int): Pair<Float, Float>
    /** Renders the region (left, top, width, height) of [page] at [scale] pixels per point. May return null on failure/cancel. */
    fun renderRegion(page: Int, scale: Float, left: Int, top: Int, width: Int, height: Int): Bitmap?
    /** Text of the page (blocking, called off the UI thread), or null when the page has no usable text layer. */
    fun textOf(page: Int): PdfPageText?
    fun linksOf(page: Int): List<PdfLink>
}

/** Where the reader is: restorable across recreation, rotation and later opens. */
class PdfViewState(val page: Int, val yFraction: Float, val xFraction: Float, val zoom: Float)

/**
 * One scrolling, zooming surface for a whole PDF. Pages keep their real proportions (the view never stretches a page);
 * the layout mode only decides the common scale. Pixels come from tiles rendered on demand at the current zoom, so
 * memory stays bounded however far the user zooms. Search hits and the text selection are drawn transiently on top.
 */
class PdfDocView(context: Context) : View(context) {

    enum class Fit(val label: String) {
        RELATIVE("Relative page sizes"),
        WIDTH("Fit width"),
        PAGE("Fit page")
    }

    var provider: PdfPageProvider? = null
        private set

    var fit: Fit = Fit.RELATIVE
        set(value) { if (field != value) { val s = state(); field = value; relayout(); restore(PdfViewState(s.page, s.yFraction, 0.5f, 1f)) } }

    var onPageChanged: ((Int) -> Unit)? = null
    var onLink: ((PdfLink) -> Unit)? = null
    var onSelectionChanged: ((String?) -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onTapEmpty: (() -> Unit)? = null
    var onRenderError: ((Int) -> Unit)? = null
    var onNoTextLayer: (() -> Unit)? = null

    var zoom = 1f
        private set

    private val density = resources.displayMetrics.density
    private val margin = 8f * density
    private val gap = 10f * density
    private val handler = Handler(Looper.getMainLooper())

    // layout at zoom = 1, in px
    private var tops = FloatArray(0)
    private var dispW = FloatArray(0)
    private var dispH = FloatArray(0)
    private var scales = FloatArray(0)   // px per point at zoom 1
    private var contentW = 0f
    private var contentH = 0f

    private var scrollXf = 0f
    private var scrollYf = 0f
    private val scroller = OverScroller(context)
    private var lastReportedPage = -1
    private var pendingState: PdfViewState? = null

    private val paper = Paint().apply { color = Color.WHITE }
    private val shadow = Paint().apply { color = 0x33000000; isAntiAlias = false }
    private val bitmapPaint = Paint().apply { isFilterBitmap = true }
    private val searchPaint = Paint().apply { color = context.getColor(R.color.uv_search_hit) }
    private val currentSearchPaint = Paint().apply { color = 0x99FF9800.toInt() }
    // Selection uses the same selected-text colour as editable fields and other themed controls.
    private val selectionPaint = Paint().apply { color = context.getColor(R.color.uv_selection) }

    // ---- caches and render worker ---------------------------------------------------------------------------

    private class TileKey(val page: Int, val bucket: Int, val tx: Int, val ty: Int) {
        override fun equals(other: Any?) = other is TileKey && other.page == page && other.bucket == bucket && other.tx == tx && other.ty == ty
        override fun hashCode() = ((page * 31 + bucket) * 31 + tx) * 31 + ty
    }

    private val tileBytes: Int = (Runtime.getRuntime().maxMemory() / 6L).coerceIn(24L * 1024 * 1024, 96L * 1024 * 1024).toInt()
    private val tiles = object : LruCache<TileKey, Bitmap>(tileBytes) {
        override fun sizeOf(key: TileKey, value: Bitmap) = value.byteCount
    }
    private val baseCache = object : LruCache<Int, Bitmap>((tileBytes / 3)) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }

    private val lock = Object()
    private var wanted: List<Any> = emptyList()   // TileKey or Int (base page)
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
        worker = Thread({ renderLoop() }, "uv-pdf-render").apply { isDaemon = true; start() }
        relayout()
    }

    fun release() {
        released = true
        synchronized(lock) { lock.notifyAll() }
        worker?.interrupt()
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

    fun currentPage(): Int = if (tops.isEmpty()) 0 else pageAtContentY((scrollYf + height / 2f) / zoom)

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
        if (y < scrollYf + height * 0.15f || y + rect.height * s > scrollYf + height * 0.85f) scrollYf = y - height * 0.3f
        if (contentW * zoom > width && (x < scrollXf || x + rect.width * s > scrollXf + width)) scrollXf = x - width * 0.2f
        clamp(); onViewportChanged(); invalidate()
    }

    fun setHighlights(all: Map<Int, List<PdfRect>>, currentPage: Int, current: PdfRect?) {
        highlights = all; currentHighlightPage = currentPage; currentHighlightRect = current
        invalidate()
    }

    fun clearHighlights() = setHighlights(emptyMap(), -1, null)

    /** Zoom in or out around the centre of the view (toolbar / dock buttons). [factor] > 1 zooms in. */
    fun zoomBy(factor: Float) = zoomAround(zoom * factor, width / 2f, height / 2f)

    /** Back to the layout's own scale. */
    fun resetZoom() = zoomAround(1f, width / 2f, height / 2f)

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
        tops = FloatArray(n); dispW = FloatArray(n); dispH = FloatArray(n); scales = FloatArray(n)
        val sizes = List(n) { p.pageSize(it) }
        val availW = max(1f, width - 2 * margin)
        val availH = max(1f, height - 2 * margin)
        val computed = PdfLayoutMath.scales(sizes, availW, availH, when (fit) { Fit.RELATIVE -> PdfLayoutMath.RELATIVE; Fit.WIDTH -> PdfLayoutMath.WIDTH; Fit.PAGE -> PdfLayoutMath.PAGE })
        var y = gap
        var maxW = 0f
        for (i in 0 until n) {
            val (pw, ph) = sizes[i]
            val s = computed[i]
            scales[i] = s
            dispW[i] = pw * s
            dispH[i] = ph * s
            tops[i] = y
            y += dispH[i] + gap
            maxW = max(maxW, dispW[i] + 2 * margin)
        }
        contentW = max(width.toFloat(), maxW)
        contentH = y
        tiles.evictAll()
        synchronized(lock) { failed.clear() }
    }

    private fun pageAtContentY(cy: Float): Int {
        var lo = 0; var hi = tops.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (tops[mid] - gap / 2f <= cy) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun clamp() {
        val maxX = max(0f, contentW * zoom - width)
        val maxY = max(0f, contentH * zoom - height)
        scrollXf = scrollXf.coerceIn(0f, maxX)
        scrollYf = scrollYf.coerceIn(0f, maxY)
    }

    private fun contentLeft(): Float = if (contentW * zoom < width) (width - contentW * zoom) / 2f else 0f

    private fun pageRect(i: Int): RectF {
        val z = zoom
        val x = contentLeft() - scrollXf + (contentW - dispW[i]) / 2f * z
        val y = tops[i] * z - scrollYf
        return RectF(x, y, x + dispW[i] * z, y + dispH[i] * z)
    }

    private fun visiblePages(): IntRange {
        if (tops.isEmpty()) return IntRange.EMPTY
        val first = pageAtContentY(scrollYf / zoom)
        val last = pageAtContentY((scrollYf + height) / zoom)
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
        if (scroller.computeScrollOffset()) {
            scrollXf = scroller.currX.toFloat(); scrollYf = scroller.currY.toFloat()
            clamp(); onViewportChanged(); postInvalidateOnAnimation()
        }
    }

    private fun bucketFor(effectiveScale: Float): Int = (ln(effectiveScale.coerceAtLeast(0.05f).toDouble()) / ln(2.0) * 2.0).roundToInt()
    private fun scaleOfBucket(b: Int): Float = 2.0.pow(b / 2.0).toFloat()

    private fun drawTiles(canvas: Canvas, page: Int, r: RectF) {
        val eff = scales[page] * zoom
        val bucket = bucketFor(eff)
        val s = scaleOfBucket(bucket)
        val ptPerTile = TILE / s
        val (pw, ph) = provider!!.pageSize(page)
        val vx0 = max(0f, (0f - r.left) / eff); val vy0 = max(0f, (0f - r.top) / eff)
        val vx1 = min(pw, (width - r.left) / eff); val vy1 = min(ph, (height - r.top) / eff)
        if (vx1 <= vx0 || vy1 <= vy0) return
        val tx0 = floor(vx0 / ptPerTile).toInt(); val tx1 = ceil(vx1 / ptPerTile).toInt() - 1
        val ty0 = floor(vy0 / ptPerTile).toInt(); val ty1 = ceil(vy1 / ptPerTile).toInt() - 1
        val src = Rect(); val dst = RectF()
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            val bmp = tiles.get(TileKey(page, bucket, tx, ty)) ?: continue
            val l = tx * ptPerTile; val t = ty * ptPerTile
            val wPt = bmp.width / s; val hPt = bmp.height / s
            dst.set(r.left + l * eff, r.top + t * eff, r.left + (l + wPt) * eff, r.top + (t + hPt) * eff)
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)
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
        scheduleTiles()
    }

    private var scheduled = false
    private val scheduleRunnable = Runnable { scheduled = false; computeWanted() }
    private fun scheduleTiles() {
        if (scheduled) return
        scheduled = true
        handler.postDelayed(scheduleRunnable, 40)
    }

    private fun computeWanted() {
        val p = provider ?: return
        if (tops.isEmpty() || released) return
        val vis = visiblePages()
        val list = ArrayList<Pair<Float, Any>>()
        val centerY = height / 2f
        for (i in max(0, vis.first - 1)..min(tops.size - 1, vis.last + 1)) {
            val r = pageRect(i)
            val dist = abs((r.top + r.bottom) / 2f - centerY)
            // A low-resolution full-page preview is useful as a fallback, but it must not block the sharp
            // visible tiles. Defer preview bitmaps until all currently visible tiles have been rendered.
            list.add((dist + 2_000_000f) to i)
            if (i < vis.first || i > vis.last) continue
            val eff = scales[i] * zoom
            val bucket = bucketFor(eff)
            val s = scaleOfBucket(bucket)
            val ptPerTile = TILE / s
            val (pw, ph) = p.pageSize(i)
            val vx0 = max(0f, (0f - r.left) / eff); val vy0 = max(0f, (0f - r.top) / eff)
            val vx1 = min(pw, (width - r.left) / eff); val vy1 = min(ph, (height - r.top) / eff)
            if (vx1 <= vx0 || vy1 <= vy0) continue
            for (ty in floor(vy0 / ptPerTile).toInt()..ceil(vy1 / ptPerTile).toInt() - 1)
                for (tx in floor(vx0 / ptPerTile).toInt()..ceil(vx1 / ptPerTile).toInt() - 1) {
                    val cx = r.left + (tx + 0.5f) * ptPerTile * eff; val cy = r.top + (ty + 0.5f) * ptPerTile * eff
                    list.add((abs(cx - width / 2f) + abs(cy - centerY)) to TileKey(i, bucket, tx, ty))
                }
        }
        list.sortBy { it.first }
        val nextWanted = list.map { it.second }
        synchronized(lock) {
            // A transient render failure is retried when its page/tile leaves and later re-enters the wanted set.
            // Do not hot-loop on a failing tile while the user remains stationary.
            val previouslyWanted = wanted.toHashSet()
            nextWanted.forEach { if (it !in previouslyWanted) failed.remove(it) }
            wanted = nextWanted
            lock.notifyAll()
        }
    }

    private fun renderLoop() {
        val p = provider ?: return
        while (!released) {
            var job: Any? = null
            synchronized(lock) {
                for (w in wanted) {
                    if (w in failed) continue
                    val have = when (w) { is TileKey -> tiles.get(w) != null; is Int -> baseCache.get(w) != null; else -> true }
                    if (!have) { job = w; break }
                }
                if (job == null) { try { lock.wait(500) } catch (_: InterruptedException) { return } }
            }
            val j = job ?: continue
            try {
                when (j) {
                    is Int -> {
                        val (pw, ph) = p.pageSize(j)
                        val scale = min(BASE_WIDTH / pw.coerceAtLeast(1f), BASE_MAX_HEIGHT / ph.coerceAtLeast(1f))
                        val bmp = p.renderRegion(j, scale, 0, 0, max(1, (pw * scale).roundToInt()), max(1, (ph * scale).roundToInt()))
                        if (bmp != null) baseCache.put(j, bmp) else synchronized(lock) { failed.add(j) }
                        if (bmp == null) post { onRenderError?.invoke(j) }
                    }
                    is TileKey -> {
                        val s = scaleOfBucket(j.bucket)
                        val (pw, ph) = p.pageSize(j.page)
                        val left = j.tx * TILE; val top = j.ty * TILE
                        val w = min(TILE.toFloat(), pw * s - left).roundToInt(); val h = min(TILE.toFloat(), ph * s - top).roundToInt()
                        if (w > 0 && h > 0) {
                            val bmp = p.renderRegion(j.page, s, left, top, w, h)
                            if (bmp != null) tiles.put(j, bmp) else synchronized(lock) { failed.add(j) }
                        } else synchronized(lock) { failed.add(j) }
                    }
                }
            } catch (_: OutOfMemoryError) {
                tiles.evictAll(); synchronized(lock) { failed.add(j) }
            } catch (_: Exception) {
                synchronized(lock) { failed.add(j) }
            }
            if (!released) postInvalidate()
        }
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

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomAround(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (selecting || pendingLongPress != null || scaleDetector.isInProgress) return true
            scrollXf += dx; scrollYf += dy
            clamp(); onViewportChanged(); invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (selecting) return false
            scroller.fling(scrollXf.toInt(), scrollYf.toInt(), (-vx).toInt(), (-vy).toInt(), 0, max(0f, contentW * zoom - width).toInt(), 0, max(0f, contentH * zoom - height).toInt())
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom > 1.05f) zoomAround(1f, e.x, e.y) else zoomAround(2.5f, e.x, e.y)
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

    private fun zoomAround(target: Float, fx: Float, fy: Float) {
        val next = target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (abs(next - zoom) < 0.0001f) return
        // keep the content point under the focus fixed
        val cx = (scrollXf + fx - contentLeft()) / zoom
        val cy = (scrollYf + fy) / zoom
        zoom = next
        scrollXf = cx * zoom - fx + contentLeft().let { if (contentW * zoom < width) (width - contentW * zoom) / 2f else 0f }
        scrollYf = cy * zoom - fy
        if (contentW * zoom < width) scrollXf = 0f
        clamp(); onViewportChanged(); onZoomChanged?.invoke(zoom); invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { touchActive = true; pendingLongPress = null }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touchActive = false
        }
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
        val page = height * 0.9f
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> scrollYf += page
            KeyEvent.KEYCODE_PAGE_UP -> scrollYf -= page
            KeyEvent.KEYCODE_DPAD_DOWN -> scrollYf += height * 0.1f
            KeyEvent.KEYCODE_DPAD_UP -> scrollYf -= height * 0.1f
            KeyEvent.KEYCODE_DPAD_RIGHT -> scrollXf += width * 0.1f
            KeyEvent.KEYCODE_DPAD_LEFT -> scrollXf -= width * 0.1f
            KeyEvent.KEYCODE_MOVE_HOME -> scrollYf = 0f
            KeyEvent.KEYCODE_MOVE_END -> scrollYf = contentH * zoom
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> { zoomAround(zoom * 1.25f, width / 2f, height / 2f); return true }
            KeyEvent.KEYCODE_MINUS -> { zoomAround(zoom / 1.25f, width / 2f, height / 2f); return true }
            else -> return super.onKeyDown(keyCode, event)
        }
        clamp(); onViewportChanged(); invalidate()
        return true
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /** Backdrop behind pages; the host sets it from the theme. Pages themselves are never tinted. */
    var pageBackdrop: Int = 0xFF0B0B0E.toInt()
        set(value) { field = value; invalidate() }

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 8f
        private const val TILE = 512
        private const val BASE_WIDTH = 560f
        private const val BASE_MAX_HEIGHT = 900f
        private const val SELECTION_HIT_RADIUS_PT = 40f
        private const val SELECTION_DRAG_RADIUS_PT = 72f
    }
}
