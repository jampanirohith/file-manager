package com.personalserver.app.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.personalserver.app.ChannelPdfSource
import com.personalserver.app.TempFileManager
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * One open PDF: the platform [PdfRenderer] for pixels plus the structure reader for text and links.
 *
 * Opening is *progressive*, so the first page is on screen as soon as the file is readable instead of after the whole document
 * has been scanned:
 *  - [open] returns after the renderer is created and page 1 is measured. It no longer opens every page to learn its size, and no
 *    longer waits for the structure reader (which walks the entire page tree);
 *  - the other pages' real sizes are learned lazily ([measure]): the render thread measures a page right before drawing it, and
 *    fills in the rest, nearest first, whenever it is idle. Until then a page is laid out at the first page's size ([pageSize]);
 *  - the text layer (search, selection, links) is built on its own thread and announced through [onTextLayer]; reading never
 *    waits for it.
 *
 * The URI is opened through a seekable descriptor (twice: once per consumer); only providers that offer a pipe get a bounded
 * cache copy. Everything is released by [close], which waits for an in-flight render and tells a still-running structure parse
 * to discard its result.
 */
class PdfSession private constructor(
    private val renderer: PdfRenderer,
    private val renderFd: ParcelFileDescriptor?,
    private val cacheFile: File?,
    override val pageCount: Int,
    firstWidth: Float,
    firstHeight: Float,
    private val structureOpener: () -> Pair<PdfContent?, () -> Unit>
) : PdfPageProvider {

    enum class Kind { REVOKED, PASSWORD, CORRUPT, EMPTY, UNREADABLE, TOO_LARGE }

    class Failure(val kind: Kind, val detail: String?)

    /** State of the search / selection / link layer. */
    enum class TextLayer {
        /** The structure reader is still working; reading is unaffected. */
        LOADING,
        READY,
        /** The structure could not be read (encrypted, damaged or unsupported); the pages themselves still display. */
        UNAVAILABLE
    }

    private val renderLock = Any()
    private val stateLock = Any()
    @Volatile private var closed = false

    // ---- page sizes, learned progressively ------------------------------------------------------------------------

    /** Real page sizes as they are learned; see [PdfSizeTable]. Page 1 is measured at open and seeds the estimate for every other page. */
    private val table = PdfSizeTable(pageCount, firstWidth, firstHeight).also { it.record(0, firstWidth, firstHeight) }

    override fun pageWidth(page: Int): Float = table.width(page)
    override fun pageHeight(page: Int): Float = table.height(page)
    override fun pageSize(page: Int): Pair<Float, Float> = table.size(page)
    override fun sizesInto(widths: FloatArray, heights: FloatArray) = table.readInto(widths, heights)
    override fun isSizeKnown(page: Int): Boolean = table.isKnown(page)

    /** How many pages have their real size. */
    val measuredCount: Int get() = table.measuredCount

    override fun nextUnmeasured(around: Int): Int = table.nearestUnknown(around)

    @Volatile private var sizesListener: (() -> Unit)? = null
    override fun setSizesListener(listener: (() -> Unit)?) { sizesListener = listener }

    /**
     * Learns the real size of [page] (opening it, which leaves it open for the render that usually follows). Returns true when
     * the size differs from what the layout assumed, i.e. the layout needs refreshing. A page that cannot be opened keeps the
     * estimate and is not retried. Blocking; called from the render thread.
     */
    override fun measure(page: Int): Boolean {
        if (page !in 0 until pageCount || isSizeKnown(page)) return false
        synchronized(renderLock) {
            if (closed || isSizeKnown(page)) return false
            val before = pageWidth(page) to pageHeight(page)
            return try {
                val p = pageFor(page)
                val w = p.width.coerceAtLeast(1).toFloat()
                val h = p.height.coerceAtLeast(1).toFloat()
                table.record(page, w, h)
                w != before.first || h != before.second
            } catch (_: Exception) {
                closeOpenPage()
                table.record(page, before.first, before.second)
                false
            }
        }
    }

    // ---- text layer (built in the background) -------------------------------------------------------------------

    @Volatile private var content: PdfContent? = null
    private var contentCloser: () -> Unit = {}
    @Volatile var textLayer: TextLayer = TextLayer.LOADING
        private set
    @Volatile private var textListener: ((TextLayer) -> Unit)? = null

    /** True when the structure reader understood the file, so search, selection and links are available. */
    val hasTextLayer: Boolean get() = textLayer == TextLayer.READY

    /** [listener] runs once the text layer is ready or has failed (immediately when it already is). It runs on a background thread. */
    fun onTextLayer(listener: (TextLayer) -> Unit) {
        textListener = listener
        val now = textLayer
        if (now != TextLayer.LOADING) listener(now)
    }

    private fun startStructure() {
        Thread({
            val (parsed, closer) = try { structureOpener() } catch (_: Throwable) { null to {} }
            var keep = false
            synchronized(stateLock) {
                if (!closed && parsed != null && parsed.pageCount == pageCount) {
                    content = parsed; contentCloser = closer; textLayer = TextLayer.READY; keep = true
                } else if (!closed) {
                    textLayer = TextLayer.UNAVAILABLE
                }
            }
            if (!keep) runCatching { closer() }
            if (keep) hintSizesFromStructure()
            if (!closed) textListener?.invoke(textLayer)
        }, "uv-pdf-structure").apply { isDaemon = true; start() }
    }

    /**
     * The structure reader knows every page's size without opening the page, so the whole document can be laid out in proportion
     * (a small page smaller, a landscape page wider) within moments of opening, instead of every page being assumed to look like
     * the first. These are hints: each page is still opened later for its exact size, which then replaces the hint.
     */
    private fun hintSizesFromStructure() {
        val c = content ?: return
        var changed = false
        for (i in 0 until pageCount) {
            if (closed) return
            val s = c.pageSize(i) ?: continue
            if (table.hint(i, s.first, s.second)) changed = true
        }
        if (changed) sizesListener?.invoke()
    }

    // PdfRenderer allows one open page at a time. Opening a page parses it, which is the slow part of a tile, so the page stays open
    // while consecutive tiles of it are rendered and is closed only when another page is asked for (or the session closes).
    private var openPage: PdfRenderer.Page? = null
    private var openPageIndex = -1

    private fun pageFor(index: Int): PdfRenderer.Page {
        openPage?.let { if (openPageIndex == index) return it }
        closeOpenPage()
        val page = renderer.openPage(index)
        openPage = page
        openPageIndex = index
        return page
    }

    private fun closeOpenPage() {
        openPage?.let { runCatching { it.close() } }
        openPage = null
        openPageIndex = -1
    }

    override fun renderRegion(page: Int, scale: Float, left: Int, top: Int, width: Int, height: Int): Bitmap? {
        if (width <= 0 || height <= 0) return null
        synchronized(renderLock) {
            if (closed) return null
            val p = pageFor(page.coerceIn(0, pageCount - 1))
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            val m = Matrix()
            m.setScale(scale, scale)
            m.postTranslate(-left.toFloat(), -top.toFloat())
            try {
                p.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            } catch (e: Exception) {
                // Start the next request from a freshly opened page rather than a possibly broken one.
                closeOpenPage()
                throw e
            }
            return bmp
        }
    }

    /** Ratio that maps content-space coordinates (structure reader) onto the renderer's page size. */
    private fun ratio(page: Int): Pair<Float, Float> {
        val c = content?.pageSize(page) ?: return 1f to 1f
        measure(page)   // the renderer's real size of this page, not the layout estimate
        val r = pageWidth(page) to pageHeight(page)
        val sx = if (c.first > 0f) r.first / c.first else 1f
        val sy = if (c.second > 0f) r.second / c.second else 1f
        return (if (kotlin.math.abs(sx - 1f) < 0.005f) 1f else sx) to (if (kotlin.math.abs(sy - 1f) < 0.005f) 1f else sy)
    }

    private fun scaled(r: PdfRect, sx: Float, sy: Float) =
        if (sx == 1f && sy == 1f) r else PdfRect(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy)

    /** Text of the page in renderer coordinates; null when the page has no text layer. Blocking. */
    override fun textOf(page: Int): PdfPageText? {
        val c = content ?: return null
        val t = c.pageText(page)
        if (t.text.isBlank()) return null
        val (sx, sy) = ratio(page)
        if (sx == 1f && sy == 1f) return t
        return PdfPageText(t.text, Array(t.boxes.size) { i -> t.boxes[i]?.let { scaled(it, sx, sy) } })
    }

    override fun linksOf(page: Int): List<PdfLink> {
        val c = content ?: return emptyList()
        val (sx, sy) = ratio(page)
        return c.pageLinks(page).map { if (sx == 1f && sy == 1f) it else PdfLink(scaled(it.rect, sx, sy), it.pageIndex, it.uri, it.yFraction) }
    }

    fun close() {
        closed = true
        synchronized(renderLock) {
            closeOpenPage()
            runCatching { renderer.close() }
            runCatching { renderFd?.close() }
        }
        val closer = synchronized(stateLock) { contentCloser.also { contentCloser = {}; content = null } }
        runCatching { closer() }
        runCatching { cacheFile?.delete() }
    }

    companion object {
        private const val MAX_CACHE_COPY = 1L * 1024 * 1024 * 1024

        /**
         * Blocking. Returns the session or a precise reason it could not be opened. [unlocked] is an unprotected copy of a
         * password-protected file (see [PdfDecryptor]): when given it is read instead of [uri], and it stays the caller's to delete.
         */
        fun open(
            context: Context,
            uri: Uri,
            displayName: String,
            cancelled: () -> Boolean = { false },
            unlocked: File? = null
        ): Pair<PdfSession?, Failure?> {
            val resolver = context.contentResolver
            var cache: File? = null
            var pfd: ParcelFileDescriptor? = null
            var renderer: PdfRenderer? = null
            var ok = false
            try {
                pfd = if (unlocked != null) try {
                    ParcelFileDescriptor.open(unlocked, ParcelFileDescriptor.MODE_READ_ONLY)
                } catch (e: IOException) {
                    return null to Failure(Kind.UNREADABLE, "The unlocked copy could not be read.")
                } else try {
                    resolver.openFileDescriptor(uri, "r")
                } catch (e: SecurityException) {
                    return null to Failure(Kind.REVOKED, "Access to this file was not granted or has been withdrawn.")
                } catch (e: FileNotFoundException) {
                    return null to Failure(Kind.UNREADABLE, "The file could not be found.")
                }

                if (pfd != null && !seekable(pfd)) { runCatching { pfd!!.close() }; pfd = null }

                if (pfd == null) {
                    // The provider only offers a stream. PdfRenderer needs a real file, so make a bounded copy.
                    val copy = try {
                        resolver.openInputStream(uri)?.use { input ->
                            TempFileManager.copyInputStreamToCache(context, input, displayName, MAX_CACHE_COPY + 1, cancelled)
                        }
                    } catch (e: SecurityException) {
                        return null to Failure(Kind.REVOKED, "Access to this file was not granted or has been withdrawn.")
                    } catch (e: java.util.concurrent.CancellationException) {
                        return null to Failure(Kind.UNREADABLE, "Cancelled")
                    } catch (e: IOException) {
                        return null to Failure(Kind.UNREADABLE, e.message)
                    } ?: return null to Failure(Kind.UNREADABLE, "The file could not be opened.")
                    cache = copy
                    if (copy.length() > MAX_CACHE_COPY) return null to Failure(Kind.TOO_LARGE, "This PDF is too large to open from a source that does not allow random access.")
                    if (cancelled()) return null to Failure(Kind.UNREADABLE, "Cancelled")
                    pfd = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
                }

                renderer = try {
                    PdfRenderer(pfd!!)
                } catch (e: SecurityException) {
                    return null to Failure(Kind.PASSWORD, null)
                } catch (e: IOException) {
                    return null to Failure(Kind.CORRUPT, e.message)
                } catch (e: IllegalArgumentException) {
                    return null to Failure(Kind.CORRUPT, e.message)
                } catch (e: IllegalStateException) {
                    return null to Failure(Kind.CORRUPT, e.message)
                }

                val n = renderer.pageCount
                if (n <= 0) return null to Failure(Kind.EMPTY, null)

                // Only the first page is opened here: its size seeds the layout estimate for every other page. The rest of the
                // document is learned lazily, so a 3000-page file shows page 1 as fast as a 3-page one.
                val first = try {
                    renderer.openPage(0).let { p ->
                        try { p.width.coerceAtLeast(1).toFloat() to p.height.coerceAtLeast(1).toFloat() } finally { p.close() }
                    }
                } catch (e: Exception) {
                    return null to Failure(Kind.CORRUPT, e.message ?: e.javaClass.simpleName)
                }
                if (cancelled()) return null to Failure(Kind.UNREADABLE, "Cancelled")

                val cacheCopy = cache
                val structure = { openStructure(resolver, uri, unlocked ?: cacheCopy) }
                val session = PdfSession(renderer, pfd, cache, n, first.first, first.second, structure)
                ok = true
                session.startStructure()
                return session to null
            } catch (e: OutOfMemoryError) {
                return null to Failure(Kind.UNREADABLE, "Not enough memory to open this PDF.")
            } catch (e: Exception) {
                return null to Failure(Kind.CORRUPT, e.message ?: e.javaClass.simpleName)
            } finally {
                if (!ok) {
                    runCatching { renderer?.close() }
                    runCatching { pfd?.close() }
                    runCatching { cache?.delete() }
                }
            }
        }

        /**
         * Runs on the structure thread with its own descriptor, so it never competes with the renderer's. Returns the parsed
         * content and what closes it, or (null, no-op) when the file's structure cannot be read (encrypted, damaged, unsupported).
         */
        private fun openStructure(resolver: android.content.ContentResolver, uri: Uri, cache: File?): Pair<PdfContent?, () -> Unit> {
            var closeParsed: () -> Unit = {}
            try {
                val channel: FileChannel
                if (cache != null) {
                    val raf = RandomAccessFile(cache, "r")
                    channel = raf.channel
                    closeParsed = { raf.close() }
                } else {
                    val second = resolver.openFileDescriptor(uri, "r") ?: throw IOException("no second descriptor")
                    val stream = FileInputStream(second.fileDescriptor)
                    channel = stream.channel
                    closeParsed = { runCatching { stream.close() }; runCatching { second.close() } }
                }
                val parsed = PdfContent.open(ChannelPdfSource(channel))
                if (parsed == null) { runCatching { closeParsed() }; return null to {} }
                return parsed to closeParsed
            } catch (_: Throwable) {
                runCatching { closeParsed() }
                return null to {}
            }
        }

        private fun seekable(pfd: ParcelFileDescriptor): Boolean {
            // The probe stream wraps a descriptor it does not own; closing it only releases the stream and channel, never the descriptor.
            val stream = FileInputStream(pfd.fileDescriptor)
            return try {
                val ch = stream.channel
                ch.size() >= 0 && run { ch.position(0); true }
            } catch (_: Exception) { false } finally { try { stream.close() } catch (_: IOException) { } }
        }
    }
}
