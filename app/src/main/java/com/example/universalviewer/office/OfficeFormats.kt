package com.example.universalviewer.office

import java.util.Locale

/**
 * Decides which Office/OpenDocument format a file really is. A provider's display name is not always trustworthy: cloud and
 * messaging apps hand out names without an extension ("Invoice"), downloads are saved as ".bin", and many apps still call an
 * OOXML file ".doc". The package itself always tells the truth, so its entries and the MIME type outrank a missing or wrong
 * extension. Android-free so the rules are unit tested.
 */
object OfficeFormats {

    enum class Family { WORD, SHEET, SLIDES, ODT, ODS, ODP, LEGACY }

    private val families: Map<String, Family> = buildMap {
        listOf("docx", "docm", "dotx", "dotm").forEach { put(it, Family.WORD) }
        listOf("xlsx", "xlsm", "xltx", "xltm").forEach { put(it, Family.SHEET) }
        listOf("pptx", "pptm", "ppsx", "ppsm", "potx", "potm").forEach { put(it, Family.SLIDES) }
        listOf("odt", "ott", "odm").forEach { put(it, Family.ODT) }
        listOf("ods", "ots").forEach { put(it, Family.ODS) }
        listOf("odp", "otp").forEach { put(it, Family.ODP) }
        listOf("doc", "dot", "xls", "xlt", "ppt", "pps", "pot", "rtf", "xlsb").forEach { put(it, Family.LEGACY) }
    }

    fun familyOf(extension: String): Family? = families[extension.lowercase(Locale.ROOT)]

    private fun isOdf(f: Family?) = f == Family.ODT || f == Family.ODS || f == Family.ODP

    private val mimeToExtension: Map<String, String> = mapOf(
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.template" to "dotx",
        "application/vnd.ms-word.document.macroenabled.12" to "docm",
        "application/vnd.ms-word.template.macroenabled.12" to "dotm",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.template" to "xltx",
        "application/vnd.ms-excel.sheet.macroenabled.12" to "xlsm",
        "application/vnd.ms-excel.template.macroenabled.12" to "xltm",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/vnd.openxmlformats-officedocument.presentationml.slideshow" to "ppsx",
        "application/vnd.openxmlformats-officedocument.presentationml.template" to "potx",
        "application/vnd.ms-powerpoint.presentation.macroenabled.12" to "pptm",
        "application/vnd.ms-powerpoint.slideshow.macroenabled.12" to "ppsm",
        "application/vnd.ms-powerpoint.template.macroenabled.12" to "potm",
        "application/vnd.oasis.opendocument.text" to "odt",
        "application/vnd.oasis.opendocument.text-template" to "ott",
        "application/vnd.oasis.opendocument.text-master" to "odm",
        "application/vnd.oasis.opendocument.spreadsheet" to "ods",
        "application/vnd.oasis.opendocument.spreadsheet-template" to "ots",
        "application/vnd.oasis.opendocument.presentation" to "odp",
        "application/vnd.oasis.opendocument.presentation-template" to "otp",
        "application/msword" to "doc",
        "application/vnd.ms-excel" to "xls",
        "application/vnd.ms-powerpoint" to "ppt",
        "application/rtf" to "rtf", "text/rtf" to "rtf"
    )

    fun fromMime(mime: String?): String? =
        mime?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim()?.let { mimeToExtension[it] }

    /** "docx", "xlsx", "pptx", "odf" (OpenDocument, kind still unknown) or null when the entries are not an Office package. */
    fun fromEntryNames(names: Collection<String>): String? {
        val set = names.mapTo(HashSet()) { it.replace('\\', '/').lowercase(Locale.ROOT) }
        return when {
            "word/document.xml" in set -> "docx"
            "xl/workbook.xml" in set -> "xlsx"
            "ppt/presentation.xml" in set -> "pptx"
            "content.xml" in set && ("mimetype" in set || "meta-inf/manifest.xml" in set) -> "odf"
            else -> null
        }
    }

    private fun extOf(name: String?): String? {
        val clean = name?.substringAfterLast('/')?.substringAfterLast('\\') ?: return null
        return if ('.' in clean) clean.substringAfterLast('.').lowercase(Locale.ROOT).takeIf { it.isNotEmpty() } else null
    }

    /**
     * The extension to open the file as. [zipNames] are the package's entry names when the file is a ZIP (null otherwise).
     * What the package contains beats the name; the name keeps its say between variants of the same family (".docm" stays
     * ".docm"), and a missing or unrelated extension falls back to the MIME type.
     */
    fun resolve(fileName: String?, mimeHints: List<String?>, zipNames: Collection<String>?): String {
        val nameExt = extOf(fileName)
        val nameFamily = nameExt?.let(::familyOf)
        val mimeExt = mimeHints.firstNotNullOfOrNull(::fromMime)
        val mimeFamily = mimeExt?.let(::familyOf)
        val sniffed = zipNames?.let(::fromEntryNames)

        if (sniffed != null && sniffed != "odf") {
            val family = familyOf(sniffed)
            return when {
                nameFamily == family -> nameExt!!
                mimeFamily == family -> mimeExt!!
                else -> sniffed
            }
        }
        if (sniffed == "odf") {
            return when {
                isOdf(nameFamily) -> nameExt!!
                isOdf(mimeFamily) -> mimeExt!!
                else -> "odt"
            }
        }
        if (nameFamily != null) return nameExt!!
        return mimeExt ?: nameExt.orEmpty()
    }

    /** Authoritative check on an opened package: [hint] is the extension chosen so far. */
    fun sniff(pkg: OfficePackage, hint: String): String {
        val family = familyOf(hint)
        fun keep(real: String, wanted: Family): String = if (family == wanted) hint.lowercase(Locale.ROOT) else real
        return when {
            pkg.has("word/document.xml") -> keep("docx", Family.WORD)
            pkg.has("xl/workbook.xml") -> keep("xlsx", Family.SHEET)
            pkg.has("ppt/presentation.xml") -> keep("pptx", Family.SLIDES)
            pkg.has("content.xml") -> {
                val declared = pkg.bytes("mimetype", 256)?.let { String(it, Charsets.US_ASCII).trim() }
                fromMime(declared) ?: if (isOdf(family)) hint.lowercase(Locale.ROOT) else "odt"
            }
            else -> hint
        }
    }
}
