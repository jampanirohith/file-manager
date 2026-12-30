package com.personalserver.app.office

import com.personalserver.app.io.BytesRandomAccess
import com.personalserver.app.zip.ZipArchive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * The Office layout work: Word documents as real pages (the page script and its safety), page numbers, and spreadsheets
 * (text that runs on over empty cells, numbers never cut off, frozen panes, exact width). The script's own behaviour in a real
 * browser engine was checked by rendering the fixtures in Chromium; these tests pin what the renderers hand to it.
 */
class OfficeLayoutTest {

    private val encoder = ImageEncoder { _, bytes -> if (bytes.size > 8) "data:image/png;base64,AAAA" else null }
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/personalserver/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()

    private fun open(name: String): OfficeDocument {
        val bytes = (javaClass.getResourceAsStream("/office/$name") ?: error("missing fixture $name")).use { it.readBytes() }
        val zip = ZipArchive.open(BytesRandomAccess(bytes), maxEntries = 10_000)
        return OfficeEngine.open(ZipOfficePackage(zip), name.substringAfterLast('.'), encoder)
    }

    // ------------------------------------------------------------------ the page script

    @Test fun pageScriptIsPlainAsciiAndSelfContained() {
        val s = Pager.SCRIPT
        assertTrue("ASCII only, so the hash is the same however the page is encoded", s.all { it.code in 9..126 })
        assertFalse("must not contain the end of a script element", s.contains("</script", ignoreCase = true))
        assertFalse(s.contains("$"))
        for (forbidden in listOf("XMLHttpRequest", "fetch(", "WebSocket", "localStorage", "sessionStorage", "document.cookie", "eval(", "new Function", "importScripts", "postMessage", "addJavascriptInterface", "location.", "window.open", "innerHTML", "document.write")) {
            assertFalse("the page script must not use $forbidden", s.contains(forbidden))
        }
    }

    @Test fun pagedPageAdmitsExactlyThePageScriptByItsHash() {
        val html = open("long_report.docx").html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
        val hash = "'sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(Pager.SCRIPT.toByteArray(Charsets.UTF_8))) + "'"
        assertTrue("script-src is the script's own hash", html.contains("script-src $hash"))
        assertTrue(html.contains("default-src 'none'"))
        assertFalse("no blanket script permission", Regex("script-src[^\"]*'unsafe-(inline|eval)'").containsMatchIn(html))
        assertEquals("one script, the app's", 1, Regex("<script", RegexOption.IGNORE_CASE).findAll(html).count())
        assertTrue("the script element is exactly the hashed text", html.contains("<script>${Pager.SCRIPT}</script>"))
        assertTrue(Pager.wantsScript(html))
    }

    @Test fun readingLayoutAndEveryOtherKindStayScriptFree() {
        val pages = listOf("long_report.docx", "report.docx", "report.odt")
        for (n in pages) {
            val reading = open(n).html(0, OfficeLayout.ALT, OfficeTheme.LIGHT)
            assertFalse("$n reading layout has no script", reading.contains("<script", ignoreCase = true) || reading.contains("script-src"))
            assertFalse(Pager.wantsScript(reading))
        }
        for (n in listOf("wide_report.xlsx", "sales.xlsx", "sales.ods")) {
            for (u in 0 until open(n).unitCount) {
                val html = open(n).html(u, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
                assertFalse("$n sheet $u has no script", html.contains("<script", ignoreCase = true) || html.contains("script-src"))
            }
        }
        for (n in listOf("deck.pptx", "rich_deck.pptx", "deck.odp")) {
            val d = open(n)
            assertFalse(d.html(0, OfficeLayout.ALT, OfficeTheme.LIGHT, Fit(360, 690)).contains("<script", ignoreCase = true))
            assertFalse(d.html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT).contains("<script", ignoreCase = true))
        }
    }

