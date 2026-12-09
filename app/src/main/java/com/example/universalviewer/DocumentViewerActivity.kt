package com.example.universalviewer

import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import java.io.ByteArrayOutputStream
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.zip.ZipArchive
import com.example.universalviewer.zip.ZipEncryptedException
import com.example.universalviewer.zip.ZipFormatException
import com.example.universalviewer.zip.ZipLimitException

/**
 * Documents that are not a picture, a PDF or plain text:
 *
 * - RTF, and DOCX / XLSX / PPTX / ODT / ODS / ODP files that [OfficeViewerActivity] could not render: a simplified
 *   text-only reader (see [OfficeText], [RtfText]) with the words and cell values.
 * - Legacy binary Office files, EPUB, APK, JAR and archive formats this build cannot open: an information screen
 *   that says so, with a way to open the file in another app and, for ZIP-based packages, to browse inside.
 */
class DocumentViewerActivity : AppCompatActivity() {

    private companion object {
        const val MAX_PACKAGE_BYTES = 128L * 1024 * 1024
        const val MAX_RTF_BYTES = 8 * 1024 * 1024
        const val SEARCH_HIGHLIGHT = 0x66FFD54F
    }

    private lateinit var uri: Uri
    private lateinit var fileName: String
    private lateinit var extension: String
    private lateinit var content: FrameLayout
    private var textView: TextView? = null
    private var scroller: ScrollView? = null
    private var table: TableView? = null
    private var highlight: BackgroundColorSpan? = null
    private var lastQuery = ""
    private var lastMatchEnd = 0
    private var sheetNames: List<String> = emptyList()
    private var sheetChips: List<TextView> = emptyList()
    private var sheets: List<OfficeText.Sheet> = emptyList()
    private var currentSheet = 0
    private var loadedKind = Kind.NONE

    private enum class Kind { NONE, TEXT, SHEETS, INFO }

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.installFinishOnBack(this)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Document"
        extension = FileTypeDetector.extensionOf(fileName)

