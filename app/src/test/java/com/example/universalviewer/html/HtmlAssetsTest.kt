package com.example.universalviewer.html

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlAssetsTest {

    @Test fun plainAndNestedPaths() {
        assertEquals(listOf("css", "app.css"), HtmlAssets.segments("/css/app.css"))
        assertEquals(listOf("a b", "c.png"), HtmlAssets.segments("/a%20b/c.png"))
        assertEquals(listOf("index.html"), HtmlAssets.segments("/"))
        assertEquals(listOf("index.html"), HtmlAssets.segments(""))
        assertEquals(listOf("sub", "index.html"), HtmlAssets.segments("/sub/"))
        assertEquals(listOf("a", "b.js"), HtmlAssets.segments("//a//b.js"))
    }

    @Test fun unicodeNamesDecodeAsUtf8() {
        assertEquals(listOf("café", "ü.css"), HtmlAssets.segments("/caf%C3%A9/%C3%BC.css"))
        assertEquals(listOf("日本語.png"), HtmlAssets.segments("/%E6%97%A5%E6%9C%AC%E8%AA%9E.png"))
    }

    @Test fun traversalIsRefusedInEveryEncoding() {
        for (p in listOf("/../secret", "/a/../../b", "/a/./b", "/%2e%2e/x", "/%2E%2E/x", "/a/%2e%2e/%2e%2e/x", "/.", "/..", "/a/..")) {
            assertNull("should refuse $p", HtmlAssets.segments(p))
        }
    }

    @Test fun separatorsAndControlCharactersInsideANameAreRefused() {
        assertNull(HtmlAssets.segments("/a%2Fb"))
        assertNull(HtmlAssets.segments("/a%5Cb"))
        assertNull(HtmlAssets.segments("/a\\b"))
        assertNull(HtmlAssets.segments("/a%00b"))
        assertNull(HtmlAssets.segments("/a%0Ab"))
        assertNull(HtmlAssets.segments("/a%7Fb"))
    }

    @Test fun malformedEscapesAreRefused() {
        assertNull(HtmlAssets.segments("/a%"))
        assertNull(HtmlAssets.segments("/a%2"))
        assertNull(HtmlAssets.segments("/a%zz"))
        assertNull(HtmlAssets.segments("/%C3"))      // truncated UTF-8
        assertNull(HtmlAssets.segments("/%FF%FE"))   // invalid UTF-8
    }

    @Test fun doubleEncodedDotsStayLiteralNames() {
        // %252e decodes once to "%2e": a harmless literal file name, not a traversal
        assertEquals(listOf("%2e%2e", "x"), HtmlAssets.segments("/%252e%252e/x"))
    }

    @Test fun lengthLimits() {
        assertNotNull(HtmlAssets.segments("/" + "a".repeat(255)))
        assertNull(HtmlAssets.segments("/" + "a".repeat(256)))
        assertNotNull(HtmlAssets.segments("/" + (1..64).joinToString("/") { "d$it" }.dropLast(0)))
        assertNull(HtmlAssets.segments("/" + (1..65).joinToString("/") { "d$it" }))
    }

    @Test fun relativeSegmentsFromExternalStorageIds() {
        assertEquals(listOf("index.html"), HtmlAssets.relativeSegments("primary:Documents/site", "primary:Documents/site/index.html"))
        assertEquals(listOf("sub", "page.html"), HtmlAssets.relativeSegments("primary:Documents/site", "primary:Documents/site/sub/page.html"))
        assertEquals(listOf("Documents", "site", "i.html"), HtmlAssets.relativeSegments("primary:", "primary:Documents/site/i.html"))
        assertNull(HtmlAssets.relativeSegments("primary:Documents/site", "primary:Documents/other/index.html"))
        assertNull(HtmlAssets.relativeSegments("primary:Documents/site", "primary:Documents/sitemap/index.html")) // prefix, not parent
        assertNull(HtmlAssets.relativeSegments("primary:Documents/site", "1234-5678:Documents/site/index.html"))
        assertNull(HtmlAssets.relativeSegments("primary:Documents/site", "primary:Documents/site")) // the folder itself
    }

    @Test fun relativeSegmentsForOtherIdSchemes() {
        assertEquals(listOf("a", "b.html"), HtmlAssets.relativeSegments("tree42", "tree42/a/b.html"))
        assertNull(HtmlAssets.relativeSegments("tree42", "tree420/a.html"))
        assertNull(HtmlAssets.relativeSegments("tree42", "opaque-id-17"))
    }

    @Test fun mimeTypes() {
        assertEquals("text/css", HtmlAssets.mimeFor("a.CSS"))
        assertEquals("text/javascript", HtmlAssets.mimeFor("app.min.js"))
        assertEquals("image/svg+xml", HtmlAssets.mimeFor("logo.svg"))
        assertEquals("font/woff2", HtmlAssets.mimeFor("f.woff2"))
        assertEquals("application/octet-stream", HtmlAssets.mimeFor("noext"))
        assertEquals("application/octet-stream", HtmlAssets.mimeFor("archive.tar.gz"))
        assertTrue(HtmlAssets.isText("text/css"))
        assertTrue(HtmlAssets.isText("image/svg+xml"))
        assertTrue(!HtmlAssets.isText("image/png"))
    }

    @Test fun budgetCountsEachFileOnceAndEnforcesLimits() {
        val b = AssetBudget(maxFileBytes = 100, maxTotalBytes = 250, maxFiles = 3)
        assertNull(b.admit("/a", 100))
        assertNull(b.admit("/a", 100))          // same file again: free
        assertEquals(100, b.totalBytes)
        assertNotNull(b.admit("/big", 101))      // over the per-file cap
        assertNull(b.admit("/b", 100))
        assertNotNull(b.admit("/c", 100))        // would reach 300 > 250
        assertNull(b.admit("/c", 50))
        assertNotNull(b.admit("/d", 1))          // fourth distinct file > maxFiles
        assertEquals(3, b.fileCount)
        assertEquals(250, b.totalBytes)
    }
}
