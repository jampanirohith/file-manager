package com.personalserver.app.office

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression for "The webpage at data:text/html… could not be loaded because: net::ERR_HTTP_RESPONSE_CODE_FAILURE": the document
 * page and its inline images must never be answered with the 403 that keeps the web view offline.
 */
class WebRequestPolicyTest {
    @Test fun thePageItselfIsNeverBlocked() {
        assertFalse(WebRequestPolicy.blocks("data", isMainFrame = true))
        assertFalse(WebRequestPolicy.blocks("https", isMainFrame = true))
        assertFalse(WebRequestPolicy.blocks(null, isMainFrame = true))
    }

    @Test fun inlineDataIsNeverBlocked() {
        assertFalse(WebRequestPolicy.blocks("data", isMainFrame = false))
        assertFalse(WebRequestPolicy.blocks("DATA", isMainFrame = false))
        assertFalse(WebRequestPolicy.blocks("about", isMainFrame = false))
    }

    @Test fun everythingElseStaysOffline() {
        for (scheme in listOf("http", "https", "file", "content", "ftp", "blob", "javascript", null)) {
            assertTrue("sub-resource $scheme must be refused", WebRequestPolicy.blocks(scheme, isMainFrame = false))
        }
    }
}
