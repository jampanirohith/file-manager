package com.personalserver.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import com.personalserver.app.io.AndroidSources
import com.personalserver.app.zip.ZipArchive
import com.personalserver.app.zip.ZipLimitException

/**
 * CBZ comic reader.
 *
 * The archive is copied once into the app cache so pages can be read at random. Pages are the image entries in
 * natural order (page2 before page10). Two reading modes: single page (swipe, or tap the left/right edges; optional
 * right-to-left for manga) and continuous vertical scroll. Pages are decoded on demand at screen resolution and
 * kept in a small LRU cache. Reading position, mode and direction are remembered per comic.
 *
 * Not included: two-page spreads, CBR/CB7 archives.
 */
class CbzViewerActivity : AppCompatActivity() {

    private companion object {
        const val MAX_ARCHIVE_BYTES = 1024L * 1024 * 1024
        const val MAX_PAGE_BYTES = 64 * 1024 * 1024
        const val MODE_SINGLE = 0
        const val MODE_CONTINUOUS = 1
    }

    private lateinit var uri: Uri
    private lateinit var fileName: String
    private lateinit var frame: FrameLayout
    private lateinit var topBar: FrameLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var pageLabel: TextView
    private lateinit var scrubber: SeekBar
    private var pageList: RecyclerView? = null
    private var snap: PagerSnapHelper? = null

    private var zip: ZipArchive? = null
    private var pages: List<String> = emptyList()
    private var aspect: FloatArray = FloatArray(0) // height / width per page
    private var mode = MODE_SINGLE
    private var rtl = false
    private var currentPage = 0
    private var barsVisible = true
    private var scrubbing = false
    @Volatile private var destroyed = false
    private var warnedDecode = false

    private val main = Handler(Looper.getMainLooper())
    private val decoder = Executors.newSingleThreadExecutor()
    private val bitmaps: LruCache<Int, Bitmap> by lazy {
        val budget = (Runtime.getRuntime().maxMemory() / 6L).coerceIn(8L * 1024 * 1024, 96L * 1024 * 1024).toInt()
        object : LruCache<Int, Bitmap>(budget) {
            override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
        }
    }

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.installFinishOnBack(this)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Comic.cbz"
        mode = ViewerStateStore.comicMode(this, uri)
        rtl = ViewerStateStore.comicRightToLeft(this, uri)
        currentPage = ViewerStateStore.comicPage(this, uri)

        ViewerUi.edgeToEdge(this)
        val root = FrameLayout(this).apply { setBackgroundColor(ViewerUtils.BACKGROUND) }
        frame = FrameLayout(this)
        root.addView(frame, FrameLayout.LayoutParams(-1, -1))

