package com.example.universalviewer.office

/**
 * Stage-by-stage timing and failure position for opening one document. It records *where* an open spent its time and, if it
 * failed, *which stage* it was in, so a report can say "failed while parsing" or "slow at HTML generation" instead of "won't
 * open". It holds durations and stage names only: never file names, paths, URIs or content. Android-free so it is unit tested.
 */
class OfficeDiagnostics(private val clock: () -> Long = System::nanoTime) {

    enum class Stage(val label: String) {
        /** Permission / URI open, and staging a copy when the provider only offers a pipe. */
        OPEN_SOURCE("open-source"),
        /** Reading the ZIP central directory. */
        ZIP_DIRECTORY("zip-directory"),
        /** Recognising the package family and building the document model (parts are read and parsed as needed). */
        MODEL("package-and-model"),
        /** Parsing the page's XML and writing its HTML. */
        HTML("html"),
        /** Handing the HTML to the WebView until it reports the page finished. */
        WEBVIEW("webview-first-paint")
    }

    private val millis = LinkedHashMap<Stage, Long>()
    private var running: Stage? = null
    private var startedAt = 0L

    /** The stage that was running and never finished: where an exception came from. */
    val failedStage: Stage? get() = running

    fun begin(stage: Stage) {
        end()
        running = stage
        startedAt = clock()
    }

    /** Finishes the running stage (a no-op when none is). */
    fun end() {
        val s = running ?: return
        millis[s] = (millis[s] ?: 0L) + (clock() - startedAt) / 1_000_000L
        running = null
    }

    inline fun <T> measure(stage: Stage, block: () -> T): T {
        begin(stage)
        val result = block()
        end()
        return result
    }

    fun millisOf(stage: Stage): Long? = millis[stage]

    /** "open-source=4ms zip-directory=1ms ..."; a stage that is still running at the time of the call is reported as such. */
    fun summary(): String {
        val parts = millis.entries.joinToString(" ") { "${it.key.label}=${it.value}ms" }
        val live = running?.let { " [in ${it.label}]" }.orEmpty()
        return (parts + live).trim()
    }
}
