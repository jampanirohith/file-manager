package com.example.universalviewer.office

import com.example.universalviewer.office.OfficeDiagnostics.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeDiagnosticsTest {
    private var now = 0L
    private fun diag() = OfficeDiagnostics { now }

    @Test fun eachStageIsTimedSeparately() {
        val d = diag()
        d.begin(Stage.OPEN_SOURCE); now += 5_000_000
        d.begin(Stage.ZIP_DIRECTORY); now += 2_000_000
        d.begin(Stage.HTML); now += 40_000_000
        d.end()
        assertEquals(5L, d.millisOf(Stage.OPEN_SOURCE))
        assertEquals(2L, d.millisOf(Stage.ZIP_DIRECTORY))
        assertEquals(40L, d.millisOf(Stage.HTML))
        assertNull(d.failedStage)
        assertEquals("open-source=5ms zip-directory=2ms html=40ms", d.summary())
    }

    @Test fun anExceptionLeavesTheFailingStageSet() {
        val d = diag()
        try { d.measure(Stage.MODEL) { throw IllegalStateException("boom") } } catch (_: IllegalStateException) { }
        assertEquals(Stage.MODEL, d.failedStage)
        assertTrue(d.summary().contains("[in package-and-model]"))
    }

    @Test fun summaryNeverContainsAnythingButStagesAndNumbers() {
        val d = diag()
        d.measure(Stage.WEBVIEW) { now += 1_000_000 }
        assertTrue(d.summary().matches(Regex("[a-z\\-]+=\\d+ms( [a-z\\-]+=\\d+ms)*")))
    }

    @Test fun measuringTheSameStageTwiceAccumulates() {
        val d = diag()
        d.measure(Stage.HTML) { now += 3_000_000 }
        d.measure(Stage.HTML) { now += 4_000_000 }
        assertEquals(7L, d.millisOf(Stage.HTML))
    }
}
