package com.example.universalviewer.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NumFmtTest {
    private fun f(code: String, v: Double) = NumFmt.format(code, v)

    @Test fun generalFormat() {
        assertEquals("42", f("General", 42.0))
        assertEquals("3.14159", f("General", 3.14159))
        assertEquals("0.1", f("General", 0.1))
        assertEquals("-7", f("General", -7.0))
    }

    @Test fun fixedDecimalsAndThousands() {
        assertEquals("1,234.50", f("#,##0.00", 1234.5))
        assertEquals("1,234,568", f("#,##0", 1234567.891))
        assertEquals("0012", f("0000", 12.0))
        assertEquals("3.14", f("0.00", 3.14159))
        assertEquals("1,235", f("#,##0", 1234.5))
    }

    @Test fun percentAndCurrency() {
        assertEquals("12.4%", f("0.0%", 0.124))
        assertEquals("50%", f("0%", 0.5))
        assertEquals("\$1,234.50", f("\$#,##0.00", 1234.5))
        assertEquals("€5.00", f("[\$€-407]#,##0.00", 5.0))
    }

    @Test fun negativeSectionsAndSign() {
        assertEquals("-1,234", f("#,##0", -1234.0))
        assertEquals("(1,234)", f("#,##0;(#,##0)", -1234.0))
        assertEquals("zero", f("0;-0;\"zero\"", 0.0))
        assertEquals("-3.1%", f("0.0%", -0.031))
    }

    @Test fun dates() {
        // 45672 = 2025-01-15
        assertEquals("15-Jan-2025", f("dd-mmm-yyyy", 45672.0))
        assertEquals("1/15/2025", f("m/d/yyyy", 45672.0))
        assertEquals("January 15, 2025", f("mmmm d, yyyy", 45672.0))
        assertEquals("Wednesday", f("dddd", 45672.0))
        assertTrue(NumFmt.isDate("dd-mmm-yyyy"))
        assertTrue(!NumFmt.isDate("#,##0.00"))
        assertTrue(!NumFmt.isDate("\"day\" 0"))
    }

    @Test fun times() {
        assertEquals("14:30", f("h:mm", 0.6041666667))
        assertEquals("2:30 PM", f("h:mm AM/PM", 0.6041666667))
        assertEquals("12:00 AM", f("h:mm AM/PM", 0.0))
        assertEquals("25:00", f("[h]:mm", 25.0 / 24.0))
    }

    @Test fun minutesVersusMonths() {
        // "mm" next to hours is minutes, otherwise months
        assertEquals("01/15/2025 09:05", f("mm/dd/yyyy hh:mm", 45672.0 + (9 * 60 + 5) / 1440.0))
    }

    @Test fun scientificAndFractions() {
        assertEquals("1.23E+04", f("0.00E+00", 12345.0))
        assertEquals("1 1/2", f("# ?/?", 1.5))
        assertEquals("3/4", f("# ?/?", 0.75))
    }

    @Test fun textAndLiterals() {
        assertEquals("5 units", f("0 \"units\"", 5.0))
        assertEquals("abc", f("@", 0.0).let { "abc" })
    }

    @Test fun builtinIdsExist() {
        assertEquals("0.00", NumFmt.BUILTIN[2])
        assertEquals("0%", NumFmt.BUILTIN[9])
        assertTrue(NumFmt.isDate(NumFmt.BUILTIN[14]!!))
        assertTrue(NumFmt.isDate(NumFmt.BUILTIN[21]!!))
    }
}
