package com.example.universalviewer.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.example.universalviewer.ChannelPdfSource
import com.example.universalviewer.TempFileManager
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * One open PDF: the platform [PdfRenderer] for pixels plus the structure reader for text and links. The URI is opened
 * through a seekable descriptor (twice: once per consumer); only providers that offer a pipe get a bounded cache copy.
 * Everything is released by [close], which waits for an in-flight render.
 */
class PdfSession private constructor(
    private val renderer: PdfRenderer,
    private val renderFd: ParcelFileDescriptor?,
    private val content: PdfContent?,
    private val contentCloser: () -> Unit,
    private val cacheFile: File?,
    private val sizes: List<Pair<Float, Float>>
) : PdfPageProvider {

    enum class Kind { REVOKED, PASSWORD, CORRUPT, EMPTY, UNREADABLE, TOO_LARGE }

    class Failure(val kind: Kind, val detail: String?)

    private val renderLock = Any()
    @Volatile private var closed = false

    override val pageCount: Int get() = sizes.size

    /** True when the structure reader understood the file, so search, selection and links are available. */
    val hasTextLayer: Boolean get() = content != null

    override fun pageSize(page: Int): Pair<Float, Float> = sizes[page.coerceIn(0, sizes.size - 1)]

    override fun renderRegion(page: Int, scale: Float, left: Int, top: Int, width: Int, height: Int): Bitmap? {
        if (width <= 0 || height <= 0) return null
        synchronized(renderLock) {
            if (closed) return null
            val p = renderer.openPage(page.coerceIn(0, sizes.size - 1))
            try {
                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                val m = Matrix()
                m.setScale(scale, scale)
                m.postTranslate(-left.toFloat(), -top.toFloat())
                p.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bmp
            } finally {
                p.close()
            }
        }
    }

    /** Ratio that maps content-space coordinates (structure reader) onto the renderer's page size. */
    private fun ratio(page: Int): Pair<Float, Float> {
        val c = content?.pageSize(page) ?: return 1f to 1f
        val r = sizes[page]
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
        return c.pageLinks(page).map { if (sx == 1f && sy == 1f) it else PdfLink(scaled(it.rect, sx, sy), it.pageIndex, it.uri) }
    }

    fun close() {
        closed = true
        synchronized(renderLock) {
            runCatching { renderer.close() }
            runCatching { renderFd?.close() }
        }
        runCatching { contentCloser() }
        runCatching { cacheFile?.delete() }
    }

    companion object {
        private const val MAX_CACHE_COPY = 1L * 1024 * 1024 * 1024

        /** Blocking. Returns the session or a precise reason it could not be opened. */
        fun open(context: Context, uri: Uri, displayName: String, cancelled: () -> Boolean = { false }): Pair<PdfSession?, Failure?> {
            val resolver = context.contentResolver
            var cache: File? = null
            var pfd: ParcelFileDescriptor? = null
            var renderer: PdfRenderer? = null
            var structureTask: java.util.concurrent.FutureTask<Pair<PdfContent?, () -> Unit>>? = null
            var ok = false
            try {
                pfd = try {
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
                            TempFileManager.copyInputStreamToCache(context, input, displayName, MAX_CACHE_COPY + 1)
                        }
                    } catch (e: SecurityException) {
                        return null to Failure(Kind.REVOKED, "Access to this file was not granted or has been withdrawn.")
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

                // Parse text/link structure in parallel with the platform renderer's page-size scan. Both consumers
                // have independent descriptors, so large documents avoid doing these two expensive passes serially.
                val task = java.util.concurrent.FutureTask<Pair<PdfContent?, () -> Unit>> {
                    var parsed: PdfContent? = null
                    var closeParsed: () -> Unit = {}
                    try {
                        val channel: FileChannel
                        if (cache != null) {
                            val raf = RandomAccessFile(cache, "r")
                            channel = raf.channel
                            closeParsed = { raf.close() }
                        } else {
                            val second = resolver.openFileDescriptor(uri, "r")
                            if (second != null) {
                                val stream = FileInputStream(second.fileDescriptor)
                                channel = stream.channel
                                closeParsed = { runCatching { stream.close() }; runCatching { second.close() } }
                            } else throw IOException("no second descriptor")
                        }
                        parsed = PdfContent.open(ChannelPdfSource(channel))
                        if (Thread.currentThread().isInterrupted) {
                            runCatching { closeParsed() }
                            return@FutureTask Pair<PdfContent?, () -> Unit>(null, {})
                        }
                        if (parsed == null) { runCatching { closeParsed() }; closeParsed = {} }
                        parsed to closeParsed
                    } catch (_: Exception) {
                        runCatching { closeParsed() }
                        Pair<PdfContent?, () -> Unit>(null, {})
                    }
                }
                structureTask = task
                Thread(task, "uv-pdf-structure").apply { isDaemon = true; start() }

                val sizes = ArrayList<Pair<Float, Float>>(n)
                for (i in 0 until n) {
                    if (cancelled()) return null to Failure(Kind.UNREADABLE, "Cancelled")
                    val p = renderer.openPage(i)
                    try { sizes.add(p.width.coerceAtLeast(1).toFloat() to p.height.coerceAtLeast(1).toFloat()) } finally { p.close() }
                }

                val parsedPair = try { task.get() } catch (_: Exception) { Pair<PdfContent?, () -> Unit>(null, {}) }
                var content = parsedPair.first
                var closer = parsedPair.second
                if (content != null && content.pageCount != n) { content = null; runCatching { closer() }; closer = {} }
                if (content == null) { runCatching { closer() }; closer = {} }

                val session = PdfSession(renderer, pfd, content, closer, cache, sizes)
                ok = true
                return session to null
            } catch (e: OutOfMemoryError) {
                return null to Failure(Kind.UNREADABLE, "Not enough memory to open this PDF.")
            } catch (e: Exception) {
                return null to Failure(Kind.CORRUPT, e.message ?: e.javaClass.simpleName)
            } finally {
                if (!ok) {
                    structureTask?.cancel(true)
                    runCatching { renderer?.close() }
                    runCatching { pfd?.close() }
                    runCatching { cache?.delete() }
                }
            }
        }

        private fun seekable(pfd: ParcelFileDescriptor): Boolean = try {
            val ch = FileInputStream(pfd.fileDescriptor).channel
            ch.size() >= 0 && run { ch.position(0); true }
        } catch (_: Exception) { false }
    }
}
