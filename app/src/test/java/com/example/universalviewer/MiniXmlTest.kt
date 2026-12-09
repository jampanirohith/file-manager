package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniXmlTest {

    private fun tokens(xml: String): List<String> {
        val out = ArrayList<String>()
        MiniXml.parse(xml) { t ->
            out += when (t) {
                is MiniXml.Token.Start -> "<${t.name}${t.attrs.entries.joinToString("") { " ${it.key}=${it.value}" }}${if (t.selfClosing) "/" else ""}>"
                is MiniXml.Token.End -> "</${t.name}>"
                is MiniXml.Token.Text -> "'${t.text}'"
            }
        }
        return out
    }

    @Test fun elementsAttributesAndText() {
        assertEquals(listOf("<a x=1 y=two>", "'hi'", "</a>"), tokens("<a x=\"1\" y='two'>hi</a>"))
    }

    @Test fun selfClosingProducesStartAndEnd() {
        assertEquals(listOf("<br/>", "</br>"), tokens("<br/>"))
        assertEquals(listOf("<w:tab w:val=x/>", "</w:tab>"), tokens("<w:tab w:val=\"x\" />"))
    }

    @Test fun predefinedAndNumericEntities() {
        assertEquals(listOf("<t>", "'a & b < c > \" ' é 😀'", "</t>"), tokens("<t>a &amp; b &lt; c &gt; &quot; &apos; &#233; &#x1F600;</t>"))
    }

    @Test fun invalidReferencesStayLiteral() {
        assertEquals("a &bogus; b &#0; &#xD800;", MiniXml.decode("a &bogus; b &#0; &#xD800;"))
        assertEquals("fish & chips", MiniXml.decode("fish & chips"))
    }

    @Test fun commentsProcessingInstructionsAndCdata() {
        val xml = "<?xml version=\"1.0\"?><!-- note --><a><![CDATA[1 < 2 & 3]]></a>"
        assertEquals(listOf("<a>", "'1 < 2 & 3'", "</a>"), tokens(xml))
    }

    @Test fun doctypeEntitiesAreNeverExpanded() {
        val xml = "<!DOCTYPE lolz [<!ENTITY lol \"lol\"><!ENTITY lol2 \"&lol;&lol;\">]><a>&lol2;</a>"
        // The unknown entity stays literal text; nothing is expanded.
        assertEquals(listOf("<a>", "'&lol2;'", "</a>"), tokens(xml))
    }

    @Test fun attributeValueMayContainGreaterThan() {
        assertEquals(listOf("<a v=1>2>", "</a>"), tokens("<a v=\"1>2\"></a>"))
    }

    @Test fun bomAndTruncatedInputDoNotThrow() {
        assertTrue(tokens("﻿<a/>").isNotEmpty())
        tokens("<a><b attr=\"unterminated")
        tokens("<a><!-- never closed")
        tokens("<")
        assertFalse(tokens("plain text only").isEmpty())
    }
}
