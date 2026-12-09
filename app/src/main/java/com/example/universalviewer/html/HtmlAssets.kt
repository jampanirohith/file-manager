package com.example.universalviewer.html

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure rules for serving a page's companion files (CSS, scripts, images, other pages) from a folder the user granted.
 * Nothing here touches Android, so every rule is unit tested on the JVM.
 */
object HtmlAssets {

    const val MAX_SEGMENTS = 64
    const val MAX_SEGMENT_LENGTH = 255

    /**
     * Turns the path of a request into folder-relative segments, or null when it could escape the granted folder or is
     * malformed: dot segments (also when percent-encoded), separators or control characters inside a name, bad percent
     * escapes, overlong names. A path ending in '/' (or empty) means that folder's index.html.
     */
    fun segments(urlPath: String): List<String>? {
        var path = urlPath
        if (path.startsWith("/")) path = path.substring(1)
        val wantsIndex = path.isEmpty() || path.endsWith("/")
        val out = ArrayList<String>()
        for (raw in path.split('/')) {
            if (raw.isEmpty()) continue
            val name = percentDecode(raw) ?: return null
            if (name == "." || name == "..") return null
            if (name.isEmpty() || name.length > MAX_SEGMENT_LENGTH) return null
            for (ch in name) if (ch == '/' || ch == '\\' || ch.code < 0x20 || ch.code == 0x7F) return null
            out.add(name)
        }
        if (wantsIndex) out.add("index.html")
        if (out.size > MAX_SEGMENTS) return null
        return out
    }

    /** Strict UTF-8 percent decoding (no '+' handling: this is a path). Null on a malformed escape or invalid UTF-8. */
    fun percentDecode(s: String): String? {
        if (s.indexOf('%') < 0) return s
        val bytes = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%') {
                if (i + 2 >= s.length) return null
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                bytes.write(hi * 16 + lo)
                i += 3
            } else {
                val enc = c.toString().toByteArray(Charsets.UTF_8)
                bytes.write(enc, 0, enc.size)
                i++
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try { decoder.decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString() } catch (_: java.nio.charset.CharacterCodingException) { null }
    }

    /**
     * Where a document sits inside a granted tree, from the two document ids (ExternalStorage style "root:dir/file").
     * Returns the segments below the tree root including the file name, or null when the id scheme isn't understood
     * or the document is not inside the tree.
     */
    fun relativeSegments(treeDocId: String, docId: String): List<String>? {
        fun split(id: String): Pair<String, List<String>>? {
            val colon = id.indexOf(':')
            if (colon >= 0) return id.substring(0, colon) to id.substring(colon + 1).split('/').filter { it.isNotEmpty() }
            return null
        }
        val t = split(treeDocId)
        val d = split(docId)
        if (t != null && d != null) {
            if (t.first != d.first) return null
            if (d.second.size <= t.second.size) return null
            if (d.second.subList(0, t.second.size) != t.second) return null
            return d.second.subList(t.second.size, d.second.size)
        }
        if (docId.startsWith("$treeDocId/")) return docId.substring(treeDocId.length + 1).split('/').filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }
        return null
    }

    fun mimeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "html", "htm", "xhtml" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "text/javascript"
            "json", "map" -> "application/json"
            "webmanifest" -> "application/manifest+json"
            "xml" -> "application/xml"
            "txt", "log" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "csv" -> "text/csv"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg", "jfif" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "mp3" -> "audio/mpeg"
            "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "pdf" -> "application/pdf"
            "wasm" -> "application/wasm"
            else -> "application/octet-stream"
        }
    }

    /** Types the response should declare as UTF-8 text. */
    fun isText(mime: String): Boolean =
        mime.startsWith("text/") || mime == "application/json" || mime == "application/xml" || mime == "image/svg+xml" || mime == "application/manifest+json" || mime == "application/javascript"
}

/** Bounds on what a page may pull in. Each distinct file is counted once however often it is requested. */
class AssetBudget(
    val maxFileBytes: Long = 32L * 1024 * 1024,
    val maxTotalBytes: Long = 256L * 1024 * 1024,
    val maxFiles: Int = 4000
) {
    private val seen = HashMap<String, Long>()
    var totalBytes = 0L
        private set
    val fileCount: Int get() = seen.size

    /** Null when [path] of [size] bytes may be served, otherwise the reason it may not. */
    @Synchronized fun admit(path: String, size: Long): String? {
        if (seen.containsKey(path)) return null
        if (size > maxFileBytes) return "larger than ${maxFileBytes / (1024 * 1024)} MB"
        if (seen.size >= maxFiles) return "more than $maxFiles files requested"
        if (totalBytes + size.coerceAtLeast(0) > maxTotalBytes) return "total of ${maxTotalBytes / (1024 * 1024)} MB reached"
        seen[path] = size
        totalBytes += size.coerceAtLeast(0)
        return null
    }
}
