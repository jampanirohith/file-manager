package com.personalserver.app.office

import java.util.Locale

/** Shared HTML / CSS helpers for the Office renderers. */
internal object Html {

    fun esc(s: CharSequence): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) when (ch) {
            '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;"); '\'' -> sb.append("&#39;")
            '\u0000', '\u0001', '\u0002', '\u0003', '\u0004', '\u0005', '\u0006', '\u0007', '\u0008', '\u000B', '\u000C', '\u000E', '\u000F' -> {}
            else -> sb.append(ch)
        }
        return sb.toString()
    }

    /** Text with spaces preserved where they matter (runs of spaces, leading/trailing). */
    fun escSpaces(s: String): String {
        val e = esc(s)
        if (!e.contains("  ") && !e.startsWith(" ") && !e.endsWith(" ")) return e
        val sb = StringBuilder(e.length + 8)
        for (i in e.indices) {
            val c = e[i]
            if (c == ' ' && (i == 0 || i == e.length - 1 || e[i - 1] == ' ' || e[i + 1] == ' ')) sb.append("&nbsp;") else sb.append(c)
        }
        return sb.toString()
    }

    fun num(v: Double): String {
        val r = Math.round(v * 100.0) / 100.0
        return if (r == Math.floor(r) && Math.abs(r) < 1e9) r.toLong().toString() else String.format(Locale.US, "%.2f", r).trimEnd('0').trimEnd('.')
    }

    fun pt(v: Double) = num(v) + "pt"
    fun px(v: Double) = num(v) + "px"

    /** Accepts "RRGGBB", "#RRGGBB" or "AARRGGBB"; returns a CSS colour or null. */
    fun cssColor(raw: String?): String? {
        if (raw.isNullOrBlank() || raw.equals("auto", true) || raw.equals("none", true)) return null
        var s = raw.trim().removePrefix("#")
        if (s.length == 8) s = s.substring(2)
        if (s.length != 6 || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return "#" + s.uppercase(Locale.US)
    }

    fun rgba(hex: String, alpha: Double): String {
        if (alpha >= 0.999) return hex
        val r = hex.substring(1, 3).toInt(16); val g = hex.substring(3, 5).toInt(16); val b = hex.substring(5, 7).toInt(16)
        return "rgba($r,$g,$b,${num(alpha.coerceIn(0.0, 1.0))})"
    }

    /** Font stack: the named face first, then a generic family so Android picks something sensible. */
    fun fontStack(face: String?): String? {
        if (face.isNullOrBlank()) return null
        val f = face.trim().trim('"', '\'')
        val l = f.lowercase(Locale.US)
        val generic = when {
            l.contains("courier") || l.contains("consolas") || l.contains("mono") || l.contains("menlo") || l.contains("lucida console") -> "monospace"
            l.contains("times") || l.contains("georgia") || l.contains("cambria") || l.contains("garamond") || l.contains("palatino") ||
                l.contains("book antiqua") || l.contains("serif") && !l.contains("sans") || l.contains("minion") || l.contains("century") -> "serif"
            else -> "sans-serif"
        }
        val safe = f.replace("\"", "").replace("'", "").replace("\\", "")
        return "'$safe',$generic"
    }

    fun toRoman(n: Int, upper: Boolean): String {
        if (n <= 0 || n >= 4000) return n.toString()
        val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val s = arrayOf("m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i")
        var x = n; val sb = StringBuilder()
        for (i in v.indices) while (x >= v[i]) { sb.append(s[i]); x -= v[i] }
        return if (upper) sb.toString().uppercase(Locale.US) else sb.toString()
    }

    fun toAlpha(n: Int, upper: Boolean): String {
        if (n <= 0) return n.toString()
        val sb = StringBuilder(); var x = n
        while (x > 0) { x--; sb.append(('a' + x % 26)); x /= 26 }
        val r = sb.reverse().toString()
        return if (upper) r.uppercase(Locale.US) else r
    }

    /**
     * The one HTML shell every Office page uses: strict CSP, theme-aware backdrop, and no script except, for a [paged] document, the
     * page script of [Pager] (admitted by its hash).
     *
     * With [fit] a fixed-size layout ([viewportWidth] CSS px wide: a printed page, a slide) is scaled to the screen with CSS `zoom`,
     * computed here from the screen's real size. The WebView's own overview / wide-viewport fitting is not relied on, so the first
     * frame is already the right size on every device; pinch zoom then starts from that fit. [contentHeight] (a single slide)
     * additionally centres the content vertically in the screen's height.
     */
    fun page(title: String, theme: OfficeTheme, viewportWidth: Int?, css: String, body: String, fit: Fit? = null, contentHeight: Double? = null, paged: Boolean = false): String {
        val scaled = viewportWidth != null && fit != null
        // A single slide must fit the screen both ways (a phone on its side is wider than tall); a page or a column of slides only by width.
        val k = if (scaled) minOf(fit!!.zoomFor(viewportWidth!!.toDouble()), if (contentHeight != null) Math.max(0.05, fit.heightPx / contentHeight) else Double.MAX_VALUE) else 1.0
        val vp = when {
            scaled -> "width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=10, user-scalable=yes"
            viewportWidth != null -> "width=$viewportWidth, initial-scale=1, minimum-scale=0.1, maximum-scale=12, user-scalable=yes"
            else -> "width=device-width, initial-scale=1, minimum-scale=0.1, maximum-scale=12, user-scalable=yes"
        }
        val top = if (scaled && contentHeight != null) Math.max(0.0, (fit!!.heightPx - contentHeight * k) / 2.0) else 0.0
        val wrapped = if (scaled) "<div class=\"uvfit\">$body</div>" else body
        val fitCss = if (scaled) ".uvfit{zoom:${String.format(Locale.US, "%.5f", k)};width:${viewportWidth}px;margin:0 auto}body{padding-top:${num(top)}px}" else ""
        return "<!doctype html><html><head><meta charset=\"utf-8\"><title>${esc(title)}</title>" +
            "<meta name=\"viewport\" content=\"$vp\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'${if (paged) "; script-src ${Pager.cspSource}" else ""}\">" +
            "<style>:root{color-scheme:${if (theme.dark) "dark" else "light"}}" +
            "*{box-sizing:border-box}html,body{margin:0;padding:0}" +
            "body{background:${theme.backdrop};color:${theme.text};-webkit-text-size-adjust:100%;font-family:sans-serif}" +
            "a{color:inherit}" + css + fitCss + "</style></head><body>" + wrapped + (if (paged) Pager.TAG else "") + "</body></html>"
    }
}

