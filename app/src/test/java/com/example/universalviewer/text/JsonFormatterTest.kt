package com.example.universalviewer.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonFormatterTest {

    @Test fun formatsObjectsAndArrays() {
        val r = JsonFormatter.format("""{"a":1,"b":[1,2,{"c":null}],"d":{}}""")
        assertTrue(r.ok)
        assertEquals("{\n  \"a\": 1,\n  \"b\": [\n    1,\n    2,\n    {\n      \"c\": null\n    }\n  ],\n  \"d\": {}\n}", r.text)
    }

    @Test fun keepsNumbersExactly() {
        val r = JsonFormatter.format("""[1.0, 12345678901234567890, 1e400, -0.0]""")
        assertTrue(r.ok)
        assertEquals("[\n  1.0,\n  12345678901234567890,\n  1e400,\n  -0.0\n]", r.text)
    }

    @Test fun keepsStringsWithBracketsAndEscapes() {
        val r = JsonFormatter.format("""{"k":"a,b:{c}\"[x]","e":"\\"}""")
        assertTrue(r.ok)
        assertTrue(r.text.contains("\"a,b:{c}\\\"[x]\""))
        assertTrue(r.text.contains("\"\\\\\""))
    }

    @Test fun json5Features() {
        val r = JsonFormatter.format("{ // note\n  unquoted: 'single', hex: 0xFF, list: [1,2,], }")
        assertTrue(r.ok)
        assertTrue(r.json5Features.containsAll(listOf("comments", "unquoted keys", "single-quoted strings", "JSON5 numbers", "trailing commas")))
        assertTrue(r.text.contains("// note"))
        assertTrue(r.text.contains("unquoted: 'single'"))
    }

    @Test fun blockCommentSurvives() {
        val r = JsonFormatter.format("/* head */ {\"a\": /* mid */ 1}")
        assertTrue(r.ok)
        assertTrue(r.text.contains("/* head */"))
        assertTrue(r.text.contains("/* mid */"))
    }

    @Test fun multipleTopLevelValues() {
        val r = JsonFormatter.format("{\"a\":1}\n{\"b\":2}\n")
        assertTrue(r.ok)
        assertEquals("{\n  \"a\": 1\n}\n{\n  \"b\": 2\n}", r.text)
    }

    @Test fun reportsStructuralProblems() {
        assertFalse(JsonFormatter.format("{\"a\": [1, 2}").ok)
        assertFalse(JsonFormatter.format("{\"a\": \"open").ok)
        assertFalse(JsonFormatter.format("[1, 2").ok)
        assertFalse(JsonFormatter.format("]").ok)
        assertFalse(JsonFormatter.format("/* open").ok)
        val bad = JsonFormatter.format("{\n\n\"a\": \"x\ny\"}")
        assertFalse(bad.ok)
        assertTrue(bad.problem!!.contains("line 3"))
        assertEquals("{\n\n\"a\": \"x\ny\"}", bad.text)
    }

    @Test fun emptyAndScalar() {
        assertEquals("", JsonFormatter.format("").text)
        assertEquals("42", JsonFormatter.format("42").text)
        assertEquals("[]", JsonFormatter.format(" [ ] ").text)
    }

    @Test fun deepNestingIsBounded() {
        val deep = "[".repeat(2000) + "]".repeat(2000)
        assertFalse(JsonFormatter.format(deep).ok)
        val fine = "[".repeat(100) + "]".repeat(100)
        assertTrue(JsonFormatter.format(fine).ok)
    }

    @Test fun largeInputIsFast() {
        val big = (1..200_000).joinToString(",", "[", "]") { "{\"id\":$it,\"name\":\"n$it\"}" }
        val t0 = System.nanoTime()
        val r = JsonFormatter.format(big)
        assertTrue(r.ok)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000)
    }
}
