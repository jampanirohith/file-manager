package com.personalserver.app.video

import com.personalserver.app.video.VideoLogic.AbLoop
import com.personalserver.app.video.VideoLogic.VolumeBoost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Press-and-hold 2x, volume up to 200% and A-B repeat. The gestures themselves need a screen; their rules do not. */
class VideoControlsTest {

    // ---- Hold for 2x -------------------------------------------------------------------------------------------------

    @Test fun holdingIsAtLeastTwiceNormalAndNeverSlowerThanTheChosenSpeed() {
        assertEquals(2f, VideoLogic.holdSpeed(1f), 0f)
        assertEquals(2f, VideoLogic.holdSpeed(0.5f), 0f)
        assertEquals(3f, VideoLogic.holdSpeed(3f), 0f)
        assertEquals(2f, VideoLogic.HOLD_SPEED, 0f)
    }

    // ---- Volume ------------------------------------------------------------------------------------------------------

    @Test fun uptoOneHundredPercentOnlyThePhonesVolumeMoves() {
        for (l in listOf(0f, 0.25f, 0.5f, 1f)) { val s = VolumeBoost.split(l); assertEquals(l, s.system, 1e-6f); assertEquals(100, s.percent) }
    }

    @Test fun aboveOneHundredThePhoneStaysAtMaximumAndThePlayerAmplifies() {
        val s = VolumeBoost.split(1.5f); assertEquals(1f, s.system, 0f); assertEquals(150, s.percent)
        assertEquals(200, VolumeBoost.split(2f).percent)
    }

    @Test fun outOfRangeLevelsAreClamped() {
        assertEquals(0f, VolumeBoost.split(-3f).system, 0f)
        assertEquals(200, VolumeBoost.split(9f).percent)
        assertEquals(200, VolumeBoost.percent(7f)); assertEquals(0, VolumeBoost.percent(-1f))
        assertEquals(2f, VolumeBoost.level(1f, 500), 0f)
    }

    @Test fun theLevelIsRecoveredFromWhatWasSet() {
        for (l in listOf(0f, 0.3f, 0.7f, 1f, 1.25f, 1.5f, 2f)) {
            val s = VolumeBoost.split(l)
            assertEquals("level $l", l, VolumeBoost.level(s.system, s.percent), 0.011f)
        }
        assertEquals("the phone's own volume was lowered with the buttons: the boost is over", 0.5f, VolumeBoost.level(0.5f, 150), 0f)
    }

    @Test fun draggingUpIsMonotonicAndStopsAtTwoHundredPercent() {
        var l = 0f; var last = -1f
        repeat(600) { l = VolumeBoost.drag(l, 0.01f); assertTrue(l >= last); last = l }
        assertEquals(2f, l, 0f)
        assertEquals(2f, VolumeBoost.drag(2f, 0.5f), 0f)
    }

    @Test fun draggingDownIsMonotonicAndStopsAtZero() {
        var l = 2f; var last = 3f
        repeat(600) { l = VolumeBoost.drag(l, -0.01f); assertTrue(l <= last); last = l }
        assertEquals(0f, l, 0f)
    }

    @Test fun aboveFullVolumeTheDragIsSlowerSoAFlickCannotReachTheTop() {
        val below = VolumeBoost.drag(0f, 0.1f) - 0f
        val above = VolumeBoost.drag(1f, 0.1f) - 1f
        assertTrue(above < below)
        assertTrue("one big flick from full volume does not reach 200%", VolumeBoost.drag(1f, 0.5f) < 2f)
    }

    @Test fun draggingThereAndBackReturnsToWhereItStarted() {
        for (start in listOf(0.2f, 0.9f, 1f, 1.4f)) {
            val moved = VolumeBoost.drag(VolumeBoost.drag(start, 0.3f), -0.3f)
            assertEquals("from $start", start, moved, 0.001f)
        }
    }

    // ---- A-B repeat --------------------------------------------------------------------------------------------------

    @Test fun theLoopGoesFromOffToAToActive() {
        val l = AbLoop()
        assertEquals(AbLoop.State.OFF, l.state)
        l.setA(10_000); assertEquals(AbLoop.State.A_SET, l.state)
        assertTrue(l.setB(20_000)); assertEquals(AbLoop.State.ACTIVE, l.state)
        l.clear(); assertEquals(AbLoop.State.OFF, l.state)
    }

