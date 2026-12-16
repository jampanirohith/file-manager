package com.example.universalviewer

import com.example.universalviewer.io.BytesRandomAccess
import com.example.universalviewer.zip.ZipArchive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The text-only reader must accept every variant of a format the layout viewer accepts, and read real packages. */
class OfficeTextExtractTest {

    private fun fixture(name: String): ByteArray =
        (javaClass.getResourceAsStream("/office/$name") ?: error("missing fixture $name")).use { it.readBytes() }

    private fun extract(name: String, extension: String): OfficeText.Extraction =
        ZipArchive.open(BytesRandomAccess(fixture(name)), maxEntries = 10_000).use { OfficeText.extract(it, extension) }

    private fun textOf(result: OfficeText.Result?): String = when (result) {
        is OfficeText.Result.Text -> result.blocks.joinToString("\n") { b ->
            when (b) {
                is OfficeText.Block.Para -> b.text
                is OfficeText.Block.Table -> b.rows.joinToString("\n") { it.joinToString("\t") }
            }
        }
        is OfficeText.Result.Spreadsheet -> result.sheets.joinToString("\n") { s -> s.name + "\n" + s.rows.joinToString("\n") { it.joinToString("\t") } }
        else -> ""
    }

    @Test fun everyVariantOfAFormatIsSupported() {
        for (ext in listOf("docx", "docm", "dotx", "dotm", "xlsx", "xlsm", "xltx", "xltm", "pptx", "pptm", "ppsx", "ppsm", "potx", "potm",
            "odt", "ott", "ods", "ots", "odp", "otp")) {
            assertTrue("$ext should be readable as text", OfficeText.isSupported(ext))
        }
        for (ext in listOf("doc", "xls", "ppt", "rtf", "pdf", "txt", "", "zip")) {
            assertFalse("$ext is not a package the text reader opens", OfficeText.isSupported(ext))
        }
    }

    @Test fun variantsAskForTheSameParts() {
        assertTrue(OfficeText.wanted("dotm", "word/document.xml"))
        assertTrue(OfficeText.wanted("potx", "ppt/slides/slide3.xml"))
        assertTrue(OfficeText.wanted("xltx", "xl/sharedStrings.xml"))
        assertTrue(OfficeText.wanted("ots", "content.xml"))
        assertFalse(OfficeText.wanted("docx", "word/media/image1.png"))
        assertFalse(OfficeText.wanted("pdf", "content.xml"))
    }

    @Test fun readsRealWordDocument() {
        val e = extract("report.docx", "docx")
        assertFalse(e.notAZip)
        assertFalse(e.tooLarge)
        val text = textOf(e.result)
        assertTrue(text, text.contains("Quarterly Report"))
        assertTrue(text.contains("Last page text"))
        assertTrue(OfficeText.hasContent(e.result))
    }

    @Test fun aTemplateVariantReadsLikeItsBaseFormat() {
        // The same package opened as a macro-enabled template still yields its text.
        assertTrue(textOf(extract("report.docx", "dotm").result).contains("Quarterly Report"))
    }

    @Test fun readsRealWorkbooksAndOpenDocuments() {
        assertTrue(textOf(extract("sales.xlsx", "xlsx").result).contains("North"))
        assertTrue(textOf(extract("sales.ods", "ods").result).contains("North"))
        assertTrue(textOf(extract("report.odt", "odt").result).contains("Quarterly Report"))
        assertTrue(textOf(extract("deck.pptx", "pptx").result).contains("Slide 1"))
        assertTrue(OfficeText.hasContent(extract("deck.odp", "odp").result))
    }

    @Test fun wrongFamilyYieldsNothingRatherThanGarbage() {
        // A Word package read as a presentation has no slide parts.
        val e = extract("report.docx", "pptx")
        assertNull(e.result)
        assertFalse(OfficeText.hasContent(e.result))
    }

    @Test fun hasContentIgnoresBlankDocuments() {
        assertFalse(OfficeText.hasContent(null))
        assertFalse(OfficeText.hasContent(OfficeText.Result.Failed("x")))
        assertFalse(OfficeText.hasContent(OfficeText.Result.Text(listOf(OfficeText.Block.Para("  \n")))))
        assertFalse(OfficeText.hasContent(OfficeText.Result.Spreadsheet(listOf(OfficeText.Sheet("S", listOf(listOf("", " ")))))))
        assertTrue(OfficeText.hasContent(OfficeText.Result.Text(listOf(OfficeText.Block.Table(listOf(listOf("", "x")))))))
    }

    private fun zipOf(vararg parts: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, data) in parts) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
        }
        return out.toByteArray()
    }

    @Test fun oversizedPartIsReportedNotRead() {
        val big = ByteArray(OfficeText.MAX_PART_BYTES + 1024) { 'a'.code.toByte() }
        val zip = zipOf("word/document.xml" to big)
        val e = ZipArchive.open(BytesRandomAccess(zip), maxEntries = 100).use { OfficeText.extract(it, "docx") }
        assertTrue("a part over the limit must be flagged", e.tooLarge)
        assertNull(e.result)
    }

    @Test fun totalBudgetIsEnforcedAcrossParts() {
        val xml = "<w:document><w:body><w:p><w:r><w:t>x</w:t></w:r></w:p></w:body></w:document>".toByteArray()
        val zip = zipOf("word/document.xml" to xml)
        val e = ZipArchive.open(BytesRandomAccess(zip), maxEntries = 100).use { OfficeText.extract(it, "docx", maxTotalBytes = 10) }
        assertTrue(e.tooLarge)
        assertNotNull(zip)
    }

    @Test fun packageWithoutTheMainPartHasNoResult() {
        val zip = zipOf("docProps/core.xml" to "<x/>".toByteArray())
        val e = ZipArchive.open(BytesRandomAccess(zip), maxEntries = 100).use { OfficeText.extract(it, "docx") }
        assertNull(e.result)
        assertEquals(false, e.tooLarge)
    }
}
