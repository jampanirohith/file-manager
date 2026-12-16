package com.example.universalviewer.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoLogicTest {

    @Test fun timeAndSpeedAndDelayFormatting() {
        assertEquals("0:00", VideoLogic.formatTime(0))
        assertEquals("1:05", VideoLogic.formatTime(65_900))
        assertEquals("1:01:01", VideoLogic.formatTime(3_661_000))
        assertEquals("0:00", VideoLogic.formatTime(-500))
        assertEquals("1×", VideoLogic.formatSpeed(1f))
        assertEquals("1.25×", VideoLogic.formatSpeed(1.25f))
        assertEquals("0.5×", VideoLogic.formatSpeed(0.5f))
        assertEquals("1.75×", VideoLogic.formatSpeed(1.75f))
        assertEquals("0 s", VideoLogic.formatDelay(0))
        assertEquals("+0.5 s", VideoLogic.formatDelay(500))
        assertEquals("−1.2 s", VideoLogic.formatDelay(-1200))
        assertEquals(30_000, VideoLogic.clampDelay(99_000))
        assertEquals(-30_000, VideoLogic.clampDelay(-99_000))
    }

    @Test fun seekTargetsStayInRange() {
        assertEquals(0, VideoLogic.clampPosition(-5000, 100_000))
        assertEquals(100_000, VideoLogic.clampPosition(250_000, 100_000))
        assertEquals(42_000, VideoLogic.clampPosition(42_000, 100_000))
        assertEquals(250_000, VideoLogic.clampPosition(250_000, 0))   // unknown duration: only never negative
        assertEquals(0, VideoLogic.clampPosition(-1, -1))
    }

    @Test fun resumePointRules() {
        assertEquals(0, VideoLogic.resumePointToStore(1_000, 600_000, false))      // barely started
        assertEquals(120_000, VideoLogic.resumePointToStore(120_000, 600_000, false))
        assertEquals(0, VideoLogic.resumePointToStore(595_000, 600_000, false))     // credits: restart next time
        assertEquals(0, VideoLogic.resumePointToStore(590_000, 600_000, true))      // finished
        assertEquals(30_000, VideoLogic.resumePointToStore(30_000, 0, false))       // unknown duration
    }

    @Test fun repeatedDoubleTapsAccumulateOnTheSameSide() {
        val a = VideoLogic.SeekAccumulator(900)
        assertEquals(10_000, a.tap(+1, 1000, 10_000))
        assertEquals(20_000, a.tap(+1, 1500, 10_000))
        assertEquals(30_000, a.tap(+1, 2200, 10_000))
        // the other side starts fresh
        assertEquals(-10_000, a.tap(-1, 2500, 10_000))
        assertEquals(-20_000, a.tap(-1, 3000, 10_000))
        // a pause longer than the window starts over
        assertEquals(-10_000, a.tap(-1, 5000, 10_000))
        a.reset()
        assertEquals(10_000, a.tap(+1, 5100, 10_000))
    }

    @Test fun subtitleMatchingPrefersExactNameThenTaggedNames() {
        val files = listOf("Movie.mkv", "Movie.srt", "Movie.en.srt", "Movie.pt-BR.srt", "Movie 2.srt", "Movie2.srt", "Other.srt", "notes.txt", "MOVIE.ASS")
        val m = VideoLogic.matchSubtitles("Movie.mkv", files)
        val names = m.map { it.name }
        assertTrue(names.first() in setOf("Movie.srt", "MOVIE.ASS"))
        assertTrue(names.containsAll(listOf("Movie.srt", "MOVIE.ASS", "Movie.en.srt", "Movie.pt-BR.srt")))
        assertTrue("unrelated files must not match", names.none { it == "Other.srt" || it == "notes.txt" || it == "Movie2.srt" || it == "Movie 2.srt" })
        // exact names outrank tagged ones
        val firstTagged = names.indexOfFirst { it.contains(".en.") || it.contains("pt-BR") }
        assertTrue(names.indexOf("Movie.srt") < firstTagged && names.indexOf("MOVIE.ASS") < firstTagged)
        assertEquals("en", m.first { it.name == "Movie.en.srt" }.label)
    }

    @Test fun longTailsAreNotLanguageTags() {
        val m = VideoLogic.matchSubtitles("a.mp4", listOf("a.this is a completely different long tail name.srt"))
        assertTrue(m.isEmpty())
    }

    @Test fun pipRatioIsClampedToWhatAndroidAccepts() {
        assertEquals(17_778 to 10_000, VideoLogic.pipRatio(1920, 1080))
        val ultra = VideoLogic.pipRatio(5000, 1000)!!
        assertEquals(23_900, ultra.first)
        val tall = VideoLogic.pipRatio(500, 5000)!!
        assertTrue(tall.first in 4_180..4_190)
        assertNull(VideoLogic.pipRatio(0, 100))
        assertNotNull(VideoLogic.pipRatio(100, 100))
        // anamorphic: 720x576 with a 16:15 pixel aspect is wider than 720/576
        val ana = VideoLogic.pipRatio(720, 576, 16, 15)!!
        assertTrue(ana.first > 12_500)
    }
}

