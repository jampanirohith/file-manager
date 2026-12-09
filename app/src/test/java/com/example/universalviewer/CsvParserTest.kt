package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvParserTest {
    @Test fun quotedFieldsWithDelimitersQuotesAndNewlines() {
        val rows = CsvParser.parse("a,\"b,1\",\"say \"\"hi\"\"\"\n\"line1\nline2\",x,y\r\n")
        assertEquals(listOf(listOf("a", "b,1", "say \"hi\""), listOf("line1\nline2", "x", "y")), rows)
    }

    @Test fun blankLinesAndTrailingDelimiter() {
        assertEquals(listOf(listOf("a", "b"), listOf("c", "")), CsvParser.parse("a,b\n\nc,\n"))
        assertEquals(emptyList<List<String>>(), CsvParser.parse(""))
    }

    @Test fun bomIsIgnored() {
        assertEquals(listOf(listOf("id", "name")), CsvParser.parse("﻿id,name"))
    }

    @Test fun lastRowWithoutNewline() {
        assertEquals(listOf(listOf("1", "2"), listOf("3", "4")), CsvParser.parse("1,2\n3,4"))
    }

    @Test fun rowLimit() {
        val text = (1..50).joinToString("\n") { "$it,x" }
        assertEquals(10, CsvParser.parse(text, ',', maxRows = 10).size)
    }

    @Test fun delimiterDetection() {
        assertEquals(';', CsvParser.detectDelimiter("a;b;c\n1;2;3\n4;5;6", "csv"))
        assertEquals('\t', CsvParser.detectDelimiter("a,b\n1,2", "tsv"))
        assertEquals('\t', CsvParser.detectDelimiter("a\tb\tc\n1\t2\t3", "csv"))
        assertEquals(',', CsvParser.detectDelimiter("name,city\n\"Doe, J\",Oslo\nRoe,Rome", "csv"))
        assertEquals(',', CsvParser.detectDelimiter("", "csv"))
    }

    @Test fun headerInference() {
        assertTrue(CsvParser.looksLikeHeader(CsvParser.parse("name,age\nAnn,30\nBob,25")))
        assertFalse(CsvParser.looksLikeHeader(CsvParser.parse("1,2\n3,4")))
        assertFalse(CsvParser.looksLikeHeader(CsvParser.parse("a,a\nb,c")))
        assertFalse(CsvParser.looksLikeHeader(CsvParser.parse("only,one,row")))
    }

    @Test fun raggedRowsAreCounted() {
        assertEquals(0, CsvParser.raggedRows(CsvParser.parse("a,b\n1,2\n3,4")))
        assertEquals(1, CsvParser.raggedRows(CsvParser.parse("a,b\n1,2,3\n3,4")))
        assertEquals(0, CsvParser.raggedRows(emptyList()))
    }
}
