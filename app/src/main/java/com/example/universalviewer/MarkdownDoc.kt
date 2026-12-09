package com.example.universalviewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import com.example.universalviewer.md.Align
import com.example.universalviewer.md.Block
import com.example.universalviewer.md.Inline
import com.example.universalviewer.md.MarkdownDocument
import com.example.universalviewer.md.MarkdownInlineParser
import com.example.universalviewer.md.MarkdownParser
import com.example.universalviewer.md.MathText

/**
 * A rendered Markdown document: a vertical stack of selectable text runs, code boxes and (sideways-scrolling) tables.
 * Nothing in the source is ever executed or loaded: HTML is stripped by the parser, images are shown as captioned
 * placeholders (tapping a web image asks before opening it), and links always ask first.
 *
 * Every piece of readable text is registered in order, so the viewer can search and restore positions with a single
 * character offset into [plainText] even though the document is made of several views.
 */
class MarkdownDocView(context: Context, document: MarkdownDocument, private var baseSp: Float) : LinearLayout(context) {

    class Piece(val view: TextView, val scale: Float)

    private class Ctx(val quote: Int, val indent: Int, val depth: Int)

    private val palette = UvTheme.palette
    private val pieces = ArrayList<Piece>()
    private val anchors = HashMap<String, Pair<TextView, Int>>()
    private val slugCounts = HashMap<String, Int>()
    private val pendingAnchors = ArrayList<Pair<String, Int>>()
    private var run = SpannableStringBuilder()
    private var runAny = false
    private var highlight: Pair<TextView, BackgroundColorSpan>? = null

    var plainText: String = ""
        private set