        val toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, "Pages: ${pages.size}") },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            menu = listOf(
                MenuAction("reading_mode", "Reading mode", R.drawable.ic_continuous) { toggleMode() },
                MenuAction("rtl", "Right-to-left reading", R.drawable.ic_prev) { toggleRtl() },
                MenuAction("goto", "Go to page", R.drawable.ic_goto) { askPage() }
            ),
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName),
            transparent = true
        )
        topBar = FrameLayout(this).apply {
            background = ViewerUi.scrimBackground(this@CbzViewerActivity)
            addView(toolbar, FrameLayout.LayoutParams(-1, dp(56)))
        }
        ViewerUi.padForSystemBars(topBar, top = true, bottom = false)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        pageLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(ViewerUtils.FOREGROUND)
            gravity = Gravity.CENTER
            minWidth = dp(64)
        }
        scrubber = SeekBar(this).apply {
            ViewerUi.styleSeekBar(this)
            contentDescription = "Page"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) pageLabel.text = label(progress.coerceIn(0, (pages.size - 1).coerceAtLeast(0)))
                }
                override fun onStartTrackingTouch(bar: SeekBar) { scrubbing = true }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    scrubbing = false
                    goTo(bar.progress, smooth = false)
                }
            })
        }
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.overlayBackground(this@CbzViewerActivity, 22)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(scrubber, LinearLayout.LayoutParams(0, dp(36), 1f))
            addView(pageLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            visibility = View.GONE
        }
        ViewerUi.padForSystemBars(bottomBar, top = false, bottom = true)
        root.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(12)) })

        setContentView(root)
        frame.addView(ViewerUi.loadingScreen(this, "Preparing comic…"), ViewGroup.LayoutParams(-1, -1))
        Thread({ open() }, "uv-cbz-open").start()
    }

    // ---- opening ------------------------------------------------------------------------------------------

    private fun open() {
        try {
            // Random access straight from the provider's descriptor: no copy of the comic when it is seekable. A provider that
            // only offers a stream is spilled to cache (bounded by MAX_ARCHIVE_BYTES, cancelled with the viewer).
            val source = AndroidSources.open(this, uri, maxSpillBytes = MAX_ARCHIVE_BYTES, cancelled = { destroyed }, spillTag = "cbz")
            val zipFile = try { ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_ENTRIES, cancelled = { destroyed }) } catch (e: Throwable) { source.close(); throw e }
            zip = zipFile
            val usable = zipFile.entries.filter { e ->
                !e.isDirectory && !e.encrypted && e.size <= MAX_PAGE_BYTES &&
                    ArchivePolicy.safeRelativePath(e.name) != null
            }
            val names = usable.map { it.name }
            val ordered = NaturalSort.comicPages(names)
            if (ordered.isEmpty()) throw IllegalStateException("No page images were found in this archive.")
            // Page shapes first, so continuous mode lays out at the right heights from the start.
            val shapes = FloatArray(ordered.size) { 1.45f }
            for (i in ordered.indices) {
                if (destroyed) return
                val entry = zipFile.find(ordered[i]) ?: continue
                runCatching {
                    zipFile.open(entry, MAX_PAGE_BYTES.toLong()).use { stream ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeStream(stream, null, bounds)
                        if (bounds.outWidth > 0 && bounds.outHeight > 0) shapes[i] = bounds.outHeight.toFloat() / bounds.outWidth
                    }
                }
            }
            main.post {
                if (destroyed) return@post
                pages = ordered
                aspect = shapes
                currentPage = currentPage.coerceIn(0, pages.size - 1)
                showReader()
            }
        } catch (e: Throwable) {
            main.post {
                if (destroyed) return@post
                frame.removeAllViews()
                val noPages = e is IllegalStateException && e.message?.startsWith("No page images") == true
                frame.addView(
                    ViewerUi.problemScreen(
                        this,
                        if (noPages) "No pages found" else "Couldn't open this comic",
                        if (noPages) "This archive doesn't contain any page images this viewer can show."
                        else "The archive may be damaged, encrypted, or no longer shared with this app.",
                        listOf(
                            ViewerUi.ProblemAction("Try again", primary = true) {
                                frame.removeAllViews()
                                frame.addView(ViewerUi.loadingScreen(this, "Preparing comic…"), ViewGroup.LayoutParams(-1, -1))
                                Thread({ open() }, "uv-cbz-open").start()
                            },
                            ViewerUi.ProblemAction("Open with another app") { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) }
                        ),
                        details = "Reason: ${Redact.error(e)}\nFile: ${Redact.name(fileName)}"
                    ),
                    ViewGroup.LayoutParams(-1, -1)
                )
            }
        }
    }

    // ---- reader -------------------------------------------------------------------------------------------

    private fun showReader() {
        frame.removeAllViews()
        val list = RecyclerView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(ViewerUtils.BACKGROUND)
        }
        val single = mode == MODE_SINGLE
        val manager = LinearLayoutManager(
            this,
            if (single) LinearLayoutManager.HORIZONTAL else LinearLayoutManager.VERTICAL,
            single && rtl
        )
        list.layoutManager = manager
        list.adapter = PageAdapter(single)
        snap = if (single) PagerSnapHelper().also { it.attachToRecyclerView(list) } else null
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) updateCurrent()
            }
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!single) updateCurrent()
            }
        })
        pageList = list
        frame.addView(list, ViewGroup.LayoutParams(-1, -1))

        scrubber.max = (pages.size - 1).coerceAtLeast(0)
        // Mirrored for right-to-left single-page reading so the bar runs the same way as the pages.
        scrubber.rotation = if (single && rtl) 180f else 0f
        bottomBar.visibility = if (pages.size > 1) View.VISIBLE else View.GONE
        updateLabels()
        list.post { manager.scrollToPositionWithOffset(currentPage, 0) }
    }

    private fun updateCurrent() {
        val list = pageList ?: return
        val manager = list.layoutManager as? LinearLayoutManager ?: return
        val position = if (mode == MODE_SINGLE) {
            snap?.findSnapView(manager)?.let { manager.getPosition(it) } ?: return
        } else {
            manager.findFirstVisibleItemPosition().takeIf { it >= 0 } ?: return
        }
        if (position != currentPage) {
            currentPage = position
            ViewerStateStore.saveComicPage(this, uri, currentPage)
            updateLabels()
        }
    }

    private fun label(page: Int) = "${page + 1} / ${pages.size}"

    private fun updateLabels() {
        pageLabel.text = label(currentPage)
        if (!scrubbing) scrubber.progress = currentPage
    }

    private fun goTo(page: Int, smooth: Boolean) {
        val list = pageList ?: return
        if (pages.isEmpty()) return
        val target = page.coerceIn(0, pages.size - 1)
        if (smooth) list.smoothScrollToPosition(target)
        else (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(target, 0)
        currentPage = target
        ViewerStateStore.saveComicPage(this, uri, currentPage)
        updateLabels()
    }

    private fun toggleBars() {
        barsVisible = !barsVisible
        val alpha = if (barsVisible) 1f else 0f
        if (barsVisible) topBar.visibility = View.VISIBLE
        topBar.animate().alpha(alpha).setDuration(150).withEndAction {
            topBar.visibility = if (barsVisible) View.VISIBLE else View.GONE
        }.start()
        if (pages.size > 1) {
            if (barsVisible) bottomBar.visibility = View.VISIBLE
            bottomBar.animate().alpha(alpha).setDuration(150).withEndAction {
                bottomBar.visibility = if (barsVisible) View.VISIBLE else View.GONE
            }.start()
        }
    }

    private fun toggleMode() {
        if (pages.isEmpty()) return
        mode = if (mode == MODE_SINGLE) MODE_CONTINUOUS else MODE_SINGLE
        ViewerStateStore.saveComicMode(this, uri, mode)
        showReader()
    }

    private fun toggleRtl() {
        rtl = !rtl
        ViewerStateStore.saveComicRightToLeft(this, uri, rtl)
        if (pages.isNotEmpty() && mode == MODE_SINGLE) showReader()
        else Toast.makeText(this, if (rtl) "Right-to-left (applies in single page mode)" else "Left-to-right", Toast.LENGTH_SHORT).show()
    }

    /** Asks for a page number and goes there (the comic reader has no contents to choose a page from). */
    private fun askPage() {
        if (pages.isEmpty()) return
        val total = pages.size
        val input = android.widget.EditText(this).apply {
            hint = "Page (1–$total)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText((currentPage + 1).toString())
            selectAll()
            setTextColor(ViewerUtils.FOREGROUND)
            setHintTextColor(ViewerUtils.TERTIARY)
        }
        val frame = FrameLayout(this).apply {
            setPadding(ViewerUtils.dp(this@CbzViewerActivity, 24), ViewerUtils.dp(this@CbzViewerActivity, 8), ViewerUtils.dp(this@CbzViewerActivity, 24), 0)
            addView(input, ViewGroup.LayoutParams(-1, -2))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Go to page")
            .setView(frame)
            .setPositiveButton("Go") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull() ?: return@setPositiveButton
                goTo(n.coerceIn(1, total) - 1, smooth = false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- paging -------------------------------------------------------------------------------------------

    private fun tapped(fraction: Float) {
        if (mode != MODE_SINGLE) { toggleBars(); return }
        val back = if (rtl) fraction > 0.7f else fraction < 0.3f
        val forward = if (rtl) fraction < 0.3f else fraction > 0.7f
        when {
            back -> goTo(currentPage - 1, smooth = true)
            forward -> goTo(currentPage + 1, smooth = true)
            else -> toggleBars()
        }
    }

    private inner class PageAdapter(private val single: Boolean) : RecyclerView.Adapter<PageAdapter.Holder>() {
        inner class Holder(val image: ZoomImageView) : RecyclerView.ViewHolder(image)

        override fun getItemCount() = pages.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val image = ZoomImageView(this@CbzViewerActivity).apply {
                setBackgroundColor(ViewerUtils.BACKGROUND)
                contentDescription = "Comic page"
                onTapFraction = { tapped(it) }
                // Continuous mode sizes each page's slot to the picture's own proportions, so "whole picture" is also "full width".
            }
            return Holder(image)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val listWidth = pageList?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            holder.image.layoutParams = if (single) {
                RecyclerView.LayoutParams(-1, -1)
            } else {
                RecyclerView.LayoutParams(-1, (listWidth * aspect[position]).toInt().coerceAtLeast(dp(120)))
            }
            holder.image.tag = position
            val hit = synchronized(bitmaps) { bitmaps.get(position) }
            holder.image.setImageBitmap(hit)
            if (hit == null) {
                request(position) { bitmap -> if (holder.image.tag == position) holder.image.setImageBitmap(bitmap) }
            }
            if (single) {
                // Warm the next pages so a swipe is instant.
                for (ahead in 1..2) if (position + ahead < pages.size) request(position + ahead, null)
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.image.tag = null
            holder.image.setImageDrawable(null)
        }
    }

    /** Decodes [page] off the main thread (or finds it in the cache) and reports on the main thread. */
    private fun request(page: Int, done: ((Bitmap) -> Unit)?) {
        if (done == null && synchronized(bitmaps) { bitmaps.get(page) } != null) return
        decoder.execute {
            if (destroyed) return@execute
            val known = synchronized(bitmaps) { bitmaps.get(page) }
            val bitmap = known ?: decodePage(page)?.also { synchronized(bitmaps) { bitmaps.put(page, it) } }
            if (bitmap == null) {
                main.post {
                    if (!warnedDecode && !destroyed) {
                        warnedDecode = true
                        Toast.makeText(this, "Some pages couldn't be decoded", Toast.LENGTH_SHORT).show()
                    }
                }
            } else if (done != null) {
                main.post { if (!destroyed) done(bitmap) }
            }
        }
    }

    private fun decodePage(page: Int): Bitmap? {
        val archive = zip ?: return null
        return try {
            val entry = archive.find(pages[page]) ?: return null
            val bytes = try { archive.readBytes(entry, MAX_PAGE_BYTES.toLong()) } catch (_: ZipLimitException) { return null }
            val screenWidth = resources.displayMetrics.widthPixels
            val targetWidth = if (mode == MODE_SINGLE) (screenWidth * 2).coerceAtMost(3000) else (screenWidth * 1.5f).toInt()
            val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            ImageDecoder.decodeBitmap(source) { imageDecoder, info, _ ->
                var sample = 1
                var w = info.size.width
                while (w / 2 >= targetWidth && sample < 16) { sample *= 2; w /= 2 }
                if (sample > 1) imageDecoder.setTargetSampleSize(sample)
                imageDecoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------

    /** Continuous mode sizes each page to the list's width, so a new window shape needs the pages measured again. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        pageList?.let { list -> list.post { list.adapter?.notifyDataSetChanged() } }
    }

    override fun onPause() {
        if (pages.isNotEmpty()) ViewerStateStore.saveComicPage(this, uri, currentPage)
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        decoder.shutdownNow()
        pageList?.adapter = null
        val archive = zip
        zip = null
        Thread({ runCatching { archive?.close() } }, "uv-cbz-close").start()
        super.onDestroy()
    }
}
