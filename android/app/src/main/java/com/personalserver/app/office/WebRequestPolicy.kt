package com.personalserver.app.office

/**
 * Which requests the locked-down document WebView answers with an empty 403.
 *
 * The page itself is loaded from a string (`loadDataWithBaseURL`), and recent WebView versions pass that load, and the `data:` images
 * inside it, through `shouldInterceptRequest` like any other request. Answering those with 403 turns the whole document into
 * Chrome's "The webpage at data:text/html… could not be loaded because: net::ERR_HTTP_RESPONSE_CODE_FAILURE" page. So the page and
 * inline data are never blocked here; everything else is (network loads are additionally switched off in the WebView settings).
 * Android-free so it is unit tested.
 */
object WebRequestPolicy {
    private val inline = setOf("data", "about")

    /** True when the request must be refused. */
    fun blocks(scheme: String?, isMainFrame: Boolean): Boolean {
        if (isMainFrame) return false
        return scheme?.lowercase() !in inline
    }
}