    init {
        orientation = VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(28))
        val ctx = Ctx(0, 0, 0)
        blocks(document.blocks, ctx, first = true)
        flushRun(ctx)
        val text = StringBuilder()
        for (piece in pieces) text.append(piece.view.text).append('\n')
        plainText = text.toString()
    }

    private fun dp(v: Int) = ViewerUtils.dp(context, v)

    // ---- building -----------------------------------------------------------------------------------------

    private fun blocks(list: List<Block>, ctx: Ctx, first: Boolean, tight: Boolean = false) {
        var firstHere = first
        for (block in list) {
            if (!firstHere && !(tight && block is Block.ListBlock)) spacer(ctx, if (tight) 3 else 8)
            firstHere = false
            block(block, ctx)
        }
    }

    private fun block(block: Block, ctx: Ctx) {
        when (block) {
            is Block.Heading -> heading(block, ctx)
            is Block.Paragraph -> para(inlines(block.content), ctx)
            is Block.Quote -> blocks(block.blocks, Ctx(ctx.quote + 1, ctx.indent, ctx.depth), first = true)
            is Block.ListBlock -> list(block, ctx)
            is Block.Code -> codeBox(block.language, block.text, ctx, label = block.language.ifBlank { null })
            is Block.FrontMatter -> codeBox("yaml", block.text, ctx, label = "Front matter")
            is Block.Table -> tableBox(block, ctx)
            is Block.Math -> mathBlock(block, ctx)
            Block.Rule -> rule(ctx)
        }
    }

    private fun heading(h: Block.Heading, ctx: Ctx) {
        val sizes = floatArrayOf(1.65f, 1.4f, 1.22f, 1.1f, 1.0f, 0.92f)
        val content = inlines(h.content)
        val plain = MarkdownInlineParser.plain(h.content)
        var slug = MarkdownParser.slug(plain)
        val seen = slugCounts[slug] ?: 0
        slugCounts[slug] = seen + 1
        if (seen > 0) slug = "$slug-$seen"
        pendingAnchors.add(slug to run.length)
        content.setSpan(StyleSpan(Typeface.BOLD), 0, content.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        content.setSpan(RelativeSizeSpan(sizes[(h.level - 1).coerceIn(0, 5)]), 0, content.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (h.level >= 5) content.setSpan(ForegroundColorSpan(palette.secondary), 0, content.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        para(content, ctx)
    }

    private fun list(l: Block.ListBlock, ctx: Ctx) {
        val digits = if (l.ordered) (l.start + l.items.size - 1).toString().length + 1 else 1
        val gap = if (l.ordered) dp(14) + dp(8) * digits else dp(22)
        val bullets = arrayOf("•", "◦", "▪")
        for ((index, item) in l.items.withIndex()) {
            if (index > 0 && !l.tight) spacer(ctx, 8)
            val marker = when {
                item.task -> if (item.checked) "☑" else "☐"
                l.ordered -> "${l.start + index}."
                else -> bullets[ctx.depth % bullets.size]
            }
            val inner = Ctx(ctx.quote, ctx.indent + gap, ctx.depth + 1)
            val firstBlock = item.blocks.firstOrNull()
            if (firstBlock is Block.Paragraph) {
                val text = inlines(firstBlock.content)
                if (item.task && item.checked) text.setSpan(ForegroundColorSpan(palette.secondary), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                para(text, ctx, marker = Marker(marker, ctx.indent, gap, if (item.task) palette.accent else palette.secondary))
                blocks(item.blocks.drop(1), inner, first = false, tight = l.tight)
            } else {
                para(SpannableStringBuilder(""), ctx, marker = Marker(marker, ctx.indent, gap, palette.secondary))
                blocks(item.blocks, inner, first = true, tight = l.tight)
            }
        }
    }

    private fun mathBlock(m: Block.Math, ctx: Ctx) {
        val text = SpannableStringBuilder(MathText.toText(m.tex).ifBlank { m.tex })
        text.setSpan(TypefaceSpan("serif"), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(StyleSpan(Typeface.ITALIC), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(RelativeSizeSpan(1.12f), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        para(text, ctx)
    }

    private class Marker(val text: String, val x: Int, val gap: Int, val color: Int)

    private fun spacer(ctx: Ctx, heightDp: Int) {
        val sb = SpannableStringBuilder("")
        para(sb, ctx, spacerDp = heightDp)
    }

    /** Appends one paragraph (always ending in a newline) with the container decorations of [ctx]. */
    private fun para(content: CharSequence, ctx: Ctx, marker: Marker? = null, spacerDp: Int = 0) {
        val start = run.length
        run.append(content)
        run.append('\n')
        val end = run.length
        runAny = true
        val flags = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        if (spacerDp > 0) run.setSpan(AbsoluteSizeSpan(dp(spacerDp)), start, end, flags)
        repeat(ctx.quote) { run.setSpan(QuoteSpan(palette.quote, dp(3), dp(10)), start, end, flags) }
        if (marker != null) run.setSpan(ListMarkerSpan(marker.text, marker.x, marker.gap, marker.color), start, end, flags)
        else if (ctx.indent > 0) run.setSpan(LeadingMarginSpan.Standard(ctx.indent), start, end, flags)
    }

    private fun rule(ctx: Ctx) {
        flushRun(ctx)
        val v = View(context)
        v.setBackgroundColor((palette.tertiary and 0x00FFFFFF) or 0x66000000)
        val lp = LayoutParams(-1, dp(1))
        lp.setMargins(ctx.indent, dp(10), 0, dp(10))
        addView(v, lp)
    }

    // ---- inline content -----------------------------------------------------------------------------------

    private fun inlines(list: List<Inline>): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        append(sb, list)
        return sb
    }

    private fun append(sb: SpannableStringBuilder, list: List<Inline>) {
        val flags = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        for (node in list) {
            val start = sb.length
            when (node) {
                is Inline.Text -> sb.append(node.text)
                is Inline.Code -> {
                    sb.append(node.text.ifEmpty { " " })
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, flags)
                    sb.setSpan(BackgroundColorSpan(palette.inlineCodeBg), start, sb.length, flags)
                    sb.setSpan(RelativeSizeSpan(0.92f), start, sb.length, flags)
                }
                is Inline.Math -> {
                    sb.append(MathText.toText(node.tex).ifBlank { node.tex })
                    sb.setSpan(TypefaceSpan("serif"), start, sb.length, flags)
                    sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, flags)
                }
                is Inline.Emphasis -> { append(sb, node.children); sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, flags) }
                is Inline.Strong -> { append(sb, node.children); sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, flags) }
                is Inline.Strike -> { append(sb, node.children); sb.setSpan(StrikethroughSpan(), start, sb.length, flags) }
                is Inline.Link -> {
                    append(sb, node.children)
                    if (sb.length == start) sb.append(node.url)
                    sb.setSpan(spanFor(node.url), start, sb.length, flags)
                }
                is Inline.Image -> {
                    val label = if (node.alt.isBlank()) "Image" else "Image: ${node.alt}"
                    sb.append("▣ ").append(label)
                    val web = node.url.startsWith("http://", true) || node.url.startsWith("https://", true)
                    if (web) sb.setSpan(spanFor(node.url), start, sb.length, flags)
                    else sb.setSpan(ForegroundColorSpan(palette.secondary), start, sb.length, flags)
                    sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, flags)
                }
                Inline.LineBreak -> sb.append('\n')
            }
        }
    }

    private fun spanFor(url: String): ClickableSpan {
        if (url.startsWith("#")) {
            val slug = MarkdownParser.slug(runCatching { java.net.URLDecoder.decode(url.substring(1), "UTF-8") }.getOrDefault(url.substring(1)))
            return object : ClickableSpan() {
                override fun onClick(widget: View) { if (!jumpTo(slug)) Toast.makeText(context, "That section isn't in this document", Toast.LENGTH_SHORT).show() }
                override fun updateDrawState(ds: android.text.TextPaint) { ds.color = ViewerUtils.LINK; ds.isUnderlineText = true }
            }
        }
        return LinkSupport.confirmedSpan(url)
    }

    // ---- runs and boxes -----------------------------------------------------------------------------------

    private fun textView(scale: Float = 1f): TextView = TextView(context).apply {
        setTextColor(ViewerUtils.FOREGROUND)
        textSize = baseSp * scale
        setLineSpacing(0f, 1.22f)
        setTextIsSelectable(true)
        movementMethod = LinkSupport.SelectableLinks
        highlightColor = palette.selection
    }

    private fun flushRun(ctx: Ctx) {
        if (!runAny) { pendingAnchors.clear(); return }
        // The trailing newline of the last paragraph would add an empty line at the end of the view.
        if (run.isNotEmpty() && run[run.length - 1] == '\n') run.delete(run.length - 1, run.length)
        val tv = textView()
        tv.setText(run, TextView.BufferType.SPANNABLE)
        addView(tv, LayoutParams(-1, -2))
        pieces.add(Piece(tv, 1f))
        for ((slug, offset) in pendingAnchors) anchors.putIfAbsent(slug, tv to offset.coerceAtMost(run.length))
        pendingAnchors.clear()
        run = SpannableStringBuilder()
        runAny = false
    }

    private fun boxMargins(ctx: Ctx): LayoutParams {
        val lp = LayoutParams(-1, -2)
        lp.setMargins(ctx.indent + ctx.quote * dp(13), dp(6), 0, dp(6))
        return lp
    }

    private fun codeBox(language: String, code: String, ctx: Ctx, label: String?) {
        flushRun(ctx)
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(palette.codeGutter) }
            setPadding(dp(12), dp(8), dp(12), dp(10))
        }
        val head = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(context).apply {
            text = label?.lowercase() ?: "code"
            textSize = 11f
            setTextColor(palette.tertiary)
        }
        head.addView(title, LayoutParams(0, -2, 1f))
        val copy = TextView(context).apply {
            text = "Copy"
            textSize = 12f
            setTextColor(palette.accent)
            setPadding(dp(10), dp(4), dp(2), dp(4))
            setOnClickListener {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("code", code))
                Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
        head.addView(copy, LayoutParams(-2, -2))
        box.addView(head, LayoutParams(-1, -2))

        val tv = textView(CODE_SCALE).apply {
            typeface = Typeface.MONOSPACE
            setHorizontallyScrolling(true)
            setLineSpacing(0f, 1.1f)
        }
        val shown: CharSequence = if (code.length <= HIGHLIGHT_LIMIT && language.isNotBlank()) {
            SyntaxHighlighter.highlight(code, extensionFor(language), palette.dark)
        } else code
        tv.setText(shown, TextView.BufferType.SPANNABLE)
        val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(tv, ViewGroup.LayoutParams(-2, -2)) }
        box.addView(scroll, LayoutParams(-1, -2))
        addView(box, boxMargins(ctx))
        pieces.add(Piece(tv, CODE_SCALE))
    }

    private fun tableBox(t: Block.Table, ctx: Ctx) {
        flushRun(ctx)
        val grid = TableLayout(context)
        grid.setBackgroundColor((palette.tertiary and 0x00FFFFFF) or 0x55000000)
        grid.setPadding(dp(1), dp(1), 0, 0)
        val maxCell = (resources.displayMetrics.widthPixels * 0.62f).toInt().coerceIn(dp(140), dp(320))
        fun cell(content: List<Inline>, align: Align, header: Boolean): TextView {
            val tv = textView(TABLE_SCALE)
            val sb = inlines(content)
            if (header) sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            tv.setText(sb, TextView.BufferType.SPANNABLE)
            tv.setPadding(dp(10), dp(6), dp(10), dp(6))
            tv.maxWidth = maxCell
            tv.gravity = when (align) {
                Align.RIGHT -> Gravity.END or Gravity.TOP
                Align.CENTER -> Gravity.CENTER_HORIZONTAL or Gravity.TOP
                else -> Gravity.START or Gravity.TOP
            }
            tv.setBackgroundColor(if (header) palette.tableHeader else palette.background)
            pieces.add(Piece(tv, TABLE_SCALE))
            return tv
        }
        fun row(cells: List<List<Inline>>, header: Boolean) {
            val tr = TableRow(context)
            for ((c, content) in cells.withIndex()) {
                val lp = TableRow.LayoutParams(-2, -1)
                lp.setMargins(0, 0, dp(1), dp(1))
                tr.addView(cell(content, t.aligns.getOrElse(c) { Align.NONE }, header), lp)
            }
            grid.addView(tr)
        }
        row(t.header, true)
        val shownRows = minOf(t.rows.size, MAX_TABLE_ROWS)
        for (r in 0 until shownRows) row(t.rows[r], false)
        val box = LinearLayout(context).apply { orientation = VERTICAL }
        val scroll = HorizontalScrollView(context).apply { addView(grid, ViewGroup.LayoutParams(-2, -2)) }
        box.addView(scroll, LayoutParams(-1, -2))
        if (t.rows.size > shownRows) {
            val more = TextView(context).apply {
                text = "Showing the first ${"%,d".format(shownRows)} of ${"%,d".format(t.rows.size)} rows. Open the file as CSV or text to see everything."
                textSize = 12f
                setTextColor(palette.secondary)
                setPadding(0, dp(6), 0, 0)
            }
            box.addView(more, LayoutParams(-1, -2))
        }
        addView(box, boxMargins(ctx))
    }

    // ---- positions, search, size --------------------------------------------------------------------------

    private fun pieceStart(index: Int): Int {
        var total = 0
        for (i in 0 until index) total += pieces[i].view.text.length + 1
        return total
    }

    private fun locate(offset: Int): Pair<Piece, Int>? {
        var total = 0
        for (piece in pieces) {
            val len = piece.view.text.length
            if (offset <= total + len) return piece to (offset - total).coerceIn(0, len)
            total += len + 1
        }
        return pieces.lastOrNull()?.let { it to it.view.text.length }
    }

    private fun topInDoc(view: View): Int {
        val r = Rect(0, 0, view.width, view.height)
        offsetDescendantRectToMyCoords(view, r)
        return r.top
    }

    /** Top of the line holding [offset], in this view's coordinates; -1 before layout. */
    fun yOfOffset(offset: Int): Int {
        val (piece, local) = locate(offset) ?: return -1
        val layout = piece.view.layout ?: return -1
        val line = layout.getLineForOffset(local.coerceAtMost(piece.view.text.length))
        return topInDoc(piece.view) + piece.view.paddingTop + layout.getLineTop(line)
    }

    /** The offset of the first line at or below [y] (this view's coordinates). */
    fun offsetAtY(y: Int): Int {
        var total = 0
        for (piece in pieces) {
            val top = topInDoc(piece.view)
            val layout = piece.view.layout
            if (layout != null && top + piece.view.height > y) {
                // Table cells sit side by side; prefer the first piece whose box reaches y.
                val local = (y - top - piece.view.paddingTop).coerceAtLeast(0)
                val line = layout.getLineForVertical(local)
                return total + layout.getLineStart(line)
            }
            total += piece.view.text.length + 1
        }
        return 0
    }

    fun showMatch(start: Int, length: Int) {
        clearMatch()
        val (piece, local) = locate(start) ?: return
        val spannable = piece.view.text as? Spannable ?: return
        val end = (local + length).coerceAtMost(spannable.length)
        if (local >= end) return
        val span = BackgroundColorSpan(palette.searchHit)
        spannable.setSpan(span, local, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        highlight = piece.view to span
    }

    fun clearMatch() {
        val h = highlight ?: return
        (h.first.text as? Spannable)?.removeSpan(h.second)
        highlight = null
    }

    fun setBaseSize(sp: Float) {
        baseSp = sp
        for (piece in pieces) piece.view.textSize = sp * piece.scale
    }

    /** Scrolls the enclosing ScrollView to the heading with this slug. */
    fun jumpTo(slug: String): Boolean {
        val (tv, offset) = anchors[slug] ?: return false
        val layout = tv.layout
        val y = topInDoc(tv) + (layout?.let { it.getLineTop(it.getLineForOffset(offset.coerceAtMost(tv.text.length))) } ?: 0)
        (parent as? ScrollView)?.smoothScrollTo(0, (y - dp(8)).coerceAtLeast(0))
        return true
    }

    // ---- list marker span ---------------------------------------------------------------------------------

    private class ListMarkerSpan(val marker: String, val x: Int, val gap: Int, val color: Int) : LeadingMarginSpan {
        override fun getLeadingMargin(first: Boolean): Int = x + gap
        override fun drawLeadingMargin(c: Canvas, p: Paint, xx: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
                                       text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout) {
            // Only the very first line of the item gets the marker, even when a hard break splits the paragraph.
            val spanned = text as? Spanned ?: return
            if (spanned.getSpanStart(this) != start) return
            val old = p.color
            val oldStyle = p.style
            p.color = color
            p.style = Paint.Style.FILL
            val w = p.measureText(marker)
            val pad = gap * 0.28f
            val px = if (dir > 0) xx + x + gap - w - pad else xx - x - gap + pad
            c.drawText(marker, px, baseline.toFloat(), p)
            p.color = old
            p.style = oldStyle
        }
    }

    companion object {
        private const val CODE_SCALE = 0.86f
        private const val TABLE_SCALE = 0.92f
        private const val HIGHLIGHT_LIMIT = 60_000
        const val MAX_TABLE_ROWS = 1_000

        fun extensionFor(language: String): String = when (language.lowercase()) {
            "python", "py", "python3" -> "py"
            "kotlin", "kt" -> "kt"
            "java" -> "java"
            "javascript", "js", "jsx", "node" -> "js"
            "typescript", "ts", "tsx" -> "ts"
            "bash", "sh", "shell", "zsh", "console", "powershell", "ps1" -> "sh"
            "json", "json5", "jsonc" -> "json"
            "yaml", "yml" -> "yaml"
            "html", "xml", "svg" -> "html"
            "css", "scss", "less" -> "css"
            "sql" -> "sql"
            "c", "cpp", "c++", "h", "cc" -> "c"
            "rust", "rs" -> "rs"
            "go", "golang" -> "go"
            "swift" -> "swift"
            "ruby", "rb" -> "rb"
            "php" -> "php"
            "lua" -> "lua"
            "dart" -> "dart"
            "latex", "tex" -> "tex"
            else -> language.lowercase()
        }
    }
}
