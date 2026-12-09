package com.example.universalviewer.text

import org.junit.Assert.*
import org.junit.Test

class CodeLexerTest {
    private fun spans(ext: String, line: String, state: Int = 0): Pair<List<Triple<String, Int, Int>>, Int> {
        val out = ArrayList<Triple<String, Int, Int>>()
        val spec = Languages.forFile("x.$ext", ext)!!
        val next = CodeLexer(spec).lexLine(line, state) { s, e, k -> out.add(Triple(line.substring(s, e), k, 0)) }
        return out to next
    }
    private fun has(l: List<Triple<String, Int, Int>>, text: String, kind: Int) = l.any { it.first == text && it.second == kind }

    @Test fun kotlinBasics() {
        val (l, st) = spans("kt", "fun main() { val s = \"hi\" // c")
        assertTrue(has(l, "fun", Tok.KEYWORD)); assertTrue(has(l, "val", Tok.KEYWORD))
        assertTrue(has(l, "\"hi\"", Tok.STRING)); assertTrue(has(l, "// c", Tok.COMMENT)); assertEquals(0, st)
    }
    @Test fun blockCommentAcrossLines() {
        val (_, s1) = spans("c", "int a; /* start")
        assertTrue(s1 != 0)
        val (l2, s2) = spans("c", "still */ int b;", s1)
        assertEquals(0, s2); assertTrue(has(l2, "still */", Tok.COMMENT)); assertTrue(has(l2, "int", Tok.TYPE))
    }
    @Test fun nestedRustComment() {
        val (_, s1) = spans("rs", "/* a /* b")
        val (_, s2) = spans("rs", "*/ still", s1)
        assertTrue(s2 != 0)
        val (_, s3) = spans("rs", "*/ done", s2)
        assertEquals(0, s3)
    }
    @Test fun pythonTripleQuote() {
        val (_, s1) = spans("py", "x = \"\"\"doc")
        assertTrue(s1 != 0)
        val (l, s2) = spans("py", "more\"\"\" + y", s1)
        assertEquals(0, s2); assertTrue(has(l, "more\"\"\"", Tok.STRING))
    }
    @Test fun rustLifetimeNotString() {
        val (l, _) = spans("rs", "fn f<'a>(x: &'a str) {}")
        assertTrue(l.none { it.second == Tok.STRING })
    }
    @Test fun jsonKeysAndValues() {
        val (l, _) = spans("json", "  \"name\": \"v\", \"n\": 12, \"b\": true")
        assertTrue(has(l, "\"name\"", Tok.PROPERTY)); assertTrue(has(l, "\"v\"", Tok.STRING))
        assertTrue(has(l, "12", Tok.NUMBER)); assertTrue(has(l, "true", Tok.CONSTANT))
    }
    @Test fun htmlComment() {
        val (l, s) = spans("html", "<div class=\"a\"><!-- x")
        assertTrue(has(l, "<div", Tok.TAG)); assertTrue(has(l, "\"a\"", Tok.STRING)); assertEquals(4, s)
        assertEquals(0, spans("html", "end --> <b>", s).second)
    }
    @Test fun yamlBlockScalar() {
        val (l, s) = spans("yaml", "key: |")
        assertTrue(has(l, "key", Tok.PROPERTY)); assertTrue(s >= 1000)
        val (l2, s2) = spans("yaml", "  text: not a key", s)
        assertTrue(has(l2, "text: not a key", Tok.STRING)); assertEquals(s, s2)
        assertEquals(0, spans("yaml", "other: 1", s).second)
    }
    @Test fun diffAndLog() {
        assertTrue(has(spans("diff", "+added").first, "+added", Tok.ADDED))
        assertTrue(has(spans("diff", "-gone").first, "-gone", Tok.REMOVED))
        val (l, _) = spans("log", "2024-01-02 10:11:12 ERROR boom")
        assertTrue(has(l, "ERROR", Tok.ERROR))
    }
    @Test fun markdownFence() {
        assertEquals(50, spans("md", "```kotlin").second)
        assertEquals(0, spans("md", "```", 50).second)
        assertTrue(has(spans("md", "# Title").first, "# Title", Tok.HEADING))
    }
    @Test fun specialNames() {
        assertEquals("dockerfile", Languages.forFile("Dockerfile", "")!!.name)
        assertNull(Languages.forFile("notes.zzz", "zzz"))
    }
    @Test fun neverThrowsOnGarbage() {
        val rnd = java.util.Random(1)
        for (ext in listOf("kt", "py", "html", "css", "json", "yaml", "toml", "tex", "md", "log", "sql", "sh", "lua")) {
            val spec = Languages.forFile("a.$ext", ext)!!; val lx = CodeLexer(spec); var st = 0
            repeat(300) {
                val len = rnd.nextInt(60); val sb = StringBuilder()
                repeat(len) { sb.append("\"'`/*#<>{}[]()-:\\ \tab1$%@&|=!;,.".let { s -> s[rnd.nextInt(s.length)] }) }
                st = lx.lexLine(sb.toString(), st) { s, e, _ -> assertTrue(s in 0..e && e <= sb.length) }
            }
        }
    }
}
