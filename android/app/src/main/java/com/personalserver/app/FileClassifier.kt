package com.personalserver.app

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Android-free file classification. [FileTypeDetector] feeds it names, MIME types and a small
 * header probe read from a content URI; keeping the rules here lets them run in plain JVM tests.
 *
 * Order (plan section 5.1): extension, then MIME type, then signature / content probe.
 */
object FileClassifier {

    private val imageExtensions = setOf(
        "jpg", "jpeg", "jpe", "jfif", "png", "webp", "gif", "bmp",
        "heic", "heif", "avif", "svg", "ico", "tif", "tiff"
    )
    private val videoExtensions = setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp", "3g2",
        "mts", "m2ts", "mpeg", "mpg", "mpe", "ogv", "vob"
    )
    private val audioExtensions = setOf(
        "mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus", "amr",
        "3ga", "aiff", "aif", "mid", "midi", "ape", "wv"
    )
    private val markdownExtensions = setOf("md", "markdown", "mdown", "mkdn", "mdx", "rst", "adoc", "asciidoc")
    private val htmlExtensions = setOf("html", "htm", "xhtml")
    private val jsonExtensions = setOf("json", "json5", "geojson", "map")
    private val csvExtensions = setOf("csv", "tsv")

    private val codeExtensions = setOf(
        "py", "pyw", "pyi",
        "js", "mjs", "cjs", "jsx",
        "tsx",
        "java", "kt", "kts", "groovy", "gradle",
        "c", "h", "cc", "hh", "cpp", "hpp", "cxx", "hxx",
        "cs", "fs", "fsx", "vb",
        "go", "rs", "swift", "dart", "scala", "clj", "cljs",
        "php", "phtml", "rb", "rake", "pl", "pm", "lua", "r",
        "m", "mm", "sql", "graphql", "gql",
        "sh", "bash", "zsh", "fish", "ps1", "bat", "cmd",
        "css", "scss", "sass", "less",
        "xml", "xsd", "xsl", "xslt",
        "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env",
        "tex", "ltx", "sty", "cls", "bib", "dtx",
        "make", "mk", "makefile", "dockerfile", "cmake",
        "svelte", "vue", "astro",
        "sol", "zig", "nim", "hs", "lhs", "ex", "exs", "erl", "hrl"
    )
    private val textExtensions = setOf(
        "txt", "text", "log", "nfo", "readme", "license", "notice",
        "srt", "vtt", "ass", "ssa", "sub", "smi", "lrc", "ttml",
        "diff", "patch", "po", "pot", "gitignore", "gitattributes"
    )
    private val officeExtensions = setOf(
        "docx", "docm", "dotx", "dotm", "xlsx", "xlsm", "xlsb", "xltx", "xltm", "pptx", "pptm", "potx", "potm", "ppsx", "ppsm",
        "odt", "ott", "odm", "ods", "ots", "odp", "otp", "rtf", "doc", "dot", "xls", "xlt", "ppt", "pps"
    )
    private val modelExtensions = setOf("glb", "gltf", "obj", "stl", "ply", "dae", "3mf", "fbx")
    private val packageExtensions = setOf("epub", "apk", "jar", "aar", "xpi")
    private val otherArchiveExtensions = setOf("cbr", "cb7", "cbt", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst", "lz", "lzma")

    /** Every extension this build recognises for [type]; kept alongside classification rules for consistency and tests. */
    fun extensionsOf(type: FileType): Set<String> = when (type) {
        FileType.IMAGE -> imageExtensions
        FileType.VIDEO -> videoExtensions
        FileType.AUDIO -> audioExtensions
        FileType.PDF -> setOf("pdf")
        FileType.HTML -> htmlExtensions
        FileType.MARKDOWN -> markdownExtensions
        FileType.JSON -> jsonExtensions
        FileType.CSV -> csvExtensions
        FileType.CODE -> codeExtensions
        FileType.TEXT -> textExtensions
        FileType.ZIP -> setOf("zip")
        FileType.SEVEN_Z -> setOf("7z")
        FileType.COMIC -> setOf("cbz")
        FileType.OFFICE -> officeExtensions
        FileType.MODEL_3D -> modelExtensions
        FileType.PACKAGE -> packageExtensions
        FileType.ARCHIVE_OTHER -> otherArchiveExtensions
        FileType.UNKNOWN -> emptySet()
    }

    /** The extension (lower-case, no dot) of the last path segment, or a known extension-less name. */
    fun extensionOf(fileName: String): String {
        val clean = fileName.substringAfterLast('/').substringAfterLast('\\')
        val dot = clean.lastIndexOf('.')
        return if (dot >= 0 && dot < clean.length - 1) {
            clean.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            clean.lowercase(Locale.ROOT).takeIf { it in codeExtensions || it in textExtensions }.orEmpty()
        }
    }

    /** `null` means the name alone does not decide (unknown extension, or the ambiguous `.ts`). */
    fun byName(fileName: String): FileType? {
        val extension = extensionOf(fileName)
        val lowerName = fileName.substringAfterLast('/').lowercase(Locale.ROOT)
        return when {
            extension == "zip" -> FileType.ZIP
            extension == "7z" -> FileType.SEVEN_Z
            extension == "cbz" -> FileType.COMIC
            extension in officeExtensions -> FileType.OFFICE
            extension in packageExtensions -> FileType.PACKAGE
            extension in otherArchiveExtensions -> FileType.ARCHIVE_OTHER
            extension == "pdf" -> FileType.PDF
            extension in imageExtensions -> FileType.IMAGE
            extension in modelExtensions -> FileType.MODEL_3D
            extension in videoExtensions -> FileType.VIDEO
            extension in audioExtensions -> FileType.AUDIO
            extension in htmlExtensions -> FileType.HTML
            extension in markdownExtensions -> FileType.MARKDOWN
            extension in jsonExtensions -> FileType.JSON
            extension in csvExtensions -> FileType.CSV
            extension in codeExtensions -> FileType.CODE
            extension in textExtensions -> FileType.TEXT
            extension.isEmpty() && lowerName in setOf("readme", "license", "changelog", "copying", "authors") -> FileType.TEXT
            else -> null
        }
    }

    /** `.ts` is TypeScript source or an MPEG transport stream. Decide from the first bytes. */
    fun isAmbiguousTs(fileName: String): Boolean = extensionOf(fileName) == "ts"

    /** MPEG-TS packets are 188 bytes and each starts with sync byte 0x47. */
    fun looksLikeMpegTransportStream(head: ByteArray): Boolean {
        if (head.size < 189 + 1) return false
        return head[0] == 0x47.toByte() && head[188] == 0x47.toByte() &&
            (head.size < 377 || head[376] == 0x47.toByte())
    }

    private val modelMimes = setOf(
        "model/gltf-binary", "model/gltf+json", "model/obj", "model/stl", "model/3mf", "model/vnd.collada+xml",
        "application/sla", "application/vnd.ms-pki.stl", "application/x-stl", "application/vnd.ms-package.3dmanufacturing-3dmodel+xml"
    )

    fun byMime(mimeType: String?): FileType? {
        val mime = mimeType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim().orEmpty()
        if (mime.isEmpty() || mime == "*/*" || mime == "application/octet-stream") return null
        return when {
            mime == "application/pdf" -> FileType.PDF
            mime.startsWith("image/") -> FileType.IMAGE
            mime.startsWith("video/") -> FileType.VIDEO
            mime in modelMimes -> FileType.MODEL_3D
            mime.startsWith("audio/") || mime == "application/ogg" -> FileType.AUDIO
            mime == "text/html" || mime == "application/xhtml+xml" -> FileType.HTML
            mime == "text/markdown" || mime == "text/x-markdown" -> FileType.MARKDOWN
            mime == "application/json" || mime == "text/json" -> FileType.JSON
            mime == "text/csv" || mime == "text/tab-separated-values" -> FileType.CSV
            mime == "application/vnd.comicbook+zip" || mime == "application/x-cbz" -> FileType.COMIC
            mime == "application/epub+zip" ||
                mime == "application/vnd.android.package-archive" ||
                mime == "application/java-archive" -> FileType.PACKAGE
            mime == "application/zip" || mime == "application/x-zip-compressed" -> FileType.ZIP
            mime.startsWith("application/vnd.openxmlformats-officedocument.") ||
                mime.startsWith("application/vnd.oasis.opendocument.") ||
                mime == "application/msword" ||
                mime == "application/vnd.ms-excel" ||
                mime == "application/vnd.ms-powerpoint" ||
                mime == "application/rtf" || mime == "text/rtf" -> FileType.OFFICE
            mime == "application/x-7z-compressed" -> FileType.SEVEN_Z
            mime == "application/vnd.rar" ||
                mime == "application/x-rar-compressed" || mime == "application/x-tar" ||
                mime == "application/gzip" || mime == "application/x-gzip" ||
                mime == "application/x-bzip2" || mime == "application/x-xz" -> FileType.ARCHIVE_OTHER
            mime == "application/xml" || mime == "text/xml" ||
                mime == "application/javascript" || mime == "text/javascript" ||
                mime == "application/x-sh" || mime == "application/x-httpd-php" -> FileType.CODE
            mime.startsWith("text/") -> FileType.TEXT
            else -> null
        }
    }

    /** Signature probe. [head] is the first few KB; [zipEntryNames] are the first entries when it is a ZIP. */
    fun bySignature(head: ByteArray, zipEntryNames: List<String>? = null): FileType {
        if (head.isEmpty()) return FileType.TEXT
        if (startsWith(head, 0x25, 0x50, 0x44, 0x46)) return FileType.PDF
        if (startsWith(head, 0x50, 0x4B, 0x03, 0x04) || startsWith(head, 0x50, 0x4B, 0x05, 0x06) ||
            startsWith(head, 0x50, 0x4B, 0x07, 0x08)) {
            return zipEntryNames?.let { classifyZipEntries(it) } ?: FileType.ZIP
        }
        if (startsWith(head, 0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1)) return FileType.OFFICE // legacy OLE2
        if (startsWith(head, 0x7B, 0x5C, 0x72, 0x74, 0x66)) return FileType.OFFICE // {\rtf
        if (startsWith(head, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return FileType.SEVEN_Z
        if (startsWith(head, 0x52, 0x61, 0x72, 0x21) || startsWith(head, 0x1F, 0x8B)) return FileType.ARCHIVE_OTHER
        if (startsWith(head, 0x67, 0x6C, 0x54, 0x46)) return FileType.MODEL_3D // "glTF" header of a binary glTF (GLB)
        if (startsWith(head, 0xFF, 0xD8, 0xFF) || startsWith(head, 0x89, 0x50, 0x4E, 0x47) ||
            startsWith(head, 0x47, 0x49, 0x46, 0x38) || startsWith(head, 0x42, 0x4D)) return FileType.IMAGE
        if (startsWith(head, 0x52, 0x49, 0x46, 0x46) && head.size >= 12) {
            when (String(head, 8, 4, StandardCharsets.US_ASCII)) {
                "WEBP" -> return FileType.IMAGE
                "WAVE" -> return FileType.AUDIO
                "AVI " -> return FileType.VIDEO
            }
        }
        if (startsWith(head, 0x4F, 0x67, 0x67, 0x53) || startsWith(head, 0x66, 0x4C, 0x61, 0x43) ||
            startsWith(head, 0x49, 0x44, 0x33)) return FileType.AUDIO
        if (head.size >= 2 && head[0].toInt() and 0xFF == 0xFF && (head[1].toInt() and 0xE0) == 0xE0) return FileType.AUDIO
        if (head.size >= 12 && String(head, 4, 4, StandardCharsets.US_ASCII) == "ftyp") {
            val brand = String(head, 8, 4, StandardCharsets.US_ASCII)
            return if (brand == "M4A " || brand == "M4B ") FileType.AUDIO else FileType.VIDEO
        }
        if (startsWith(head, 0x1A, 0x45, 0xDF, 0xA3)) return FileType.VIDEO
        if (looksLikeMpegTransportStream(head)) return FileType.VIDEO
        return if (TextDecoding.looksLikeText(head)) FileType.TEXT else FileType.UNKNOWN
    }

    /** What a ZIP container really is, judged from its entry names (extension-less or mis-named files only). */
    fun classifyZipEntries(names: List<String>): FileType {
        val lower = names.map { it.replace('\\', '/').lowercase(Locale.ROOT) }
        val set = lower.toSet()
        return when {
            "word/document.xml" in set || "xl/workbook.xml" in set || "ppt/presentation.xml" in set -> FileType.OFFICE
            "content.xml" in set && ("mimetype" in set || "meta-inf/manifest.xml" in set) -> FileType.OFFICE
            "androidmanifest.xml" in set -> FileType.PACKAGE
            "meta-inf/container.xml" in set && lower.any { it.endsWith(".opf") || it.endsWith(".xhtml") || it.endsWith(".html") } -> FileType.PACKAGE
            lower.isNotEmpty() && lower.count { isComicPageName(it) } * 10 >= lower.size * 9 -> FileType.COMIC
            else -> FileType.ZIP
        }
    }

    fun isComicPageName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith("/")) return false
        val base = lower.substringAfterLast('/')
        if (base.startsWith(".") || lower.startsWith("__macosx/") || lower.contains("/__macosx/")) return false
        return base.substringAfterLast('.', "") in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic")
    }

    /**
     * Whole decision in one call (used by tests and by [FileTypeDetector]).
     * [probe] is only consulted when name and MIME do not decide.
     */
    fun classify(fileName: String?, mimeHints: List<String?>, probe: () -> Pair<ByteArray, List<String>?>?): FileType {
        val name = fileName.orEmpty()
        if (isAmbiguousTs(name)) {
            val head = probe()?.first
            return if (head != null && looksLikeMpegTransportStream(head)) FileType.VIDEO else FileType.CODE
        }
        byName(name)?.let { return it }
        for (hint in mimeHints) byMime(hint)?.let { return it }
        val probed = probe() ?: return FileType.UNKNOWN
        return bySignature(probed.first, probed.second)
    }

    private fun startsWith(source: ByteArray, vararg prefix: Int): Boolean {
        if (source.size < prefix.size) return false
        for (i in prefix.indices) if ((source[i].toInt() and 0xFF) != prefix[i]) return false
        return true
    }

    // ---- MIME for a file name (used for share / open-with intents) -------------------------------------

    private val mimeByExtension = mapOf(
        "md" to "text/markdown", "markdown" to "text/markdown", "mdx" to "text/markdown",
        "json" to "application/json", "json5" to "application/json", "geojson" to "application/geo+json",
        "csv" to "text/csv", "tsv" to "text/tab-separated-values",
        "tex" to "text/x-tex", "ltx" to "text/x-tex", "sty" to "text/x-tex", "cls" to "text/x-tex", "bib" to "text/x-bibtex",
        "py" to "text/x-python", "pyw" to "text/x-python",
        "js" to "text/javascript", "mjs" to "text/javascript",
        "html" to "text/html", "htm" to "text/html", "xhtml" to "application/xhtml+xml",
        "txt" to "text/plain", "log" to "text/plain",
        "zip" to "application/zip", "cbz" to "application/vnd.comicbook+zip",
        "epub" to "application/epub+zip", "apk" to "application/vnd.android.package-archive", "jar" to "application/java-archive",
        "pdf" to "application/pdf",
        "glb" to "model/gltf-binary", "gltf" to "model/gltf+json", "obj" to "model/obj", "stl" to "model/stl", "3mf" to "model/3mf", "dae" to "model/vnd.collada+xml",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        "rtf" to "application/rtf", "doc" to "application/msword",
        "xls" to "application/vnd.ms-excel", "ppt" to "application/vnd.ms-powerpoint",
        "srt" to "application/x-subrip", "vtt" to "text/vtt",
        "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar", "tar" to "application/x-tar",
        "gz" to "application/gzip", "svg" to "image/svg+xml",
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp", "gif" to "image/gif",
        "mp4" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm", "mp3" to "audio/mpeg", "m4a" to "audio/mp4",
        "flac" to "audio/flac", "wav" to "audio/x-wav", "ogg" to "audio/ogg", "opus" to "audio/ogg"
    )

    /** Deterministic MIME type for [fileName]; [platformLookup] may add what the OS knows. */
    fun mimeForName(fileName: String, platformLookup: (String) -> String? = { null }): String {
        val extension = extensionOf(fileName)
        mimeByExtension[extension]?.let { return it }
        platformLookup(extension)?.let { return it }
        return when (byName(fileName)) {
            FileType.CODE, FileType.TEXT -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    /** Used by the header probe: UTF-8 validity check that tolerates a cut multi-byte tail. */
    internal fun isValidUtf8Prefix(bytes: ByteArray): Boolean {
        for (trim in 0..3) {
            if (bytes.size - trim < 0) return false
            try {
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 0, bytes.size - trim))
                return true
            } catch (_: CharacterCodingException) {
            }
        }
        return false
    }
}