        ViewerUi.edgeToEdge(this)
        val root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        val toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { finish() },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri) },
            onOpenWith = { openWithOther() },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName),
            actions = listOf(ToolbarAction("Search", R.drawable.ic_search) { showSearch() })
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        content.addView(ViewerUi.loadingScreen(this, "Opening…"), ViewGroup.LayoutParams(-1, -1))
        Thread({ load() }, "uv-document-load").start()
    }

    private fun openWithOther() =
        ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName))

    // ---- loading ------------------------------------------------------------------------------------------

    private fun load() {
        try {
            when {
                OfficeText.isSupported(extension) -> loadPackage()
                extension == "rtf" -> loadRtf()
                else -> runOnUiThread { showInfo() }
            }
        } catch (e: Exception) {
            runOnUiThread { showInfo(problem = "The file could not be read (${e.javaClass.simpleName}).") }
        }
    }

    private fun loadPackage() {
        val parts = LinkedHashMap<String, String>()
        var total = 0L
        var seenEntries = 0
        var notAZip = false
        var tooLarge = false
        try {
            // Central-directory access: only the few XML parts we need are inflated, each capped at MAX_PART_BYTES.
            val source = AndroidSources.open(this, uri, spillTag = "doc")
            val zip = try { ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_ENTRIES) } catch (e: Throwable) { source.close(); throw e }
            zip.use { archive ->
                for (entry in archive.entries) {
                    seenEntries++
                    val name = ArchivePolicy.safeRelativePath(entry.name)
                    if (name == null || entry.isDirectory || !OfficeText.wanted(extension, name)) continue
                    if (entry.encrypted) { notAZip = true; continue }
                    val bytes = try {
                        archive.readBytes(entry, OfficeText.MAX_PART_BYTES.toLong())
                    } catch (e: ZipLimitException) { tooLarge = true; break }
                    total += bytes.size
                    if (total > MAX_PACKAGE_BYTES) { tooLarge = true; break }
                    parts[name] = String(bytes, Charsets.UTF_8)
                }
            }
        } catch (e: ZipFormatException) {
            notAZip = true
        } catch (e: ZipEncryptedException) {
            notAZip = true
        } catch (e: ZipLimitException) {
            tooLarge = true
        }
        if (tooLarge) {
            runOnUiThread { showInfo(problem = "The document's text is too large to read here.") }
            return
        }
        if (parts.isEmpty()) {
            val head = readHead(8)
            val ole = head.size >= 4 && head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() && head[2] == 0x11.toByte() && head[3] == 0xE0.toByte()
            val message = when {
                ole -> "This file is a password-protected Office document (or an old binary format). It can't be read here."
                notAZip -> "This file isn't a readable ${extension.uppercase()} package. It may be damaged or password-protected."
                else -> "No readable content was found in this ${extension.uppercase()} file."
            }
            runOnUiThread { showInfo(problem = message) }
            return
        }
        val result = OfficeText.parse(extension, parts)
        runOnUiThread {
            when (result) {
                is OfficeText.Result.Text -> showText(buildText(result.blocks), banner = true)
                is OfficeText.Result.Spreadsheet -> showSheets(result.sheets)
                is OfficeText.Result.Failed -> showInfo(problem = result.reason + ".")
            }
        }
    }

    private fun loadRtf() {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readNBytesCompat(MAX_RTF_BYTES + 1) } ?: ByteArray(0)
        if (!RtfText.looksLikeRtf(bytes.copyOf(minOf(bytes.size, 16)))) {
            runOnUiThread { showInfo(problem = "This file doesn't look like RTF.") }
            return
        }
        val clipped = bytes.size > MAX_RTF_BYTES
        val text = RtfText.extract(String(if (clipped) bytes.copyOf(MAX_RTF_BYTES) else bytes, Charsets.ISO_8859_1))
        runOnUiThread {
            if (text.isBlank()) showInfo(problem = "No readable text was found in this RTF file.")
            else showText(SpannableStringBuilder(text), banner = true, extraNote = if (clipped) "Only the first 8 MB was read." else null)
        }
    }

    private fun readHead(count: Int): ByteArray =
        try { contentResolver.openInputStream(uri)?.use { it.readNBytesCompat(count) } ?: ByteArray(0) } catch (_: Exception) { ByteArray(0) }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        var total = 0
        while (total < max) {
            val n = read(buf, 0, minOf(buf.size, max - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    // ---- text ---------------------------------------------------------------------------------------------

    private fun buildText(blocks: List<OfficeText.Block>): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        for (block in blocks) {
            when (block) {
                is OfficeText.Block.Para -> {
                    if (block.bullet) sb.append("•  ")
                    val start = sb.length
                    sb.append(block.text)
                    if (block.heading > 0) {
                        val scale = when (block.heading) { 1 -> 1.5f; 2 -> 1.3f; 3 -> 1.15f; else -> 1.08f }
                        sb.setSpan(RelativeSizeSpan(scale), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.append("\n\n")
                    } else {
                        sb.append(if (block.bullet) "\n" else "\n\n")
                    }
                }
                is OfficeText.Block.Table -> {
                    val start = sb.length
                    for (row in block.rows) sb.append(row.joinToString("  │  ") { it.replace('\n', ' ') }).append('\n')
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.append('\n')
                }
            }
        }
        return sb
    }

    private fun showText(text: CharSequence, banner: Boolean, extraNote: String? = null) {
        loadedKind = Kind.TEXT
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (banner) {
            val note = "Simplified text view: layout, images, charts and formatting aren't shown." + (extraNote?.let { " $it" } ?: "")
            column.addView(TextView(this).apply {
                this.text = note
                textSize = 12.5f
                setTextColor(ViewerUtils.SECONDARY)
                background = ViewerUi.glassBackground(this@DocumentViewerActivity, 14)
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(4), dp(12), dp(4)) })
        }
        val tv = TextView(this).apply {
            setTextColor(ViewerUtils.FOREGROUND)
            textSize = 16f
            setLineSpacing(0f, 1.2f)
            setPadding(dp(20), dp(14), dp(20), dp(28))
            setTextIsSelectable(true)
            this.text = text
        }
        textView = tv
        val scroll = ScrollView(this).apply {
            setBackgroundColor(ViewerUtils.BACKGROUND)
            isFillViewport = true
            addView(tv, ViewGroup.LayoutParams(-1, -2))
        }
        scroller = scroll
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        content.removeAllViews()
        content.addView(column, ViewGroup.LayoutParams(-1, -1))
        val saved = ViewerStateStore.documentPosition(this, uri)
        if (saved > 0) scrollToOffset(saved)
    }

    private fun scrollToOffset(offset: Int, anchor: Float = 0f) {
        val tv = textView ?: return
        val sc = scroller ?: return
        tv.doOnLayout {
            sc.post {
                val layout = tv.layout ?: return@post
                val line = layout.getLineForOffset(offset.coerceIn(0, tv.text.length))
                sc.scrollTo(0, (layout.getLineTop(line) + tv.paddingTop - (sc.height * anchor).toInt()).coerceAtLeast(0))
            }
        }
    }

    private fun topOffset(): Int {
        val tv = textView ?: return 0
        val sc = scroller ?: return 0
        val layout = tv.layout ?: return 0
        return layout.getLineStart(layout.getLineForVertical((sc.scrollY - tv.paddingTop).coerceAtLeast(0)))
    }

    // ---- spreadsheets -------------------------------------------------------------------------------------

    private fun showSheets(list: List<OfficeText.Sheet>) {
        loadedKind = Kind.SHEETS
        sheets = list
        sheetNames = list.map { it.name }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(TextView(this).apply {
            text = "Text-only view: cell values as stored. Formulas show their last saved result; dates may appear as numbers."
            textSize = 12.5f
            setTextColor(ViewerUtils.SECONDARY)
            background = ViewerUi.glassBackground(this@DocumentViewerActivity, 14)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(4), dp(12), dp(4)) })

        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = ArrayList<TextView>()
        sheetNames.forEachIndexed { i, name ->
            val chip = ViewerUi.chip(this, name) { selectSheet(i) }
            chips.add(chip)
            chipRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        sheetChips = chips
        if (sheets.size > 1) {
            column.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(dp(12), dp(4), dp(12), dp(8))
                addView(chipRow)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        val frame = FrameLayout(this)
        frame.tag = "sheet-frame"
        column.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        content.removeAllViews()
        content.addView(column, ViewGroup.LayoutParams(-1, -1))
        selectSheet(ViewerStateStore.documentPosition(this, uri).coerceIn(0, sheets.size - 1), frame)
    }

    private fun selectSheet(index: Int, frameArg: FrameLayout? = null) {
        val frame = frameArg ?: content.findViewWithTag<FrameLayout>("sheet-frame") ?: return
        currentSheet = index
        sheetChips.forEachIndexed { i, chip ->
            chip.background = ViewerUi.pillBackground(this, filled = i == index)
            chip.setTextColor(if (i == index) ViewerUtils.ON_ACCENT else ViewerUtils.FOREGROUND)
        }
        val rows = sheets[index].rows
        frame.removeAllViews()
        if (rows.isEmpty()) {
            frame.addView(ViewerUi.messageView(this, "This sheet is empty.", true), ViewGroup.LayoutParams(-1, -1))
            table = null
            return
        }
        val view = TableView(this)
        view.setData(rows, CsvParser.looksLikeHeader(rows))
        table = view
        frame.addView(view, ViewGroup.LayoutParams(-1, -1))
    }

    // ---- info screen --------------------------------------------------------------------------------------

    private fun showInfo(problem: String? = null) {
        loadedKind = Kind.INFO
        val ext = extension
        val zipBased = ext in setOf("epub", "apk", "jar", "aar", "xpi", "war") || problem != null && ext in setOf("docx", "xlsx", "pptx", "odt", "ods", "odp")
        val (title, body) = describe(ext)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(32), dp(40), dp(32), dp(32))
        }
        column.addView(ImageView(this).apply {
            background = ViewerUi.glassBackground(this@DocumentViewerActivity, 22)
            setImageDrawable(ViewerUi.icon(this@DocumentViewerActivity, if (ext in setOf("epub", "apk", "jar", "7z", "rar", "tar", "gz", "bz2", "xz", "zst")) R.drawable.ic_archive else R.drawable.ic_doc))
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
        }, LinearLayout.LayoutParams(dp(80), dp(80)))
        column.addView(TextView(this).apply {
            text = title
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(ViewerUtils.FOREGROUND)
            setPadding(0, dp(20), 0, dp(8))
        }, LinearLayout.LayoutParams(-1, -2))
        column.addView(TextView(this).apply {
            text = listOfNotNull(problem, body).joinToString("\n\n")
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            setTextColor(ViewerUtils.SECONDARY)
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(-1, -2))
        column.addView(ViewerUi.pillButton(this, "Open with another app", primary = true) { openWithOther() },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(28) })
        if (zipBased) {
            column.addView(ViewerUi.pillButton(this, "Browse contents", primary = false) { browseContents() },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
        }
        content.removeAllViews()
        content.addView(ScrollView(this).apply {
            background = ViewerUi.appBackground(this@DocumentViewerActivity)
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(-1, -2))
        }, ViewGroup.LayoutParams(-1, -1))
    }

    private fun describe(ext: String): Pair<String, String> = when (ext) {
        "doc", "dot" -> "Word 97–2003 document" to "This older binary format can't be read here. Save it as DOCX or ODT and it will open with its full layout."
        "xls", "xlt" -> "Excel 97–2003 workbook" to "This older binary format can't be read here. Save it as XLSX or ODS and it will open as a full spreadsheet."
        "ppt", "pps" -> "PowerPoint 97–2003 presentation" to "This older binary format can't be read here. Save it as PPTX or ODP and it will open as slides."
        "epub" -> "EPUB book" to "Reading EPUB books isn't supported yet. You can browse the files inside it or open it in a reading app."
        "apk" -> "Android package" to "Shown as an archive only. It is never installed or run from here."
        "jar", "aar", "war" -> "Java archive" to "Shown as an archive only. Nothing inside is run."
        "7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst" -> "Archive" to "This archive format isn't supported in this build. Only ZIP and CBZ archives can be browsed."
        "cbr", "cb7" -> "Comic archive" to "Only CBZ (ZIP-based) comics can be read here."
        else -> (ext.uppercase().ifBlank { "This file" } + " file") to "This viewer has no reader for this file type."
    }

    private fun browseContents() {
        val intent = Intent(this, ZipViewerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            setDataAndType(uri, FileTypeDetector.mimeForName(fileName))
            clipData = ClipData.newRawUri(fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }

    // ---- search -------------------------------------------------------------------------------------------

    private fun showSearch() {
        if (loadedKind != Kind.TEXT && loadedKind != Kind.SHEETS) {
            Toast.makeText(this, "There is nothing to search here", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = if (loadedKind == Kind.SHEETS) "Find in this sheet" else "Find in document"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            setText(lastQuery)
            selectAll()
            setTextColor(ViewerUtils.FOREGROUND)
            setHintTextColor(ViewerUtils.TERTIARY)
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input, ViewGroup.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(this)
            .setTitle("Find")
            .setView(frame)
            .setPositiveButton("Find next") { _, _ ->
                val q = input.text.toString()
                if (q.isBlank()) return@setPositiveButton
                if (q != lastQuery) lastMatchEnd = 0
                lastQuery = q
                if (loadedKind == Kind.SHEETS) findInSheet(q) else findInText(q)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun findInText(query: String) {
        val tv = textView ?: return
        val spannable = tv.text as? Spannable ?: return
        val text = spannable.toString()
        var hit = text.indexOf(query, lastMatchEnd, ignoreCase = true)
        if (hit < 0 && lastMatchEnd > 0) hit = text.indexOf(query, 0, ignoreCase = true)
        if (hit < 0) {
            Toast.makeText(this, "Not found", Toast.LENGTH_SHORT).show()
            return
        }
        highlight?.let { spannable.removeSpan(it) }
        val span = BackgroundColorSpan(SEARCH_HIGHLIGHT)
        spannable.setSpan(span, hit, hit + query.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        highlight = span
        lastMatchEnd = hit + query.length
        scrollToOffset(hit, anchor = 0.3f)
    }

    private fun findInSheet(query: String) {
        val view = table ?: return
        val count = view.search(query)
        if (count == 0) Toast.makeText(this, "Not found", Toast.LENGTH_SHORT).show()
        else {
            // Repeating Find next steps through the matching rows.
            if (lastMatchEnd > 0) view.step(true)
            lastMatchEnd = 1
            Toast.makeText(this, "$count matching rows", Toast.LENGTH_SHORT).show()
        }
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------

    override fun onPause() {
        when (loadedKind) {
            Kind.TEXT -> ViewerStateStore.saveDocumentPosition(this, uri, topOffset())
            Kind.SHEETS -> ViewerStateStore.saveDocumentPosition(this, uri, currentSheet)
            else -> {}
        }
        super.onPause()
    }

    override fun onDestroy() {
        textView = null
        scroller = null
        table = null
        super.onDestroy()
    }
}