/**
 * The screen a page is shown on, in CSS px (= dp). A fixed-size layout [zoomFor] its width: it always fits the width exactly, never
 * magnifies past [maxZoom] (wide screens keep the page at a sensible size and centre it), and never collapses to nothing.
 */
class Fit(val widthPx: Int, val heightPx: Int, val maxZoom: Double = 1.6) {
    fun zoomFor(contentWidth: Double): Double = (widthPx / Math.max(1.0, contentWidth)).coerceIn(0.05, maxZoom)
    override fun equals(other: Any?) = other is Fit && other.widthPx == widthPx && other.heightPx == heightPx
    override fun hashCode() = widthPx * 31 + heightPx
}

/** Soft limits so a hostile or enormous document degrades instead of exhausting memory. */
internal class Budget(val maxChars: Int = 8_000_000, val maxImageBytes: Long = 16L * 1024 * 1024) {
    var chars = 0
    var imageBytes = 0L
    var truncated = false
    fun charge(n: Int): Boolean { chars += n; if (chars > maxChars) truncated = true; return !truncated }
    val exhausted: Boolean get() = truncated
    fun imageOk(n: Int): Boolean { if (imageBytes + n > maxImageBytes) return false; imageBytes += n; return true }
}

/** Looks images up once per part and enforces the image budget. */
internal class ImageCache(private val pkg: OfficePackage, private val enc: ImageEncoder, private val budget: Budget) {
    private val cache = HashMap<String, String?>()
    fun src(part: String?): String? {
        if (part == null) return null
        return cache.getOrPut(part) {
            val bytes = pkg.bytes(part, 24L * 1024 * 1024) ?: return@getOrPut null
            val uri = enc.encode(part, bytes) ?: return@getOrPut null
            if (!budget.imageOk(uri.length)) null else uri
        }
    }
}
