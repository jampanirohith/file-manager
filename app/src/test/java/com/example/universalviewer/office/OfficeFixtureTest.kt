package com.example.universalviewer.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.example.universalviewer.io.BytesRandomAccess
import com.example.universalviewer.zip.ZipArchive

/**
 * Renders REAL documents (made by python-docx / openpyxl / python-pptx and by LibreOffice, see tools/make_office_fixtures.py), not
 * hand-written XML, so the parsers are exercised against what Word, Excel, PowerPoint and LibreOffice actually write.
 */
class OfficeFixtureTest {

    private val encoder = ImageEncoder { _, bytes -> if (bytes.size > 8) "data:image/png;base64,AAAA" else null }

    private fun fixtureBytes(name: String): ByteArray =
        (javaClass.getResourceAsStream("/office/$name") ?: error("missing fixture $name")).use { it.readBytes() }

    /** The production path: the app's own bounded ZIP reader behind [ZipOfficePackage], exactly as the viewer opens a file. */
    private fun open(name: String): OfficeDocument {
        val zip = ZipArchive.open(BytesRandomAccess(fixtureBytes(name)), maxEntries = 10_000)
        return OfficeEngine.open(ZipOfficePackage(zip), name.substringAfterLast('.'), encoder)
    }

    private fun htmlOf(name: String, unit: Int = 0, layout: OfficeLayout = OfficeLayout.PAGE) =
        open(name).html(unit, layout, OfficeTheme.LIGHT)

    private fun assertHas(html: String, vararg needles: String) {
        for (n in needles) assertTrue("missing «$n» in rendered HTML (${html.length} chars)", html.contains(n))
    }

    private val reportTexts = arrayOf(
        "Quarterly Report", "Plain paragraph with", "bold", "italic", "red text",
        "First bullet", "Second bullet", "Step one", "Step three", "R1C1", "R2C3", "R3C2",
        "café", "Ελληνικά", "日本語", "Last page text"
    )

    @Test fun wordDocxFromPythonDocx() {
        val html = htmlOf("report.docx")
        assertHas(html, *reportTexts)
        assertHas(html, "&lt;tag&gt; &amp; ampersand", "<img")
    }

    @Test fun docxWithHyperlink() = assertHas(htmlOf("link.docx"), "example link", "href=\"https://example.org/\"")

    @Test fun docxWrittenByLibreOffice() = assertHas(htmlOf("report_writer.docx"), *reportTexts)

    @Test fun odtFromLibreOffice() = assertHas(htmlOf("report.odt"), *reportTexts)

    @Test fun documentsAlsoRenderInReadingLayout() {
        assertHas(htmlOf("report.docx", layout = OfficeLayout.ALT), "Quarterly Report", "Last page text")
        assertHas(htmlOf("report.odt", layout = OfficeLayout.ALT), "Quarterly Report", "Last page text")
    }

    private fun sheetTexts(doc: OfficeDocument): String = (0 until doc.unitCount).joinToString("\n") { doc.html(it, OfficeLayout.PAGE, OfficeTheme.LIGHT) }

    @Test fun xlsxWithFormulasFormatsAndSeveralSheets() {
        val d = open("sales.xlsx")
        assertEquals(OfficeKind.SHEETS, d.kind)
        assertEquals("the hidden sheet is not offered", listOf("Sales", "Notes"), (0 until d.unitCount).map { d.unitName(it) })
        val all = sheetTexts(d)
        assertHas(all, "Region", "North", "South", "East", "Merged note", "Café ☕", "Ship")
        assertHas(all, "25.00", "2026-01-05") // formula result, currency and date formats applied
        assertHas(all, "29") // SUM of the units column (10 + 7 + 12)
    }

    @Test fun odsFromLibreOffice() {
        val d = open("sales.ods")
        assertEquals(OfficeKind.SHEETS, d.kind)
        val all = sheetTexts(d)
        assertHas(all, "Region", "North", "East", "Merged note", "Café ☕")
    }

    @Test fun xlsxFitToWidthLayout() = assertHas(open("sales.xlsx").html(0, OfficeLayout.ALT, OfficeTheme.LIGHT), "Region", "North")

    private fun slideTexts(doc: OfficeDocument, layout: OfficeLayout) =
        if (layout == OfficeLayout.PAGE) doc.html(0, layout, OfficeTheme.LIGHT)
        else (0 until doc.unitCount).joinToString("\n") { doc.html(it, layout, OfficeTheme.LIGHT) }

    private val deckTexts = arrayOf("Launch Plan", "Agenda", "Scope", "Timeline", "Picture slide", "Text box", "T11", "T22")

    @Test fun pptxFromPythonPptx() {
        val d = open("deck.pptx")
        assertEquals(OfficeKind.SLIDES, d.kind)
        assertEquals(3, d.unitCount)
        assertHas(slideTexts(d, OfficeLayout.PAGE), *deckTexts)
        assertHas(slideTexts(d, OfficeLayout.PAGE), "<img")
        assertEquals("Remember to mention the budget.", d.notes(1))
    }

    @Test fun pptxFromLibreOfficeImpress() {
        val d = open("deck_impress.pptx")
        assertEquals(3, d.unitCount)
        assertHas(slideTexts(d, OfficeLayout.PAGE), *deckTexts)
    }

    @Test fun odpFromLibreOffice() {
        val d = open("deck.odp")
        assertEquals(3, d.unitCount)
        assertHas(slideTexts(d, OfficeLayout.PAGE), "Launch Plan", "Agenda", "Scope", "Picture slide")
    }

    @Test fun slidesRenderOneAtATime() {
        val d = open("deck.pptx")
        assertHas(d.html(1, OfficeLayout.ALT, OfficeTheme.LIGHT), "Agenda", "Timeline")
    }
}
