package com.example.universalviewer.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds tiny real packages in memory and checks what the renderers produce. */
class OfficeRenderTest {

    private class MapPackage(val parts: Map<String, ByteArray>) : OfficePackage {
        override fun has(name: String) = parts.containsKey(name)
        override fun bytes(name: String, maxBytes: Long): ByteArray? = parts[name]?.takeIf { it.size <= maxBytes }
        override fun names() = parts.keys
    }

    private fun pkg(vararg files: Pair<String, String>) = MapPackage(files.associate { it.first to it.second.toByteArray() })
    private val encoder = ImageEncoder { _, _ -> "data:image/png;base64,AAAA" }
    private val W = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\""

    private fun docx(body: String, extra: Array<Pair<String, String>> = emptyArray()) = pkg(
        "word/document.xml" to "<w:document $W><w:body>$body<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\"/></w:sectPr></w:body></w:document>",
        *extra
    )

    private fun render(doc: OfficeDocument, unit: Int = 0, layout: OfficeLayout = OfficeLayout.PAGE) = doc.html(unit, layout, OfficeTheme.DARK)

    @Test fun docxFormattingAndEscaping() {
        val d = OfficeEngine.open(docx("""<w:p><w:r><w:rPr><w:b/><w:color w:val="FF0000"/></w:rPr><w:t>Bold red</w:t></w:r><w:r><w:t xml:space="preserve"> &lt;script&gt;alert(1)&lt;/script&gt;</w:t></w:r></w:p>"""), "docx", encoder)
        val html = render(d)
        assertTrue(html.contains("font-weight:700"))
        assertTrue(html.contains("color:#FF0000"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(html.contains("<script>alert"))
        assertTrue("strict CSP", html.contains("Content-Security-Policy"))
    }

    @Test fun docxTableWithMergeAndList() {
        val numbering = "<w:numbering $W><w:abstractNum w:abstractNumId=\"0\"><w:lvl w:ilvl=\"0\"><w:start w:val=\"1\"/><w:numFmt w:val=\"decimal\"/><w:lvlText w:val=\"%1.\"/><w:pPr><w:ind w:left=\"720\" w:hanging=\"360\"/></w:pPr></w:lvl></w:abstractNum><w:num w:numId=\"1\"><w:abstractNumId w:val=\"0\"/></w:num></w:numbering>"
        val body = """<w:p><w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr></w:pPr><w:r><w:t>First</w:t></w:r></w:p>
            <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr></w:pPr><w:r><w:t>Second</w:t></w:r></w:p>
            <w:tbl><w:tblGrid><w:gridCol w:w="2000"/><w:gridCol w:w="2000"/></w:tblGrid>
            <w:tr><w:tc><w:tcPr><w:gridSpan w:val="2"/></w:tcPr><w:p><w:r><w:t>Wide</w:t></w:r></w:p></w:tc></w:tr>
            <w:tr><w:tc><w:tcPr><w:vMerge w:val="restart"/></w:tcPr><w:p><w:r><w:t>A</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B</w:t></w:r></w:p></w:tc></w:tr>
            <w:tr><w:tc><w:tcPr><w:vMerge/></w:tcPr><w:p/></w:tc><w:tc><w:p><w:r><w:t>C</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"""
        val html = render(OfficeEngine.open(docx(body, arrayOf("word/numbering.xml" to numbering)), "docx", encoder))
        assertTrue(html.contains(">1.</span>"))
        assertTrue(html.contains(">2.</span>"))
        assertTrue(html.contains("colspan=\"2\""))
        assertTrue(html.contains("rowspan=\"2\""))
    }

    @Test fun docxLinksOnlyAllowSafeSchemes() {
        val rels = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"x/hyperlink\" Target=\"javascript:alert(1)\" TargetMode=\"External\"/><Relationship Id=\"rId2\" Type=\"x/hyperlink\" Target=\"https://example.org\" TargetMode=\"External\"/></Relationships>"
        val body = "<w:p><w:hyperlink r:id=\"rId1\"><w:r><w:t>bad</w:t></w:r></w:hyperlink><w:hyperlink r:id=\"rId2\"><w:r><w:t>good</w:t></w:r></w:hyperlink></w:p>"
        val html = render(OfficeEngine.open(docx(body, arrayOf("word/_rels/document.xml.rels" to rels)), "docx", encoder))
        assertFalse(html.contains("javascript:"))
        assertTrue(html.contains("href=\"https://example.org\""))
    }

    @Test fun docxReflowLayoutDropsFixedPageWidth() {
        val d = OfficeEngine.open(docx("<w:p><w:r><w:t>x</w:t></w:r></w:p>"), "docx", encoder)
        assertTrue(render(d, 0, OfficeLayout.PAGE).contains("width:612pt"))
        assertFalse(render(d, 0, OfficeLayout.ALT).contains("width:612pt"))
    }

    @Test fun xlsxFormatsStylesAndMerges() {
        val wb = "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet name=\"Data\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"
        val rels = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"x/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>"
        val styles = "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><numFmts count=\"1\"><numFmt numFmtId=\"164\" formatCode=\"#,##0.00\"/></numFmts><fonts count=\"2\"><font><sz val=\"11\"/></font><font><b/><color rgb=\"FFFFFFFF\"/></font></fonts><fills count=\"3\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill><fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF7B3FCC\"/></patternFill></fill></fills><borders count=\"1\"><border/></borders><cellXfs count=\"3\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/><xf numFmtId=\"164\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/><xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\"/></cellXfs></styleSheet>"
        val sst = "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><si><t>Head</t></si><si><r><t>Rich </t></r><r><t>text</t></r></si></sst>"
        val sheet = "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><cols><col min=\"1\" max=\"1\" width=\"20\"/></cols><sheetData><row r=\"1\"><c r=\"A1\" s=\"2\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row><row r=\"2\"><c r=\"A2\" s=\"1\"><v>1234.5</v></c><c r=\"B2\" t=\"b\"><v>1</v></c></row></sheetData><mergeCells><mergeCell ref=\"A3:B3\"/></mergeCells></worksheet>"
        val d = OfficeEngine.open(pkg("xl/workbook.xml" to wb, "xl/_rels/workbook.xml.rels" to rels, "xl/styles.xml" to styles, "xl/sharedStrings.xml" to sst, "xl/worksheets/sheet1.xml" to sheet), "xlsx", encoder)
        assertEquals(OfficeKind.SHEETS, d.kind)
        val html = render(d)
        assertTrue(html.contains("Head"))
        assertTrue(html.contains("Rich text"))
        assertTrue(html.contains("1,234.50"))
        assertTrue(html.contains("TRUE"))
        assertTrue(html.contains("background:#7B3FCC"))
        assertTrue(html.contains("<th class=\"ch\">A</th>"))
    }

    @Test fun pptxSlideTextAndShapeFill() {
        val ns = "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\""
        val pres = "<p:presentation $ns><p:sldIdLst><p:sldId id=\"256\" r:id=\"rId1\"/></p:sldIdLst><p:sldSz cx=\"9144000\" cy=\"6858000\"/></p:presentation>"
        val presRels = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"x/slide\" Target=\"slides/slide1.xml\"/></Relationships>"
        val slide = "<p:sld $ns><p:cSld><p:spTree><p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Box\"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x=\"914400\" y=\"914400\"/><a:ext cx=\"2743200\" cy=\"914400\"/></a:xfrm><a:prstGeom prst=\"rect\"/><a:solidFill><a:srgbClr val=\"BB86FC\"/></a:solidFill></p:spPr><p:txBody><a:bodyPr/><a:p><a:r><a:rPr sz=\"2400\" b=\"1\"/><a:t>Hello slide</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"
        val d = OfficeEngine.open(pkg("ppt/presentation.xml" to pres, "ppt/_rels/presentation.xml.rels" to presRels, "ppt/slides/slide1.xml" to slide), "pptx", encoder)
        assertEquals(OfficeKind.SLIDES, d.kind)
        assertEquals(1, d.unitCount)
        val html = render(d)
        assertTrue(html.contains("Hello slide"))
        assertTrue(html.contains("fill=\"#BB86FC\""))
        assertTrue(html.contains("font-weight:700"))
        assertTrue(d.slideStridePx > 500)
        // one-slide layout still renders
        assertTrue(render(d, 0, OfficeLayout.ALT).contains("Hello slide"))
    }

    @Test fun pptxSlideOrderFollowsPresentationNotFileNames() {
        val ns = "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\""
        fun slide(t: String) = "<p:sld $ns><p:cSld><p:spTree><p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"t\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"1000000\" cy=\"500000\"/></a:xfrm></p:spPr><p:txBody><a:bodyPr/><a:p><a:r><a:t>$t</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"
        val pres = "<p:presentation $ns><p:sldIdLst><p:sldId id=\"1\" r:id=\"rA\"/><p:sldId id=\"2\" r:id=\"rB\"/></p:sldIdLst><p:sldSz cx=\"9144000\" cy=\"6858000\"/></p:presentation>"
        val rels = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rA\" Type=\"x/slide\" Target=\"slides/slide2.xml\"/><Relationship Id=\"rB\" Type=\"x/slide\" Target=\"slides/slide1.xml\"/></Relationships>"
        val d = OfficeEngine.open(pkg("ppt/presentation.xml" to pres, "ppt/_rels/presentation.xml.rels" to rels, "ppt/slides/slide1.xml" to slide("SECOND"), "ppt/slides/slide2.xml" to slide("FIRST")), "pptx", encoder)
        val html = render(d)
        assertTrue(html.indexOf("FIRST") in 0 until html.indexOf("SECOND"))
    }

    @Test fun odtParagraphsListsAndEscaping() {
        val content = "<office:document-content xmlns:office=\"urn:o\" xmlns:text=\"urn:t\" xmlns:style=\"urn:s\" xmlns:fo=\"urn:f\"><office:automatic-styles><style:style style:name=\"B\" style:family=\"text\"><style:text-properties fo:font-weight=\"bold\"/></style:style></office:automatic-styles><office:body><office:text><text:h text:outline-level=\"1\">Title</text:h><text:p>Plain <text:span text:style-name=\"B\">bold &lt;i&gt;</text:span></text:p></office:text></office:body></office:document-content>"
        val d = OfficeEngine.open(pkg("content.xml" to content), "odt", encoder)
        val html = render(d)
        assertTrue(html.contains("Title"))
        assertTrue(html.contains("font-weight:700"))
        assertTrue(html.contains("bold &lt;i&gt;"))
    }

    @Test fun unsupportedFormatsAreReportedNotCrashed() {
        try { OfficeEngine.open(pkg("x" to "y"), "doc", encoder); throw AssertionError("should not open") } catch (_: OfficeEngine.UnsupportedFormat) { }
        assertTrue(OfficeEngine.supports("DOCX"))
        assertFalse(OfficeEngine.supports("doc"))
    }

    @Test fun hostileDeepNestingDoesNotCrash() {
        val deep = "<w:tbl>".repeat(40) + "<w:tr><w:tc><w:p><w:r><w:t>deep</w:t></w:r></w:p></w:tc></w:tr>" + "</w:tbl>".repeat(40)
        val d = OfficeEngine.open(docx(deep), "docx", encoder)
        assertTrue(render(d).contains("deep") || render(d).isNotEmpty())
    }
}
