package com.example.universalviewer.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfficeFormatsTest {

    private val docxEntries = listOf("[Content_Types].xml", "_rels/.rels", "word/document.xml", "word/styles.xml")
    private val xlsxEntries = listOf("[Content_Types].xml", "xl/workbook.xml", "xl/worksheets/sheet1.xml")
    private val pptxEntries = listOf("[Content_Types].xml", "ppt/presentation.xml", "ppt/slides/slide1.xml")
    private val odfEntries = listOf("mimetype", "content.xml", "META-INF/manifest.xml")

    @Test fun anExtensionlessNameIsResolvedFromThePackage() {
        assertEquals("docx", OfficeFormats.resolve("Invoice", emptyList(), docxEntries))
        assertEquals("xlsx", OfficeFormats.resolve("Budget", emptyList(), xlsxEntries))
        assertEquals("pptx", OfficeFormats.resolve("Deck", emptyList(), pptxEntries))
    }

    @Test fun aWrongExtensionLosesToTheContents() {
        assertEquals("docx", OfficeFormats.resolve("report.doc", emptyList(), docxEntries)) // OOXML saved as ".doc"
        assertEquals("xlsx", OfficeFormats.resolve("sheet.bin", emptyList(), xlsxEntries))
        assertEquals("pptx", OfficeFormats.resolve("slides.docx", emptyList(), pptxEntries)) // really a presentation
    }

    @Test fun variantsOfTheSameFamilyKeepTheirName() {
        assertEquals("docm", OfficeFormats.resolve("macro.docm", emptyList(), docxEntries))
        assertEquals("xltx", OfficeFormats.resolve("template.xltx", emptyList(), xlsxEntries))
        assertEquals("ppsx", OfficeFormats.resolve("show.PPSX", emptyList(), pptxEntries))
    }

    @Test fun mimeTypeCoversAnExtensionlessNonZipProbe() {
        assertEquals("docx", OfficeFormats.resolve("download", listOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"), null))
        assertEquals("ods", OfficeFormats.resolve("download", listOf(null, "application/vnd.oasis.opendocument.spreadsheet; charset=binary"), null))
    }

    @Test fun mimeTypeBreaksTheTieForOpenDocumentWithoutAName() {
        assertEquals("ods", OfficeFormats.resolve("data", listOf("application/vnd.oasis.opendocument.spreadsheet"), odfEntries))
        assertEquals("odp", OfficeFormats.resolve("deck.bin", listOf("application/vnd.oasis.opendocument.presentation"), odfEntries))
        assertEquals("odt", OfficeFormats.resolve("unknown", emptyList(), odfEntries))
    }

    @Test fun anOpenDocumentNameIsRespected() {
        assertEquals("ott", OfficeFormats.resolve("letter.ott", emptyList(), odfEntries))
    }

    @Test fun legacyBinaryFilesStayLegacy() {
        assertEquals("doc", OfficeFormats.resolve("old.doc", emptyList(), null))
        assertEquals("xls", OfficeFormats.resolve("", listOf("application/vnd.ms-excel"), null))
        assertEquals("", OfficeFormats.resolve("noext", emptyList(), null))
    }

    @Test fun macroEnabledMimeTypesAreKnown() {
        assertEquals("docm", OfficeFormats.fromMime("application/vnd.ms-word.document.macroEnabled.12"))
        assertEquals("pptm", OfficeFormats.fromMime("application/vnd.ms-powerpoint.presentation.macroEnabled.12"))
        assertNull(OfficeFormats.fromMime("application/zip"))
        assertNull(OfficeFormats.fromMime(null))
    }

    @Test fun entryNamesAreMatchedCaseAndSeparatorInsensitively() {
        assertEquals("docx", OfficeFormats.fromEntryNames(listOf("Word\\Document.XML")))
        assertNull(OfficeFormats.fromEntryNames(listOf("a.txt", "b.txt")))
    }

    private class MapPackage(val parts: Map<String, ByteArray>) : OfficePackage {
        override fun has(name: String) = parts.containsKey(name)
        override fun bytes(name: String, maxBytes: Long) = parts[name]?.takeIf { it.size <= maxBytes }
        override fun names() = parts.keys
    }

    @Test fun sniffingAnOpenedPackageReadsTheOdfMimetype() {
        val ods = MapPackage(mapOf("content.xml" to ByteArray(1), "mimetype" to "application/vnd.oasis.opendocument.spreadsheet".toByteArray()))
        assertEquals("ods", OfficeFormats.sniff(ods, "odt"))
        val docx = MapPackage(mapOf("word/document.xml" to ByteArray(1)))
        assertEquals("docx", OfficeFormats.sniff(docx, "xlsx"))
        assertEquals("dotx", OfficeFormats.sniff(docx, "dotx"))
        assertEquals("zip", OfficeFormats.sniff(MapPackage(mapOf("readme.txt" to ByteArray(1))), "zip"))
    }
}
