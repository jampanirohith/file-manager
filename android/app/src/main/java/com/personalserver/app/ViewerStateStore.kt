package com.personalserver.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.personalserver.app.text.TextScale
import com.personalserver.app.pdf.PdfDocView
import com.personalserver.app.pdf.PdfViewState
import com.personalserver.app.util.GrantPolicy
import com.personalserver.app.util.StatePolicy
import java.security.MessageDigest

/**
 * Small private store for per-document restore state and a few global viewer preferences.
 * There is deliberately no listing API: this must never turn into a "recent files" screen.
 *
 * Identity is the canonical URI string. Two different provider URIs for the same physical file cannot
 * be proven equal without reading the file, so they keep separate state.
 */
object ViewerStateStore {
    private const val PREFS = "personalserver_viewer_state_v1"

    fun keyFor(uri: Uri): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(uri.normalizeScheme().toString().toByteArray(Charsets.UTF_8))
        val key = bytes.joinToString("") { "%02x".format(it) }
        touch(key)
        return key
    }

    // ---- housekeeping: schema version and forgetting old documents ----
    private const val KEY_SCHEMA = "uv_schema"
    private const val KEY_LRU = "uv_lru"
    private const val TOUCH_FLUSH_MS = 4_000L
    private const val TOUCH_REPEAT_MS = 10 * 60_000L

    private val lock = Any()
    private var appContext: Context? = null
    private val pending = HashMap<String, Long>()
    private val lastTouched = HashMap<String, Long>()
    private var flushScheduled = false

    /**
     * Called once from the Application. Records which documents have state (hashes and times only, never names) and
     * forgets state for documents not opened for 180 days or beyond the newest 300. Runs off the main thread.
     */
    fun init(app: Context) {
        appContext = app.applicationContext
        Thread({ runCatching { maintain(app.applicationContext) } }, "uv-state-maintenance").apply { isDaemon = true }.start()
    }

    private fun touch(hash: String) {
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val last = lastTouched[hash]
            if (last != null && now - last < TOUCH_REPEAT_MS) return
            if (lastTouched.size > 2_000) lastTouched.clear()
            lastTouched[hash] = now
            pending[hash] = now
            if (flushScheduled) return
            flushScheduled = true
        }
        Handler(Looper.getMainLooper()).postDelayed({ runCatching { flushTouches(ctx) } }, TOUCH_FLUSH_MS)
    }

    private fun flushTouches(ctx: Context) {
        synchronized(lock) {
            flushScheduled = false
            if (pending.isEmpty()) return
            val p = prefs(ctx)
            val index = StatePolicy.parseIndex(p.getString(KEY_LRU, null))
            for ((hash, ts) in pending) { index.remove(hash); index[hash] = ts }
            pending.clear()
            p.edit().putString(KEY_LRU, StatePolicy.serializeIndex(index)).apply()
        }
    }

    private fun maintain(ctx: Context) {
        synchronized(lock) {
            val p = prefs(ctx)
            val schema = p.getInt(KEY_SCHEMA, 1)
            // Written by a newer version of the app: leave it alone rather than prune data we don't understand.
            if (schema > StatePolicy.SCHEMA) return
            val all = p.all
            val index = StatePolicy.parseIndex(p.getString(KEY_LRU, null))
            val plan = StatePolicy.plan(all.keys, index, System.currentTimeMillis())
            val edit = p.edit()
            val freed = HashSet<String>()
            for (key in plan.deleteKeys) {
                if (key.startsWith("html_tree_")) (all[key] as? String)?.let { freed.add(it) }
                edit.remove(key)
            }
            if (freed.isNotEmpty()) {
                // Release the folder grants of forgotten HTML documents unless a surviving document uses the same folder.
                val stillUsed = all.filter { (k, v) -> k.startsWith("html_tree_") && k !in plan.deleteKeys && v is String }.values.toSet()
                val order = (p.getString("html_tree_order", "") ?: "").split('\n').filter { it.isNotEmpty() }.toMutableList()
                for (tree in freed) if (tree !in stillUsed) {
                    runCatching { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(tree), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    order.remove(tree)
                }
                edit.putString("html_tree_order", order.joinToString("\n"))
            }
            edit.putString(KEY_LRU, StatePolicy.serializeIndex(plan.index))
            edit.putInt(KEY_SCHEMA, StatePolicy.SCHEMA)
            edit.apply()
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- PDF ----
    fun pdfPage(context: Context, uri: Uri): Int = pdfPageByKey(context, keyFor(uri))
    fun pdfPageByKey(context: Context, key: String): Int = prefs(context).getInt("pdf_page_$key", 0).coerceAtLeast(0)
    fun savePdfPage(context: Context, uri: Uri, page: Int) = savePdfPageByKey(context, keyFor(uri), page)
    fun savePdfPageByKey(context: Context, key: String, page: Int) {
        prefs(context).edit().putInt("pdf_page_$key", page.coerceAtLeast(0)).apply()
    }

    /** Reading position of the custom PDF viewer: page, fraction down that page, horizontal fraction and zoom. */
    /** Word-processing documents: 0 = automatic (a phone reads reflowed text, a tablet shows the pages), 1 = Reading layout, 2 = Page layout. */
    const val OFFICE_LAYOUT_AUTO = 0
    const val OFFICE_LAYOUT_READING = 1
    const val OFFICE_LAYOUT_PAGE = 2

    fun officeDocLayout(context: Context): Int = prefs(context).getInt("office_doc_layout", OFFICE_LAYOUT_AUTO)

    fun saveOfficeDocLayout(context: Context, value: Int) {
        prefs(context).edit().putInt("office_doc_layout", value).apply()
    }

    fun pdfView(context: Context, uri: Uri): PdfViewState {
        val p = prefs(context)
        val key = keyFor(uri)
        val page = p.getInt("pdf_page_$key", 0).coerceAtLeast(0)
        return PdfViewState(
            page,
            p.getFloat("pdf_yf_$key", 0f).coerceIn(0f, 1f),
            p.getFloat("pdf_xf_$key", 0.5f).coerceIn(0f, 1f),
            p.getFloat("pdf_zoom_$key", 1f).coerceIn(PdfDocView.MIN_ZOOM, PdfDocView.MAX_ZOOM)
        )
    }

    fun savePdfView(context: Context, uri: Uri, s: PdfViewState) {
        val key = keyFor(uri)
        prefs(context).edit()
            .putInt("pdf_page_$key", s.page.coerceAtLeast(0))
            .putFloat("pdf_yf_$key", s.yFraction.coerceIn(0f, 1f))
            .putFloat("pdf_xf_$key", s.xFraction.coerceIn(0f, 1f))
            .putFloat("pdf_zoom_$key", s.zoom.coerceIn(PdfDocView.MIN_ZOOM, PdfDocView.MAX_ZOOM))
            .apply()
    }

    /** The reader's own bookmarks in this PDF (see [com.personalserver.app.pdf.PdfBookmarks]). */
    fun pdfBookmarks(context: Context, uri: Uri): List<com.personalserver.app.pdf.PdfBookmark> =
        com.personalserver.app.pdf.PdfBookmarks.decode(prefs(context).getString(bookmarkKey(uri), null))

    /**
     * Unlike the reading position, bookmarks are the reader's own work, so they are not forgotten with the position after months of not
     * opening the file. The "_v1" ending keeps the key from looking like a per-document key to [StatePolicy.documentHash].
     */
    internal fun bookmarkKey(uri: Uri): String = "pdf_bookmarks_${keyFor(uri)}_v1"

    fun savePdfBookmarks(context: Context, uri: Uri, list: List<com.personalserver.app.pdf.PdfBookmark>) {
        val key = bookmarkKey(uri)
        val editor = prefs(context).edit()
        if (list.isEmpty()) editor.remove(key) else editor.putString(key, com.personalserver.app.pdf.PdfBookmarks.encode(list))
        editor.apply()
    }

    /** Page layout, shared by every PDF: 0 = relative page sizes (default), 1 = fit width, 2 = fit page. */
    // Versioned key intentionally resets the pre-dock reader's persisted Fit width choice once. Relative page

    // ---- HTML local files ----
    private const val HTML_TREE_LIMIT = 24

    /** The folder the user granted for this HTML document's companion files, if any. */
    fun htmlFolder(context: Context, uri: Uri): Uri? =
        prefs(context).getString("html_tree_${keyFor(uri)}", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    /**
     * Remembers [tree] for [doc] and keeps its read grant. Grants are released as soon as nothing needs them: the folder this
     * document used before (unless another document still uses it), and - past the most recent [HTML_TREE_LIMIT] folders -
     * the oldest ones, so the app never piles up access it no longer needs.
     */
    fun saveHtmlFolder(context: Context, doc: Uri, tree: Uri) {
        val p = prefs(context)
        val docKey = "html_tree_${keyFor(doc)}"
        val previous = p.getString(docKey, null)
        val order = readHtmlTreeOrder(p).filter { it != tree.toString() }.toMutableList()
        order.add(tree.toString())
        val eviction = GrantPolicy.evict(order, HTML_TREE_LIMIT)
        val kept = eviction.kept.toMutableList()
        val edit = p.edit().putString(docKey, tree.toString())
        val all = p.all
        for (old in eviction.evicted) {
            releaseHtmlGrant(context, old)
            for ((k, v) in all) if (isHtmlTreeKey(k) && v == old) edit.remove(k)
        }
        if (previous != null && previous != tree.toString() && previous !in eviction.evicted) {
            val remaining = all.filter { (k, v) -> isHtmlTreeKey(k) && k != docKey && v is String && v !in eviction.evicted }.values.map { it as String } + tree.toString()
            if (previous in GrantPolicy.unreferenced(listOf(previous), remaining)) {
                releaseHtmlGrant(context, previous)
                kept.remove(previous)
            }
        }
        edit.putString("html_tree_order", kept.joinToString("\n")).apply()
    }

    /** Forgets the folder of [doc] and releases its read grant unless another document still uses the same folder. */
    fun forgetHtmlFolder(context: Context, doc: Uri) {
        val p = prefs(context)
        val docKey = "html_tree_${keyFor(doc)}"
        val tree = p.getString(docKey, null)
        val edit = p.edit().remove(docKey)
        if (tree != null) {
            val remaining = p.all.filter { (k, v) -> isHtmlTreeKey(k) && k != docKey && v is String }.values.map { it as String }
            if (tree in GrantPolicy.unreferenced(listOf(tree), remaining)) {
                releaseHtmlGrant(context, tree)
                edit.putString("html_tree_order", readHtmlTreeOrder(p).filter { it != tree }.joinToString("\n"))
            }
        }
        edit.apply()
    }

    private fun isHtmlTreeKey(key: String) = key.startsWith("html_tree_") && key != "html_tree_order"

    private fun readHtmlTreeOrder(p: android.content.SharedPreferences): List<String> =
        (p.getString("html_tree_order", "") ?: "").split('\n').filter { it.isNotEmpty() }

    private fun releaseHtmlGrant(context: Context, tree: String) {
        runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(tree), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    // ---- media ----
    fun mediaPosition(context: Context, uri: Uri): Long = prefs(context).getLong("media_position_${keyFor(uri)}", 0L).coerceAtLeast(0L)
    fun saveMediaPosition(context: Context, uri: Uri, positionMs: Long) {
        prefs(context).edit().putLong("media_position_${keyFor(uri)}", positionMs.coerceAtLeast(0L)).apply()
    }

    fun videoSpeed(context: Context, uri: Uri): Float = prefs(context).getFloat("video_speed_${keyFor(uri)}", 1f)
    fun saveVideoSpeed(context: Context, uri: Uri, speed: Float) {
        prefs(context).edit().putFloat("video_speed_${keyFor(uri)}", speed).apply()
    }

    fun videoSubtitleDelay(context: Context, uri: Uri): Long = prefs(context).getLong("video_sub_delay_${keyFor(uri)}", 0L)
    fun saveVideoSubtitleDelay(context: Context, uri: Uri, ms: Long) {
        prefs(context).edit().putLong("video_sub_delay_${keyFor(uri)}", ms).apply()
    }
    /** 0 auto, 1 landscape, 2 portrait; remembered because the user chose it for videos in general. */
    fun videoOrientation(context: Context): Int = prefs(context).getInt("video_orientation", 0).coerceIn(0, 2)
    fun saveVideoOrientation(context: Context, mode: Int) { prefs(context).edit().putInt("video_orientation", mode.coerceIn(0, 2)).apply() }

    /** 0 off, 1 all videos, 2 this video (see VideoLogic.LoopMode); remembered for videos in general. */
    fun videoLoop(context: Context): Int = prefs(context).getInt("video_loop", 0).coerceIn(0, 2)
    fun saveVideoLoop(context: Context, mode: Int) { prefs(context).edit().putInt("video_loop", mode.coerceIn(0, 2)).apply() }

    /** The 3D viewer's backdrop ("dark", "grey" or "light") and whether its floor grid shows; remembered for 3D models in general. */
    fun model3dBackground(context: Context): String = prefs(context).getString("model3d_background", "dark")?.takeIf { it in setOf("dark", "grey", "light") } ?: "dark"
    fun saveModel3dBackground(context: Context, name: String) { prefs(context).edit().putString("model3d_background", name).apply() }
    fun model3dGrid(context: Context): Boolean = prefs(context).getBoolean("model3d_grid", true)
    fun saveModel3dGrid(context: Context, on: Boolean) { prefs(context).edit().putBoolean("model3d_grid", on).apply() }

    fun videoResizeMode(context: Context, uri: Uri): Int = prefs(context).getInt("video_resize_${keyFor(uri)}", 0)
    fun saveVideoResizeMode(context: Context, uri: Uri, mode: Int) {
        prefs(context).edit().putInt("video_resize_${keyFor(uri)}", mode).apply()
    }

    // ---- images ----
    /** 0 = fit screen, 1 = fit width; shared by every picture. */

    // ---- text / code / markdown / html ----
    fun textScrollY(context: Context, uri: Uri): Int = prefs(context).getInt("text_scroll_${keyFor(uri)}", 0).coerceAtLeast(0)
    fun saveTextScrollY(context: Context, uri: Uri, scrollY: Int) {
        prefs(context).edit().putInt("text_scroll_${keyFor(uri)}", scrollY.coerceAtLeast(0)).apply()
    }

    /**
     * Reading position as a character offset into the text actually shown, so it survives changes of text size and
     * word wrap. [variant] separates views whose text differs ("src" for source/code/plain, "md" for rendered Markdown).
     */
    fun textOffset(context: Context, uri: Uri, variant: String): Int =
        prefs(context).getInt("text_off_${variant}_${keyFor(uri)}", 0).coerceAtLeast(0)
    fun saveTextOffset(context: Context, uri: Uri, variant: String, offset: Int) {
        prefs(context).edit().putInt("text_off_${variant}_${keyFor(uri)}", offset.coerceAtLeast(0)).apply()
    }

    /** Top visible line of the large-file reader (0-based). -1 when never saved. */
    fun textLine(context: Context, uri: Uri): Long = prefs(context).getLong("text_line_${keyFor(uri)}", -1L)
    fun saveTextLine(context: Context, uri: Uri, line: Long) {
        prefs(context).edit().putLong("text_line_${keyFor(uri)}", line.coerceAtLeast(0)).apply()
    }

    /** Start of the hex page last viewed. */
    fun hexOffset(context: Context, uri: Uri): Long = prefs(context).getLong("hex_off_${keyFor(uri)}", 0L).coerceAtLeast(0L)
    fun saveHexOffset(context: Context, uri: Uri, offset: Long) {
        prefs(context).edit().putLong("hex_off_${keyFor(uri)}", offset.coerceAtLeast(0)).apply()
    }

    /**
     * Text size as a relative scale (1.0 = the reader's own baseline), shared by every text reader; see [TextScale]. Stored as a
     * scale rather than an absolute sp value. Users who had picked a size before this existed keep it: the old absolute size is
     * read once and converted (the legacy key is left alone, so downgrading never loses it).
     */
    fun textScale(context: Context): Float {
        val p = prefs(context)
        if (p.contains("text_scale_v2")) return TextScale.clamp(p.getFloat("text_scale_v2", TextScale.DEFAULT))
        if (p.contains("text_size_sp")) return TextScale.fromLegacySp(p.getFloat("text_size_sp", TextScale.NORMAL_BASE_SP))
        return TextScale.DEFAULT
    }
    fun saveTextScale(context: Context, scale: Float) { prefs(context).edit().putFloat("text_scale_v2", TextScale.clamp(scale)).apply() }
    fun wordWrap(context: Context): Boolean = prefs(context).getBoolean("text_word_wrap", false)
    fun saveWordWrap(context: Context, wrap: Boolean) { prefs(context).edit().putBoolean("text_word_wrap", wrap).apply() }

    /** Markdown: true = rendered, false = source. */
    /** JSON and CSV can be shown formatted/as a table (default) or as the raw text the file contains. */
    fun rawView(context: Context, uri: Uri): Boolean = prefs(context).getBoolean("raw_view_${keyFor(uri)}", false)
    fun saveRawView(context: Context, uri: Uri, raw: Boolean) {
        prefs(context).edit().putBoolean("raw_view_${keyFor(uri)}", raw).apply()
    }

    fun markdownRendered(context: Context, uri: Uri): Boolean = prefs(context).getBoolean("md_rendered_${keyFor(uri)}", true)
    fun saveMarkdownRendered(context: Context, uri: Uri, rendered: Boolean) {
        prefs(context).edit().putBoolean("md_rendered_${keyFor(uri)}", rendered).apply()
    }

    /** HTML: interactive (JavaScript) mode is opt-in per document. */
    fun htmlInteractive(context: Context, uri: Uri): Boolean = prefs(context).getBoolean("html_interactive_${keyFor(uri)}", false)
    fun saveHtmlInteractive(context: Context, uri: Uri, interactive: Boolean) {
        prefs(context).edit().putBoolean("html_interactive_${keyFor(uri)}", interactive).apply()
    }

    // ---- ZIP ----
    fun zipPath(context: Context, uri: Uri): String =
        prefs(context).getString("zip_path_${keyFor(uri)}", "").orEmpty()

    fun saveZipPath(context: Context, uri: Uri, path: String) {
        // Save only normalized relative archive paths; traversal is never persisted.
        val safe = ArchivePolicy.safeRelativePath(path)
        prefs(context).edit().putString("zip_path_${keyFor(uri)}", if (safe == null) "" else "$safe/").apply()
    }

    fun zipSortMode(context: Context): Int = prefs(context).getInt("zip_sort_mode", 0)
    fun saveZipSortMode(context: Context, mode: Int) { prefs(context).edit().putInt("zip_sort_mode", mode).apply() }

    // ---- comics (CBZ) ----
    fun comicPage(context: Context, uri: Uri): Int = prefs(context).getInt("cbz_page_${keyFor(uri)}", 0).coerceAtLeast(0)
    fun saveComicPage(context: Context, uri: Uri, page: Int) {
        prefs(context).edit().putInt("cbz_page_${keyFor(uri)}", page.coerceAtLeast(0)).apply()
    }

    /** 0 = single page, 1 = continuous vertical. */
    fun comicMode(context: Context, uri: Uri): Int = prefs(context).getInt("cbz_mode_${keyFor(uri)}", 0)
    fun saveComicMode(context: Context, uri: Uri, mode: Int) {
        prefs(context).edit().putInt("cbz_mode_${keyFor(uri)}", mode).apply()
    }

    fun comicRightToLeft(context: Context, uri: Uri): Boolean = prefs(context).getBoolean("cbz_rtl_${keyFor(uri)}", false)
    fun saveComicRightToLeft(context: Context, uri: Uri, rtl: Boolean) {
        prefs(context).edit().putBoolean("cbz_rtl_${keyFor(uri)}", rtl).apply()
    }

    // ---- Folder browsing prompt ----
    /** How many times the "see other photos in this folder" banner was dismissed; after two it stops appearing on its own. */
    fun siblingPromptDismissals(context: Context): Int = prefs(context).getInt("sibling_prompt_dismissed", 0)
    fun dismissSiblingPrompt(context: Context) { prefs(context).edit().putInt("sibling_prompt_dismissed", siblingPromptDismissals(context) + 1).apply() }

    // ---- Office-style documents ----
    // The old per-kind layout choice (reflow / all slides / fit columns) is gone; saved values under "office_alt_*" are simply never read.
    /** Word-processor documents: true = the Reading view (text reflowed), false (default) = real pages. One choice for all documents. */
    fun documentReading(context: Context): Boolean = prefs(context).getBoolean("document_reading_view", false)
    fun saveDocumentReading(context: Context, reading: Boolean) { prefs(context).edit().putBoolean("document_reading_view", reading).apply() }
    fun documentPosition(context: Context, uri: Uri): Int = prefs(context).getInt("doc_pos_${keyFor(uri)}", 0).coerceAtLeast(0)
    fun saveDocumentPosition(context: Context, uri: Uri, position: Int) {
        prefs(context).edit().putInt("doc_pos_${keyFor(uri)}", position.coerceAtLeast(0)).apply()
    }
}
