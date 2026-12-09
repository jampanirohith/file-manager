package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeTextTest {

    private fun paras(blocks: List<OfficeText.Block>) = blocks.filterIsInstance<OfficeText.Block.Para>()

    // ---- DOCX ----

    private val docx = """<?xml version="1.0"?>
        <w:document xmlns:w="x"><w:body>
          <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Chapter One</w:t></w:r></w:p>
          <w:p><w:r><w:t xml:space="preserve">Hello </w:t></w:r><w:r><w:t>world</w:t></w:r><w:r><w:tab/><w:t>tabbed</w:t></w:r></w:p>
          <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/></w:numPr></w:pPr><w:r><w:t>item &amp; more</w:t></w:r></w:p>
          <w:p><w:r><w:t>line1</w:t><w:br/><w:t>line2</w:t></w:r></w:p>
          <w:p><w:r><w:delText>deleted text</w:delText></w:r></w:p>
          <w:tbl>
            <w:tr><w:tc><w:p><w:r><w:t>A1</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B1</w:t></w:r></w:p></w:tc></w:tr>
            <w:tr><w:tc><w:p><w:r><w:t>A2</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B2</w:t></w:r></w:p><w:p><w:r><w:t>B2b</w:t></w:r></w:p></w:tc></w:tr>
          </w:tbl>
          <w:p><w:r><w:t>after table</w:t></w:r></w:p>
        </w:body></w:document>"""

    @Test fun docxHeadingsListsAndText() {
        val blocks = OfficeText.parseDocx(docx)
        val p = paras(blocks)
        assertEquals(OfficeText.Block.Para("Chapter One", 1, false), p[0])
        assertEquals("Hello world\ttabbed", p[1].text)
        assertEquals(OfficeText.Block.Para("item & more", 0, true), p[2])
        assertEquals("line1\nline2", p[3].text)
        assertTrue("deleted text must not appear", p.none { it.text.contains("deleted") })
        assertEquals("after table", p.last().text)
    }

    @Test fun docxTablesKeepRowsAndCells() {
        val table = OfficeText.parseDocx(docx).filterIsInstance<OfficeText.Block.Table>().single()
        assertEquals(listOf(listOf("A1", "B1"), listOf("A2", "B2 B2b")), table.rows)
    }

    @Test fun docxNestedTableIsFlattenedIntoItsCell() {
        val xml = """<w:document><w:body><w:tbl><w:tr><w:tc>
            <w:p><w:r><w:t>outer</w:t></w:r></w:p>
            <w:tbl><w:tr><w:tc><w:p><w:r><w:t>inner</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
            </w:tc></w:tr></w:tbl></w:body></w:document>"""
        val table = OfficeText.parseDocx(xml).filterIsInstance<OfficeText.Block.Table>().single()
        assertEquals(1, table.rows.size)
        assertTrue(table.rows[0][0].contains("outer") && table.rows[0][0].contains("inner"))
    }

    // ---- PPTX ----

    @Test fun pptxTitleAndBodyText() {
        val slide = """<p:sld><p:cSld><p:spTree>
            <p:sp><p:nvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>Quarterly review</a:t></a:r></a:p></p:txBody></p:sp>
            <p:sp><p:nvSpPr><p:nvPr><p:ph idx="1"/></p:nvPr></p:nvSpPr><p:txBody>
               <a:p><a:r><a:t>First point</a:t></a:r></a:p><a:p><a:r><a:t>Second</a:t></a:r><a:br/><a:r><a:t>point</a:t></a:r></a:p></p:txBody></p:sp>
            </p:spTree></p:cSld></p:sld>"""
        val p = paras(OfficeText.parsePptxSlide(slide))
        assertEquals(listOf("Quarterly review", "First point", "Second\npoint"), p.map { it.text })
        assertEquals(3, p[0].heading)
        assertEquals(0, p[1].heading)
    }

    @Test fun pptxSlidesAreOrderedNaturally() {
        fun slide(text: String) = "<p:sld><p:sp><a:p><a:r><a:t>$text</a:t></a:r></a:p></p:sp></p:sld>"
        val parts = mapOf(
            "ppt/slides/slide10.xml" to slide("ten"),
            "ppt/slides/slide2.xml" to slide("two"),
            "ppt/slides/slide1.xml" to slide("one")
        )
        val result = OfficeText.parse("pptx", parts) as OfficeText.Result.Text
        assertEquals(listOf("Slide 1", "one", "Slide 2", "two", "Slide 3", "ten"), paras(result.blocks).map { it.text })
    }

    // ---- XLSX ----

    private val workbook = """<workbook xmlns:r="r"><sheets>
        <sheet name="Data" sheetId="1" r:id="rId2"/><sheet name="Notes" sheetId="2" r:id="rId1"/></sheets></workbook>"""
    private val rels = """<Relationships>
        <Relationship Id="rId1" Target="worksheets/sheet2.xml" Type="t"/>
        <Relationship Id="rId2" Target="/xl/worksheets/sheet1.xml" Type="t"/></Relationships>"""
    private val shared = """<sst><si><t>Name</t></si><si><r><t>Rich </t></r><r><t>text</t></r></si>
        <si><t>Tokyo</t><rPh sb="0"><t>PHONETIC</t></rPh></si></sst>"""
    private val sheet1 = """<worksheet><sheetData>
        <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="inlineStr"><is><t>inline</t></is></c></row>
        <row r="3"><c r="A3"><v>42</v></c><c r="C3" t="b"><v>1</v></c><c r="D3" t="s"><v>2</v></c><c r="E3" t="str"><f>A3&amp;"x"</f><v>42x</v></c></row>
        </sheetData></worksheet>"""
    private val sheet2 = """<worksheet><sheetData><row r="1"><c r="B1"><v>3.5</v></c></row></sheetData></worksheet>"""

    @Test fun xlsxSheetsInWorkbookOrderWithSharedStrings() {
        val parts = mapOf(
            "xl/workbook.xml" to workbook, "xl/_rels/workbook.xml.rels" to rels, "xl/sharedStrings.xml" to shared,
            "xl/worksheets/sheet1.xml" to sheet1, "xl/worksheets/sheet2.xml" to sheet2
        )
        val result = OfficeText.parse("xlsx", parts) as OfficeText.Result.Spreadsheet
        assertEquals(listOf("Data", "Notes"), result.sheets.map { it.name })
        val rows = result.sheets[0].rows
        assertEquals(listOf("Name", "Rich text", "inline"), rows[0])
        assertEquals(emptyList<String>(), rows[1]) // skipped row 2 stays an empty row
        assertEquals(listOf("42", "", "TRUE", "Tokyo", "42x"), rows[2])
        assertEquals(listOf("", "3.5"), result.sheets[1].rows[0])
    }

    @Test fun xlsxWithoutWorkbookFallsBackToSheetFiles() {
        val parts = mapOf("xl/worksheets/sheet2.xml" to sheet2, "xl/worksheets/sheet1.xml" to sheet1, "xl/sharedStrings.xml" to shared)
        val result = OfficeText.parse("xlsx", parts) as OfficeText.Result.Spreadsheet
        assertEquals(listOf("Sheet 1", "Sheet 2"), result.sheets.map { it.name })
    }

    @Test fun columnLetters() {
        assertEquals(0, OfficeText.columnIndex("A1"))
        assertEquals(25, OfficeText.columnIndex("Z9"))
        assertEquals(26, OfficeText.columnIndex("AA1"))
        assertEquals(701, OfficeText.columnIndex("ZZ1"))
        assertEquals(-1, OfficeText.columnIndex("12"))
    }

    @Test fun xlsxColumnsAreCapped() {
        val xml = "<worksheet><sheetData><row r=\"1\"><c r=\"ZZZ1\"><v>1</v></c><c r=\"A1\"><v>2</v></c></row></sheetData></worksheet>"
        val rows = OfficeText.parseXlsxSheet(xml, emptyList())
        assertEquals(listOf("2"), rows[0])
    }

    // ---- ODF ----

    private val odt = """<office:document-content><office:body><office:text>
        <text:h text:outline-level="2">Heading</text:h>
        <text:p>Hello<text:s text:c="2"/>there<text:tab/>x<text:span> bold</text:span><text:line-break/>next</text:p>
        <text:list><text:list-item><text:p>bullet</text:p></text:list-item></text:list>
        <table:table table:name="T"><table:table-row>
          <table:table-cell><text:p>a</text:p></table:table-cell><table:table-cell><text:p>b</text:p></table:table-cell>
        </table:table-row></table:table>
        <text:p>end</text:p>
        </office:text></office:body></office:document-content>"""

    @Test fun odtParagraphsListsAndTables() {
        val blocks = OfficeText.parseOdfText(odt)
        val p = paras(blocks)
        assertEquals(OfficeText.Block.Para("Heading", 2, false), p[0])
        assertEquals("Hello  there\tx bold\nnext", p[1].text)
        assertEquals(OfficeText.Block.Para("bullet", 0, true), p[2])
        assertEquals("end", p[3].text)
        assertEquals(listOf(listOf("a", "b")), blocks.filterIsInstance<OfficeText.Block.Table>().single().rows)
    }

    @Test fun odpSlidesGetHeadings() {
        val xml = """<office:document-content><office:body><office:presentation>
            <draw:page draw:name="intro"><draw:frame><draw:text-box><text:p>Welcome</text:p></draw:text-box></draw:frame></draw:page>
            <draw:page draw:name=""><draw:frame><draw:text-box><text:p>Second</text:p></draw:text-box></draw:frame></draw:page>
            </office:presentation></office:body></office:document-content>"""
        assertEquals(listOf("Slide 1 · intro", "Welcome", "Slide 2", "Second"), paras(OfficeText.parseOdfText(xml)).map { it.text })
    }

    @Test fun odsSheetsUseDisplayedTextAndRepeats() {
        val xml = """<office:document-content><office:body><office:spreadsheet>
            <table:table table:name="Budget">
              <table:table-row>
                <table:table-cell office:value-type="string"><text:p>Item</text:p></table:table-cell>
                <table:table-cell office:value-type="float" office:value="1234.5"><text:p>1,234.50</text:p></table:table-cell>
                <table:table-cell office:value-type="float" office:value="7"/>
              </table:table-row>
              <table:table-row table:number-rows-repeated="1000000"><table:table-cell table:number-columns-repeated="1024"/></table:table-row>
            </table:table>
            <table:table table:name="Second"><table:table-row><table:table-cell><text:p>only</text:p></table:table-cell></table:table-row></table:table>
            </office:spreadsheet></office:body></office:document-content>"""
        val sheets = OfficeText.parseOdfSheets(xml)
        assertEquals(listOf("Budget", "Second"), sheets.map { it.name })
        assertEquals(listOf(listOf("Item", "1,234.50", "7")), sheets[0].rows) // trailing empty rows dropped
        assertEquals(listOf(listOf("only")), sheets[1].rows)
    }

    // ---- dispatch ----

    @Test fun wantedEntriesPerFormat() {
        assertTrue(OfficeText.wanted("docx", "word/document.xml"))
        assertTrue(!OfficeText.wanted("docx", "word/media/image1.png"))
        assertTrue(OfficeText.wanted("xlsx", "xl/worksheets/sheet3.xml"))
        assertTrue(OfficeText.wanted("pptx", "ppt/slides/slide1.xml"))
        assertTrue(!OfficeText.wanted("pptx", "ppt/slideLayouts/slideLayout1.xml"))
        assertTrue(OfficeText.wanted("ods", "content.xml"))
        assertTrue(!OfficeText.wanted("doc", "content.xml"))
    }

    @Test fun missingPartsAreReportedNotThrown() {
        assertTrue(OfficeText.parse("docx", emptyMap()) is OfficeText.Result.Failed)
        assertTrue(OfficeText.parse("xlsx", emptyMap()) is OfficeText.Result.Failed)
        assertTrue(OfficeText.parse("odt", emptyMap()) is OfficeText.Result.Failed)
        assertTrue(OfficeText.parse("pptx", emptyMap()) is OfficeText.Result.Failed)
    }

    @Test fun garbageXmlDoesNotCrash() {
        val r = OfficeText.parse("docx", mapOf("word/document.xml" to "<w:p><w:t>unterminated"))
        assertTrue(r is OfficeText.Result.Text || r is OfficeText.Result.Failed)
    }
}
