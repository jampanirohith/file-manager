package com.example.universalviewer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.example.universalviewer.pdf.PdfViewState
import com.example.universalviewer.util.StatePolicy
import java.security.MessageDigest

/**
 * Small private store for per-document restore state and a few global viewer preferences.
 * There is deliberately no listing API: this must never turn into a "recent files" screen.
 *
 * Identity is the canonical URI string. Two different provider URIs for the same physical file cannot
 * be proven equal without reading the file, so they keep separate state (plan section 3.3 caveat).
 */
object ViewerStateStore {
    private const val PREFS = "universal_viewer_state_v1"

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
    fun pdfView(context: Context, uri: Uri): PdfViewState {
        val p = prefs(context)
        val key = keyFor(uri)
        val page = p.getInt("pdf_page_$key", 0).coerceAtLeast(0)
        return PdfViewState(
            page,
            p.getFloat("pdf_yf_$key", 0f).coerceIn(0f, 1f),
            p.getFloat("pdf_xf_$key", 0.5f).coerceIn(0f, 1f),
            p.getFloat("pdf_zoom_$key", 1f).coerceIn(1f, 8f)
        )
    }

    fun savePdfView(context: Context, uri: Uri, s: PdfViewState) {
        val key = keyFor(uri)
        prefs(context).edit()
            .putInt("pdf_page_$key", s.page.coerceAtLeast(0))
            .putFloat("pdf_yf_$key", s.yFraction.coerceIn(0f, 1f))
            .putFloat("pdf_xf_$key", s.xFraction.coerceIn(0f, 1f))
            .putFloat("pdf_zoom_$key", s.zoom.coerceIn(1f, 8f))
            .apply()
    }

    /** Page layout, shared by every PDF: 0 = relative page sizes (default), 1 = fit width, 2 = fit page. */
    // Versioned key intentionally resets the pre-dock reader's persisted Fit width choice once. Relative page
    // sizes is the safe default for mixed-size PDFs; the user can still choose and persist another mode.
    fun pdfFit(context: Context): Int = prefs(context).getInt("pdf_fit_v3", 0).coerceIn(0, 2)
    fun savePdfFit(context: Context, mode: Int) { prefs(context).edit().putInt("pdf_fit_v3", mode.coerceIn(0, 2)).apply() }

    // ---- HTML local files ----
    private const val HTML_TREE_LIMIT = 24

    /** The folder the user granted for this HTML document's companion files, if any. */
    fun htmlFolder(context: Context, uri: Uri): Uri? =
        prefs(context).getString("html_tree_${keyFor(uri)}", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    /**
     * Remembers [tree] for [doc] and keeps its read grant. Only the most recent [HTML_TREE_LIMIT] folders keep a persisted
     * grant: older ones are released so the app never piles up access it no longer needs.
     */
    fun saveHtmlFolder(context: Context, doc: Uri, tree: Uri) {
        val p = prefs(context)
        val order = (p.getString("html_tree_order", "") ?: "").split('\n').filter { it.isNotEmpty() && it != tree.toString() }.toMutableList()
        order.add(tree.toString())
        val edit = p.edit().putString("html_tree_${keyFor(doc)}", tree.toString())
        while (order.size > HTML_TREE_LIMIT) {
            val old = order.removeAt(0)
            runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(old), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            for ((k, v) in p.all) if (k.startsWith("html_tree_") && k != "html_tree_order" && v == old) edit.remove(k)
        }
        edit.putString("html_tree_order", order.joinToString("\n")).apply()
    }

    fun forgetHtmlFolder(context: Context, doc: Uri) {
        prefs(context).edit().remove("html_tree_${keyFor(doc)}").apply()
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

    fun videoResizeMode(context: Context, uri: Uri): Int = prefs(context).getInt("video_resize_${keyFor(uri)}", 0)
    fun saveVideoResizeMode(context: Context, uri: Uri, mode: Int) {
        prefs(context).edit().putInt("video_resize_${keyFor(uri)}", mode).apply()
    }

    // ---- images ----
    /** 0 = fit screen, 1 = fit width; shared by every picture. */
    fun imageFit(context: Context): Int = prefs(context).getInt("image_fit", 0).coerceIn(0, 1)
    fun saveImageFit(context: Context, mode: Int) { prefs(context).edit().putInt("image_fit", mode.coerceIn(0, 1)).apply() }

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

    fun textSizeSp(context: Context): Float = prefs(context).getFloat("text_size_sp", 15f).coerceIn(10f, 30f)
    fun saveTextSizeSp(context: Context, sp: Float) { prefs(context).edit().putFloat("text_size_sp", sp).apply() }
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
    /** true = the alternate layout (reflow / one slide at a time / fit columns); per kind: 0 document, 1 slides, 2 sheets. */
    fun officeAltLayout(context: Context, kind: Int): Boolean = prefs(context).getBoolean("office_alt_$kind", false)
    fun saveOfficeAltLayout(context: Context, kind: Int, alt: Boolean) { prefs(context).edit().putBoolean("office_alt_$kind", alt).apply() }
    fun documentPosition(context: Context, uri: Uri): Int = prefs(context).getInt("doc_pos_${keyFor(uri)}", 0).coerceAtLeast(0)
    fun saveDocumentPosition(context: Context, uri: Uri, position: Int) {
        prefs(context).edit().putInt("doc_pos_${keyFor(uri)}", position.coerceAtLeast(0)).apply()
    }
}