    @Test fun bMustComeAfterAAndNotRightAfterIt() {
        val l = AbLoop()
        assertFalse("no A yet", l.setB(5_000))
        l.setA(10_000)
        assertFalse(l.setB(9_000)); assertFalse(l.setB(10_000)); assertFalse(l.setB(10_499))
        assertEquals(AbLoop.State.A_SET, l.state)
        assertTrue(l.setB(10_500))
    }

    @Test fun markingANewAEndsARunningLoop() {
        val l = AbLoop(); l.setA(1_000); l.setB(5_000)
        l.setA(8_000)
        assertEquals(AbLoop.State.A_SET, l.state); assertEquals(-1L, l.b)
        assertEquals(-1L, l.jumpTarget(60_000, 0))
    }

    @Test fun reachingBJumpsBackToAOnlyOnceEvenIfThePlayerStillReportsAPositionPastB() {
        val l = AbLoop(); l.setA(1_000); l.setB(5_000)
        assertEquals(-1L, l.jumpTarget(4_900, 0))
        assertEquals(1_000L, l.jumpTarget(5_000, 100))
        assertEquals("still reporting a position past B straight after the jump", -1L, l.jumpTarget(5_050, 400))
        assertEquals("the next lap", 1_000L, l.jumpTarget(5_000, 100 + AbLoop.JUMP_COOLDOWN_MS))
    }

    @Test fun nothingJumpsWhileTheLoopIsOffOrHalfSet() {
        val l = AbLoop()
        assertEquals(-1L, l.jumpTarget(99_999, 0))
        l.setA(1_000); assertEquals(-1L, l.jumpTarget(99_999, 0))
    }

    @Test fun clearingForgetsTheCooldownSoANewLoopWorksAtOnce() {
        val l = AbLoop(); l.setA(0); l.setB(1_000); assertEquals(0L, l.jumpTarget(1_000, 10))
        l.clear(); l.setA(0); l.setB(1_000)
        assertEquals(0L, l.jumpTarget(1_000, 20))
    }

    @Test fun bCannotBeMarkedInTheLastFractionOfTheVideo() {
        val l = AbLoop()
        assertEquals(59_600L, l.latestB(60_000)); assertEquals(0L, l.latestB(100)); assertEquals(Long.MAX_VALUE, l.latestB(0))
    }

    @Test fun theSummaryReadsInPlainWords() {
        val l = AbLoop()
        assertEquals("Off", l.summary())
        l.setA(65_000); assertEquals("A at 1:05, now mark B", l.summary())
        l.setB(125_000); assertEquals("1:05 to 2:05", l.summary())
    }

    // ---- The screen --------------------------------------------------------------------------------------------------

    private val video = File(listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }, "src/main/java/com/personalserver/app/VideoViewerActivity.kt").readText()

    @Test fun theTopBarHasNoSubtitlesButtonAndSubtitlesLiveInTheSettingsSheet() {
        assertFalse("the subtitle icon is gone from the top bar", video.contains("ToolbarAction(\"Subtitles\""))
        assertFalse(video.contains("fun openSubtitles"))
        assertTrue(video.contains("\"Subtitles\""))
    }

    @Test fun theHoldSpeedIsAlwaysRestoredWhenTheFingerLeavesOrTheScreenStops() {
        assertTrue(video.contains("beginHoldSpeed()")); assertTrue(video.contains("endHoldSpeed()"))
        assertTrue(Regex("""ACTION_UP\s*\|\|\s*event\.actionMasked == MotionEvent\.ACTION_CANCEL\)\s*\{\s*endHoldSpeed\(\)""").containsMatchIn(video))
        assertTrue("restored when the screen stops", video.substringAfter("override fun onStop").take(600).contains("endHoldSpeed()"))
    }

    @Test fun theEnginesVolumeIsCappedAtTwoHundredPercent() {
        val engine = File(listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }, "src/main/java/com/personalserver/app/video/VlcEngine.kt").readText()
        assertTrue(engine.contains("fun setVolumePercent"))
        assertTrue(engine.substringAfter("fun setVolumePercent").take(300).contains("coerceIn(0, 200)") || engine.contains("coerceIn(0, VideoLogic.VolumeBoost.MAX_PERCENT)"))
    }
}