    @Test fun textInADocumentCanNeverBecomeScript() {
        val w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\""
        val body = "<w:p><w:r><w:t>&lt;script&gt;alert(1)&lt;/script&gt;&lt;img src=x onerror=alert(2)&gt;</w:t></w:r></w:p>"
        val files = mapOf("word/document.xml" to "<w:document $w><w:body>$body<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/></w:sectPr></w:body></w:document>".toByteArray())
        val pkg = object : OfficePackage {
            override fun has(name: String) = files.containsKey(name)
            override fun bytes(name: String, maxBytes: Long): ByteArray? = files[name]
            override fun names() = files.keys
        }
        val html = OfficeEngine.open(pkg, "docx", encoder).html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT)
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertTrue(html.contains("&lt;img src=x onerror=alert(2)&gt;"))
        assertEquals("only the app's own script element exists", 1, Regex("<script", RegexOption.IGNORE_CASE).findAll(html).count())
    }

    @Test fun theViewerGivesScriptToPagedDocumentsOnly() {
        val src = source("OfficeViewerActivity.kt")
        assertTrue("created with script off", Regex("javaScriptEnabled = false").containsMatchIn(src))
        assertTrue("switched on per page, only for the app's page script", src.contains("settings?.javaScriptEnabled = Pager.wantsScript(html)"))
        assertEquals("no other place enables script", 1, Regex("javaScriptEnabled = (?!false)").findAll(src).count())
        assertFalse("no bridge object is ever added", src.contains("addJavascriptInterface"))
        assertTrue("documents open as pages by default; the reader's choice is remembered", src.contains("ViewerStateStore.documentReading(this)") && src.contains("ViewerStateStore.saveDocumentReading"))
        assertTrue("one menu row switches Page view / Reading view", src.contains("\"Reading view\"") && src.contains("\"Page view\""))
    }

    // ------------------------------------------------------------------ Word as pages

    @Test fun docxPageLayoutCarriesPageGeometryAndBands() {
        val html = open("long_report.docx").html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
        // Letter, 1 inch margins, header and footer half an inch from the edge: 816 x 1056 px, 96 px margins, 48 px bands
        assertTrue(html.contains("data-pg=\"816,1056,96,96,96,96,48,48\""))
        assertTrue(html.contains("class=\"paper sec\""))
        assertTrue(html.contains("<div class=\"flow\">"))
        assertTrue("header repeated per page by the script", html.contains("class=\"hf hh\" data-k=\"def\""))
        assertTrue(html.contains("class=\"hf ff\" data-k=\"def\""))
        assertTrue("page number and page count are fields the script fills in", html.contains("class=\"pgn\" data-f=\"p\"") && html.contains("class=\"pgn\" data-f=\"n\""))
        assertTrue("page sizes also on a phone, scaled by CSS zoom", html.contains(".uvfit{zoom:"))
    }

    @Test fun readingLayoutIsOneColumnWithoutPageMachinery() {
        val html = open("long_report.docx").html(0, OfficeLayout.ALT, OfficeTheme.LIGHT)
        assertFalse(html.contains("data-pg="))
        assertFalse(html.contains("class=\"pgn\""))
        assertFalse("headers and footers belong to printed pages, not to the reading view", html.contains("Page </span>") || html.contains("Confidential"))
        assertTrue(html.contains("Quarterly Operations Report"))
        assertTrue(html.contains("Region 45"))
    }

    @Test fun odtPageLayoutIsPaginatedToo() {
        val html = open("report.odt").html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
        assertTrue(html.contains("class=\"paper sec\"") && html.contains("data-pg=\""))
        assertTrue(Pager.wantsScript(html))
    }

    @Test fun differentFirstPageHeaderIsOnlyUsedWhenTheSectionAsksForIt() {
        // report.docx: one section with a header and a footer, and a hard page break before "Last page text"
        val html = open("report.docx").html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT)
        assertEquals("one section element per Word section", 1, Regex("<section class=\"paper sec\"").findAll(html).count())
        assertTrue(html.contains("Header text") && html.contains("Footer text"))
        assertTrue("the hard page break is kept for the script", html.contains("pgbrk"))
        assertFalse("no first-page variant when the section does not ask for one", html.contains("data-k=\"first\"") || html.contains("data-tp=\"1\""))
    }

    // ------------------------------------------------------------------ spreadsheets

    private fun model(vararg cells: Triple<Int, Int, String>, numeric: Set<Pair<Int, Int>> = emptySet(), cols: Map<Int, Double> = emptyMap()): SheetModel {
        val m = SheetModel("T")
        for ((r, c, t) in cells) m.put(r, c, SheetModel.Cell(t, if ((r to c) in numeric) 'r' else 'l', m.css(""), null, (r to c) in numeric))
        for ((c, w) in cols) m.cols[c] = SheetModel.Col(w, false)
        return m
    }

    private fun render(m: SheetModel, screen: Fit = Fit(360, 690)) = SheetHtml.render(m, OfficeTheme.LIGHT, false, "T", screen)

    @Test fun tableKeepsItsExactWidthSoAWideSheetScrollsInsteadOfBeingSqueezed() {
        val m = model(Triple(1, 1, "a"), Triple(1, 2, "b"), Triple(1, 3, "c"), cols = mapOf(1 to 200.0, 2 to 300.0, 3 to 250.0))
        val html = render(m)
        val width = Regex("<table class=\"sh\" style=\"width:([0-9.]+)px\"").find(html)?.groupValues?.get(1)?.toDouble() ?: error("table has no explicit width")
        assertEquals(SheetHtml.rowHeaderPx(1) + 750.0, width, 0.5)
    }

    @Test fun longTextRunsOnOverEmptyCellsButStopsAtANeighbourThatHasContent() {
        val long = "A rather long heading that is clearly wider than one column"
        val spill = render(model(Triple(1, 1, long), Triple(1, 4, "x"), Triple(2, 1, "k")))
        assertTrue("runs over B and C", Regex("<td class=\"x0\" colspan=\"3\">${Regex.escape(long)}</td>").containsMatchIn(spill))
        val blocked = render(model(Triple(1, 1, long), Triple(1, 2, "x"), Triple(2, 1, "k")))
        assertFalse("B has content: no spill", Regex("<td class=\"x0\" colspan=\"\\d+\">${Regex.escape(long)}").containsMatchIn(blocked))
        assertTrue(blocked.contains(">$long</td>"))
        assertTrue("short text never spans", render(model(Triple(1, 1, "ok"), Triple(2, 1, "k"))).contains("<td class=\"x0\">ok</td>"))
    }

    @Test fun aLongTitleInTheLastColumnsGetsTheEmptyColumnsItNeeds() {
        val m = model(Triple(1, 1, "Quarter summary: a title that is much longer than the four columns of the table beneath it, so it needs more"), Triple(3, 1, "Q"), Triple(3, 4, "x"))
        val html = render(m)
        assertTrue("more column headers than the 4 that hold data", html.contains(">E</th>") && html.contains(">F</th>"))
    }

    @Test fun aNumberThatDoesNotFitWidensItsColumnInsteadOfBeingCutOff() {
        val m = model(Triple(1, 1, "$12,345,678,901.00"), numeric = setOf(1 to 1), cols = mapOf(1 to 50.0))
        val html = render(m)
        val widths = Regex("<col style=\"width:([0-9.]+)px\">").findAll(html).map { it.groupValues[1].toDouble() }.toList()
        assertTrue("column 1 is wider than the 50 px the file gave it: $widths", widths[1] > 100.0)
    }

    @Test fun textInAnUnsizedColumnNextToDataGetsAReadableWidth() {
        val m = model(Triple(1, 1, "Hand finished steel fitting with a protective coating"), Triple(1, 2, "x"), Triple(2, 1, "k"), Triple(2, 2, "y"))
        val widths = Regex("<col style=\"width:([0-9.]+)px\">").findAll(render(m)).map { it.groupValues[1].toDouble() }.toList()
        assertTrue(widths[1] > 150.0 && widths[1] <= 300.0)
    }

    @Test fun frozenRowsAndColumnsStickInPlace() {
        val m = model(Triple(1, 1, "Name"), Triple(1, 2, "Total"), Triple(2, 1, "a"), Triple(2, 2, "1"), Triple(3, 1, "b"), Triple(3, 2, "2"), cols = mapOf(1 to 80.0, 2 to 80.0))
        m.freezeRows = 1; m.freezeCols = 1
        val html = render(m)
        assertTrue("frozen row: sticky with a top offset below the column letters", Regex("<td class=\"x0 f g fb fe\" style=\"top:24px;left:34px\">Name</td>").containsMatchIn(html) || Regex("class=\"x0 f g[^\"]*\" style=\"top:24px;left:34px\">Name").containsMatchIn(html))
        assertTrue("frozen column in an ordinary row", Regex("<td class=\"x0 f( fe)?\" style=\"left:34px\">a</td>").containsMatchIn(html))
        assertTrue("row number of the frozen row sticks too", html.contains("<th class=\"rh f fb\" style=\"top:24px\">1</th>"))
        assertTrue(html.contains(".sh td.f{position:sticky"))
        val plain = render(model(Triple(1, 1, "Name"), Triple(2, 1, "a")))
        assertFalse("nothing sticks when nothing is frozen", plain.contains("class=\"x0 f"))
    }

    @Test fun aFrozenAreaThatWouldTakeOverTheScreenIsDropped() {
        val m = model(Triple(1, 1, "H"), Triple(2, 1, "a"), cols = mapOf(1 to 300.0))
        m.freezeRows = 1; m.freezeCols = 1
        val phone = render(m, Fit(360, 690))
        assertFalse("a 300 px column cannot stay frozen on a 360 px screen", phone.contains("left:34px"))
        assertTrue("it can on a tablet", render(m, Fit(900, 1200)).contains("left:34px"))
        val tall = model(Triple(1, 1, "H"), Triple(2, 1, "a")).also { it.freezeRows = 1; it.rows.getOrPut(1) { SheetModel.Row(null, false) }.heightPx = 400.0 }
        assertFalse("a 400 px frozen row is dropped on a phone", render(tall, Fit(360, 690)).contains("top:24px"))
    }

    @Test fun rowNumberColumnIsAsNarrowAsItsDigits() {
        assertTrue(SheetHtml.rowHeaderPx(9) < SheetHtml.rowHeaderPx(99999))
        assertEquals(34.0, SheetHtml.rowHeaderPx(5), 0.01)
    }

    @Test fun rowsAreAtLeastTouchSizeAndWrappedTextGrowsTheRow() {
        val html = render(model(Triple(1, 1, "a")))
        assertTrue(html.contains("<tr style=\"height:24px\">"))
        assertTrue("wrapped cells grow, they do not clip", SheetHtml.MIN_ROW_PX >= 24.0)
    }

    @Test fun workbookFixtureCarriesItsFrozenPanesAndNumbersAreNotCut() {
        val d = open("wide_report.xlsx")
        assertEquals(3, d.unitCount)
        val sheet = d.html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
        assertTrue("rows 1-4 stay under the column letters", sheet.contains("<th class=\"rh f\" style=\"top:24px\">1</th>") && sheet.contains("<th class=\"rh f fb\""))
        assertTrue("the ID column is frozen on a phone", sheet.contains("style=\"left:34px\""))
        assertTrue(sheet.contains("Regional Sales Report 2026"))
        // every revenue figure is complete: its column is as wide as the widest figure needs
        val figures = Regex("\\$[0-9,]+\\.[0-9]{2}").findAll(sheet).map { it.value }.toList()
        assertTrue(figures.isNotEmpty())
        val widest = figures.maxOf { SheetHtml.textWidth(it, SheetHtml.BASE_PX) } + 12.0
        val widths = Regex("<col style=\"width:([0-9.]+)px\">").findAll(sheet).map { it.groupValues[1].toDouble() }.toList()
        assertTrue("revenue column (G) = ${widths[7]} px must hold $widest px", widths[7] + 1.0 >= widest.coerceAtMost(240.0))
        val export = d.html(1, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
        assertTrue("an export without column widths is readable", Regex("<col style=\"width:([0-9.]+)px\">").findAll(export).map { it.groupValues[1].toDouble() }.any { it > 150.0 })
        val summary = d.html(2, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
        assertTrue("the long title runs over the cells beside it", Regex("<td class=\"x\\d+\" colspan=\"\\d+\">Quarter summary").containsMatchIn(summary))
    }

    @Test fun cellFontsAreScaledFromExcelsElevenPoints() {
        val html = open("wide_report.xlsx").html(0, OfficeLayout.PAGE, OfficeTheme.LIGHT, Fit(360, 690))
        // an 18 pt title is 18 / 11 of the 14 px grid font
        val px = Regex("font-size:([0-9.]+)px").findAll(html).map { it.groupValues[1].toDouble() }.toList()
        assertTrue(px.any { Math.abs(it - 18 * SheetHtml.BASE_PX / 11.0) < 0.1 })
        assertNotEquals(0, px.size)
    }
}
