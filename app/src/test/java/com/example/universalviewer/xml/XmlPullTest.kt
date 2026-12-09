package com.example.universalviewer.xml

import org.junit.Assert.*
import org.junit.Test

class XmlPullTest {
    private fun events(xml: String): List<String> {
        val p = XmlPull.fromString(xml)
        val out = ArrayList<String>()
        while (true) {
            when (p.next()) {
                XmlPull.Event.START -> out.add("<${p.name}" + (0 until p.attributeCount).joinToString("") { " ${p.attributeName(it)}=${p.attributeValue(it)}" } + ">")
                XmlPull.Event.END -> out.add("</${p.name}>")
                XmlPull.Event.TEXT -> out.add("T:${p.text}")
                XmlPull.Event.EOF -> return out
            }
        }
    }

    @Test fun basicStructure() {
        assertEquals(
            listOf("<a x=1 y=two>", "<b>", "T:hi", "</b>", "<c z=3>", "</c>", "</a>"),
            events("<?xml version=\"1.0\"?><a x=\"1\" y='two'><b>hi</b><c z=\"3\"/></a>")
        )
    }

    @Test fun entitiesAndCdata() {
        assertEquals(listOf("<t>", "T:a<b>&\"' A€ raw<>&", "</t>"), events("<t>a&lt;b&gt;&amp;&quot;&apos; &#65;&#x20AC;<![CDATA[ raw<>&]]></t>"))
    }

    @Test fun commentsDoctypeAndProcessingInstructions() {
        val xml = "<?xml version=\"1.0\"?><!DOCTYPE html [<!ENTITY x \"boom\">]><!-- c --><r><!-- inner --><k>v</k></r>"
        assertEquals(listOf("<r>", "<k>", "T:v", "</k>", "</r>"), events(xml))
    }

    @Test fun entitiesFromDoctypeAreNotExpanded() {
        val xml = "<!DOCTYPE r [<!ENTITY x \"boom\">]><r>&x;</r>"
        assertEquals(listOf("<r>", "T:&x;", "</r>"), events(xml))
    }

    @Test fun localNameAndAttrLocal() {
        val p = XmlPull.fromString("<w:p w:val=\"7\" xml:space=\"preserve\"><w:t>x</w:t></w:p>")
        assertEquals(XmlPull.Event.START, p.next())
        assertEquals("p", p.localName)
        assertEquals("7", p.attrLocal("val"))
        assertEquals("preserve", p.attrLocal("space"))
        assertNull(p.attrLocal("al"))
    }

    @Test fun skipAndReadText() {
        val p = XmlPull.fromString("<r><skip><deep>1</deep>2</skip><k>he<b>ll</b>o</k></r>")
        p.next() // r
        p.next() // skip
        p.skipElement()
        p.next()
        assertEquals("k", p.name)
        assertEquals("hello", p.readElementText())
        assertEquals(XmlPull.Event.END, p.next())
        assertEquals("r", p.name)
    }

    @Test fun whitespaceTextIsKept() {
        assertEquals(listOf("<t xml:space=preserve>", "T:  ", "</t>"), events("<t xml:space=\"preserve\">  </t>"))
    }

    @Test fun utf16Detected() {
        val bytes = "<a>é</a>".toByteArray(Charsets.UTF_16LE).let { byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + it }
        val p = XmlPull.fromBytes(bytes)
        assertEquals(XmlPull.Event.START, p.next())
        assertEquals(XmlPull.Event.TEXT, p.next())
        assertEquals("é", p.text)
    }

    @Test fun malformedDoesNotLoopForever() {
        val p = XmlPull.fromString("<a><b attr=\"unterminated")
        var guard = 0
        try {
            while (p.next() != XmlPull.Event.EOF && guard++ < 100) { }
        } catch (_: XmlParseException) { }
        assertTrue(guard < 100)
    }
}
