package com.example.universalviewer

import com.example.universalviewer.util.SleepTimer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerTest {
    @Test fun startsOff() {
        val t = SleepTimer()
        assertEquals(SleepTimer.Mode.OFF, t.mode)
        assertEquals(-1L, t.remainingMs(0))
        assertFalse(t.due(1_000_000))
        assertEquals("Off", t.describe(0))
    }

    @Test fun timedCountsDownAndFires() {
        val t = SleepTimer()
        t.startTimed(15, now = 1_000)
        assertEquals(15 * 60_000L, t.remainingMs(1_000))
        assertEquals(14 * 60_000L, t.remainingMs(1_000 + 60_000))
        assertFalse(t.due(1_000 + 15 * 60_000L - 1))
        assertTrue(t.due(1_000 + 15 * 60_000L))
        assertEquals(0L, t.remainingMs(1_000 + 99 * 60_000L))
    }

    @Test fun restartReplacesAndCancelClears() {
        val t = SleepTimer()
        t.startTimed(15, 0)
        t.startTimed(30, 0)
        assertEquals(30 * 60_000L, t.remainingMs(0))
        t.cancel()
        assertEquals(SleepTimer.Mode.OFF, t.mode)
        assertEquals(-1L, t.remainingMs(0))
    }

    @Test fun endOfTrackHasNoClock() {
        val t = SleepTimer()
        t.startEndOfTrack()
        assertEquals(SleepTimer.Mode.END_OF_TRACK, t.mode)
        assertFalse(t.due(Long.MAX_VALUE))
        assertEquals(-1L, t.remainingMs(5))
    }

    @Test fun minutesAreClamped() {
        val t = SleepTimer()
        t.startTimed(0, 0)
        assertEquals(60_000L, t.remainingMs(0))
        t.startTimed(100_000, 0)
        assertEquals(SleepTimer.MAX_MINUTES * 60_000L, t.remainingMs(0))
    }

    @Test fun fadeOnlyInTheLastSeconds() {
        val t = SleepTimer()
        t.startTimed(1, 0)
        assertEquals(1f, t.fadeVolume(0), 0f)
        assertEquals(1f, t.fadeVolume(60_000 - SleepTimer.FADE_MS), 0f)
        assertEquals(0.5f, t.fadeVolume(60_000 - SleepTimer.FADE_MS / 2), 0.01f)
        assertEquals(0f, t.fadeVolume(60_000), 0f)
        t.cancel()
        assertEquals(1f, t.fadeVolume(59_000), 0f)
    }

    @Test fun descriptions() {
        val t = SleepTimer()
        t.startTimed(90, 0)
        assertEquals("1 h 30 min left", t.describe(0))
        t.startTimed(15, 0)
        assertEquals("15 min left", t.describe(0))
        assertEquals("1 min left", t.describe(15 * 60_000L - 60_000))
        assertEquals("30 s left", t.describe(15 * 60_000L - 30_000))
        assertEquals("20 s left", t.describe(15 * 60_000L - 20_000))
        t.startEndOfTrack()
        assertEquals("At the end of this track", t.describe(0))
    }
}
