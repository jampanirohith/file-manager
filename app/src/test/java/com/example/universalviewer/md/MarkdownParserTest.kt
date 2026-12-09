package com.example.universalviewer.md

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {

    private fun parse(s: String) = MarkdownParser.parse(s).blocks
    private fun inl(s: String) = MarkdownInlineParser(emptyMap()).parse(s)
    private fun text(list: List<Inline>) = MarkdownInlineParser.plain(list)

    @Test fun headingsAtxAndSetext() {
        val b = parse("# One\n\n## Two ##\n\nThree\n=====\n\nFour\n----\n")
        assertEquals(listOf(1, 2, 1, 2), b.map { (it as Block.Heading).level })
        assertEquals("Two", text((b[1] as Block.Heading).content))
    }

    @Test fun hashtagIsNotAHeading() {
        val b = parse("#hashtag\n")
        assertTrue(b[0] is Block.Paragraph)
    }

    @Test fun emphasisStrongStrike() {
        val r = inl("a *b* **c** ~~d~~ _e_ __f__")
        assertEquals(2, r.count { it is Inline.Emphasis })
        assertEquals(2, r.count { it is Inline.Strong })
        assertTrue(r.any { it is Inline.Strike })
        assertEquals("a b c d e f", text(r))
    }

    @Test fun nestedEmphasis() {
        val r = inl("***both***")
        val outer = r.single()
        assertTrue(outer is Inline.Emphasis || outer is Inline.Strong)
        assertEquals("both", text(r))
    }

    @Test fun snakeCaseIsNotEmphasis() {
        assertEquals("snake_case_name", text(inl("snake_case_name")))
        assertTrue(inl("snake_case_name").all { it is Inline.Text })
    }

    @Test fun unmatchedStarsStayLiteral() {
        assertEquals("2 * 3 * 4", text(inl("2 * 3 * 4")))
    }

    @Test fun codeSpanKeepsMarkup() {
        val r = inl("use `*not em*` here")
        assertTrue(r.any { it is Inline.Code && it.text == "*not em*" })
    }

    @Test fun linksAndImages() {
        val r = inl("[site](https://example.com/a(b)) and ![logo](img/a.png)")
        val link = r.filterIsInstance<Inline.Link>().single()
        assertEquals("https://example.com/a(b)", link.url)
        val img = r.filterIsInstance<Inline.Image>().single()
        assertEquals("logo", img.alt)
        assertEquals("img/a.png", img.url)
    }

    @Test fun referenceLinks() {
        val doc = parse("See [the docs][d] and [d].\n\n[d]: https://example.com/docs \"Docs\"\n")
        val p = doc.single() as Block.Paragraph
        assertEquals(2, p.content.count { it is Inline.Link })
    }

    @Test fun bareUrlTrimsTrailingPunctuation() {
        val link = inl("go to https://example.com/x). Then").filterIsInstance<Inline.Link>().single()
        assertEquals("https://example.com/x", link.url)
    }

    @Test fun autolinkAndEmail() {
        val r = inl("<https://a.example/x> <me@example.com>")
        assertEquals(listOf("https://a.example/x", "mailto:me@example.com"), r.filterIsInstance<Inline.Link>().map { it.url })
    }

    @Test fun htmlIsNeverKept() {
        val r = inl("a <b>bold</b> <script>alert(1)</script> b<br>c")
        val plain = text(r)
        assertFalse(plain.contains("<b>"))
        assertTrue(plain.contains("bold"))
        assertTrue(r.contains(Inline.LineBreak))
    }

    @Test fun htmlBlocksDropScriptsAndComments() {
        val b = parse("<!-- hidden -->\n\n<script>\nalert(1)\n</script>\n\n<div>\nhello\n</div>\n")
        assertEquals(1, b.size)
        assertEquals("hello", text((b[0] as Block.Paragraph).content).trim())
    }

    @Test fun imgTagBecomesImage() {
        val r = inl("<img src=\"a.png\" alt=\"A cat\">")
        val img = r.single() as Inline.Image
        assertEquals("a.png", img.url); assertEquals("A cat", img.alt)
    }

    @Test fun entitiesAndEscapes() {
        assertEquals("a & b < c © \\ *", text(inl("a &amp; b &lt; c &copy; \\\\ \\*")))
        assertEquals("A", text(inl("&#65;")))
        assertEquals("A", text(inl("&#x41;")))
    }

    @Test fun hardBreak() {
        assertTrue(inl("one  \ntwo").contains(Inline.LineBreak))
        assertTrue(inl("one\\\ntwo").contains(Inline.LineBreak))
        assertFalse(inl("one\ntwo").contains(Inline.LineBreak))
    }

    @Test fun fencedCode() {
        val b = parse("```kotlin\nval x = 1\n\n  indented\n```\nafter\n")
        val c = b[0] as Block.Code
        assertEquals("kotlin", c.language)
        assertEquals("val x = 1\n\n  indented", c.text)
        assertTrue(b[1] is Block.Paragraph)
    }

    @Test fun unclosedFenceRunsToEnd() {
        val c = parse("```\nabc\ndef").single() as Block.Code
        assertEquals("abc\ndef", c.text)
    }

    @Test fun tildeFenceNeedsMatchingClose() {
        val c = parse("~~~\n```\nstill code\n~~~\n").single() as Block.Code
        assertEquals("```\nstill code", c.text)
    }

    @Test fun indentedCode() {
        val c = parse("    a\n    b\n").single() as Block.Code
        assertEquals("a\nb", c.text)
    }

    @Test fun tablesWithAlignment() {
        val t = parse("| A | B | C |\n|:--|:-:|--:|\n| 1 | 2 | 3 |\n| x | y |\n").single() as Block.Table
        assertEquals(listOf(Align.LEFT, Align.CENTER, Align.RIGHT), t.aligns)
        assertEquals(2, t.rows.size)
        assertEquals(3, t.rows[1].size)
        assertEquals("", text(t.rows[1][2]))
    }

    @Test fun tableWithoutOuterPipes() {
        val t = parse("A | B\n--|--\n1 | 2\n").single() as Block.Table
        assertEquals(2, t.header.size)
    }

    @Test fun escapedPipeInCell() {
        val t = parse("| a |\n|---|\n| x \\| y |\n").single() as Block.Table
        assertEquals("x | y", text(t.rows[0][0]))
    }

    @Test fun pipeLineWithoutDelimiterIsParagraph() {
        assertTrue(parse("a | b\nc | d\n").single() is Block.Paragraph)
    }

    @Test fun bulletAndOrderedLists() {
        val l = parse("- a\n- b\n  - c\n- d\n").single() as Block.ListBlock
        assertFalse(l.ordered)
        assertEquals(3, l.items.size)
        assertTrue(l.tight)
        assertTrue(l.items[1].blocks.last() is Block.ListBlock)
        val o = parse("3. x\n4. y\n").single() as Block.ListBlock
        assertTrue(o.ordered); assertEquals(3, o.start)
    }

    @Test fun differentBulletStartsNewList() {
        assertEquals(2, parse("- a\n* b\n").size)
    }

    @Test fun looseList() {
        val l = parse("- a\n\n- b\n").single() as Block.ListBlock
        assertFalse(l.tight)
    }

    @Test fun taskLists() {
        val l = parse("- [ ] todo\n- [x] done\n- [X] also\n- plain\n").single() as Block.ListBlock
        assertEquals(listOf(true, true, true, false), l.items.map { it.task })
        assertEquals(listOf(false, true, true, false), l.items.map { it.checked })
        assertEquals("todo", text((l.items[0].blocks[0] as Block.Paragraph).content))
    }

    @Test fun listItemWithParagraphsAndCode() {
        val l = parse("1. first\n\n   second para\n\n   ```\n   code\n   ```\n2. next\n").single() as Block.ListBlock
        assertEquals(2, l.items.size)
        assertEquals(3, l.items[0].blocks.size)
        assertTrue(l.items[0].blocks[2] is Block.Code)
    }

    @Test fun lazyContinuationInList() {
        val l = parse("- one\ncontinued\n- two\n").single() as Block.ListBlock
        assertEquals(2, l.items.size)
        assertEquals("one continued", text((l.items[0].blocks[0] as Block.Paragraph).content))
    }

    @Test fun orderedListNotStartingAtOneDoesNotInterruptParagraph() {
        val b = parse("text\n2. not a list\n")
        assertEquals(1, b.size)
        assertTrue(b[0] is Block.Paragraph)
    }

    @Test fun thematicBreakNotList() {
        assertTrue(parse("* * *\n").single() is Block.Rule)
        assertTrue(parse("---\n").single() is Block.Rule)
    }

    @Test fun blockQuoteNestedAndLazy() {
        val q = parse("> a\n> > b\ncontinues\n").single() as Block.Quote
        assertEquals(2, q.blocks.size)
        assertEquals("a", text((q.blocks[0] as Block.Paragraph).content))
        val inner = q.blocks.filterIsInstance<Block.Quote>()
        assertEquals(1, inner.size)
    }

    @Test fun quoteContainsList() {
        val q = parse("> - a\n> - b\n").single() as Block.Quote
        assertTrue(q.blocks.single() is Block.ListBlock)
    }

    @Test fun frontMatter() {
        val b = parse("---\ntitle: Hello\ntags: [a]\n---\n# Body\n")
        assertTrue(b[0] is Block.FrontMatter)
        assertEquals("title: Hello\ntags: [a]", (b[0] as Block.FrontMatter).text)
        assertTrue(b[1] is Block.Heading)
    }

    @Test fun twoRulesAreNotFrontMatter() {
        val b = parse("---\njust text\n---\n")
        assertFalse(b[0] is Block.FrontMatter)
    }

    @Test fun mathBlocksAndInline() {
        val b = parse("\$\$\nx^2 + y^2\n\$\$\n\nInline \$a_1\$ here, costs \$5 and \$10.\n")
        assertTrue(b[0] is Block.Math)
        val p = b[1] as Block.Paragraph
        assertEquals(1, p.content.count { it is Inline.Math })
        assertTrue(text(p.content).contains("\$5 and \$10"))
    }

    @Test fun singleLineDisplayMath() {
        val m = parse("\$\$ E = mc^2 \$\$\n").single() as Block.Math
        assertEquals("E = mc^2", m.tex)
    }

    @Test fun deepNestingDoesNotOverflow() {
        val src = (1..400).joinToString("") { ">" } + " deep\n"
        val doc = MarkdownParser.parse(src)
        assertTrue(doc.blocks.isNotEmpty())
        val lists = (0 until 200).joinToString("\n") { " ".repeat(it * 2) + "- x" }
        assertTrue(MarkdownParser.parse(lists).blocks.isNotEmpty())
    }

    @Test fun manyDelimitersStayFast() {
        val src = "*".repeat(50_000) + " text " + "_".repeat(50_000)
        val start = System.nanoTime()
        MarkdownParser.parse(src)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }

    @Test fun emptyAndWhitespaceInput() {
        assertTrue(parse("").isEmpty())
        assertTrue(parse("\n\n   \n").isEmpty())
    }

    @Test fun crlfAndTabs() {
        val b = parse("# T\r\n\r\n\t- not list but code\r\n")
        assertTrue(b[1] is Block.Code)
    }

    @Test fun slug() {
        assertEquals("hello-world-2", MarkdownParser.slug("Hello, World 2"))
    }

    // ---- MathText ----

    @Test fun mathText() {
        assertEquals("x² + y²", MathText.toText("x^2 + y^2"))
        assertEquals("a₁", MathText.toText("a_1"))
        assertEquals("α + β", MathText.toText("\\alpha + \\beta"))
        assertEquals("(a+b)/c", MathText.toText("\\frac{a+b}{c}").replace("(a + b)", "(a+b)"))
        assertEquals("√x", MathText.toText("\\sqrt{x}"))
        assertEquals("∑ᵢ₌₁ⁿ", MathText.toText("\\sum_{i=1}^{n}").replace("∑ᵢ₌₁ⁿ", "∑ᵢ₌₁ⁿ"))
        assertEquals("ℝ", MathText.toText("\\mathbb{R}"))
        assertEquals("x ≤ y", MathText.toText("x \\leq y"))
    }

    @Test fun mathTextSurvivesGarbage() {
        MathText.toText("\\frac{{{{{")
        MathText.toText("}}}}\\")
        MathText.toText("^".repeat(10_000))
        MathText.toText("{".repeat(5_000))
    }
}