class VideoGestureAndAspectTest {
    private val slop = 48f

    @Test fun nothingHappensUntilTheFingerHasMovedPastTheSlop() {
        assertEquals(VideoLogic.DragAxis.UNDECIDED, VideoLogic.decideAxis(10f, 30f, slop))
        assertEquals(VideoLogic.DragAxis.UNDECIDED, VideoLogic.decideAxis(0f, 0f, slop))
    }

    @Test fun aVerticalSwipeWithASidewaysStartStaysVertical() {
        // The first noisy pixels lean sideways, but the gesture as a whole is vertical: it must never become a seek.
        assertEquals(VideoLogic.DragAxis.VERTICAL, VideoLogic.decideAxis(20f, 120f, slop))
        assertEquals(VideoLogic.DragAxis.VERTICAL, VideoLogic.decideAxis(-30f, -140f, slop))
    }

    @Test fun aSidewaysDragScrubs() {
        assertEquals(VideoLogic.DragAxis.HORIZONTAL, VideoLogic.decideAxis(150f, 40f, slop))
        assertEquals(VideoLogic.DragAxis.HORIZONTAL, VideoLogic.decideAxis(-200f, 10f, slop))
    }

    @Test fun aDiagonalWobbleDoesNothingUntilItBecomesClear() {
        assertEquals(VideoLogic.DragAxis.UNDECIDED, VideoLogic.decideAxis(100f, 95f, slop))
        assertEquals(VideoLogic.DragAxis.HORIZONTAL, VideoLogic.decideAxis(180f, 95f, slop))
    }

    @Test fun scrubSpanScalesWithDurationWithinLimits() {
        assertEquals(90_000L, VideoLogic.scrubSpanMs(0L))
        assertEquals(30_000L, VideoLogic.scrubSpanMs(60_000L))          // short clip: never crawls below 30 s per width
        assertEquals(180_000L, VideoLogic.scrubSpanMs(3L * 3600_000L))  // long film: capped at 3 min per width
        assertEquals(60_000L, VideoLogic.scrubSpanMs(300_000L))
    }

    @Test fun onlyFitAndFillAreOffered() {
        assertEquals(listOf(VideoLogic.AspectMode.FIT, VideoLogic.AspectMode.FILL_CROP), VideoLogic.AspectMode.values().toList())
    }

    @Test fun aSavedStretchOrFixedRatioFallsBackToFit() {
        // Older versions stored ordinals 2..5 for Stretch, 16:9, 4:3 and Original size.
        for (old in 2..5) assertEquals(VideoLogic.AspectMode.FIT, VideoLogic.AspectMode.of(old))
        assertEquals(VideoLogic.AspectMode.FIT, VideoLogic.AspectMode.of(-1))
        assertEquals(VideoLogic.AspectMode.FILL_CROP, VideoLogic.AspectMode.of(1))
    }
}
