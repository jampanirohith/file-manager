package com.personalserver.app.video

import com.personalserver.app.video.VideoLogic.AfterEnd
import com.personalserver.app.video.VideoLogic.AspectMode
import com.personalserver.app.video.VideoLogic.LoopMode
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoLoopTest {

    @Test fun theRepeatButtonGoesOffAllOneOffForAQueue() {
        var m = LoopMode.OFF
        val seen = ArrayList<LoopMode>()
        repeat(4) { m = LoopMode.next(m, 5); seen += m }
        assertEquals(listOf(LoopMode.ALL, LoopMode.ONE, LoopMode.OFF, LoopMode.ALL), seen)
    }

    @Test fun aLoneVideoOnlyHasOffAndThisVideo() {
        assertEquals(LoopMode.ONE, LoopMode.next(LoopMode.OFF, 1))
        assertEquals(LoopMode.OFF, LoopMode.next(LoopMode.ONE, 1))
        // a value saved when a queue existed reads back as "this video" for a single one
        assertEquals(LoopMode.ONE, LoopMode.next(LoopMode.ALL, 1).let { LoopMode.effective(LoopMode.ALL, 1) })
        assertEquals(LoopMode.ALL, LoopMode.effective(LoopMode.ALL, 3))
    }

    @Test fun savedValuesReadBackSafely() {
        assertEquals(LoopMode.OFF, LoopMode.of(0))
        assertEquals(LoopMode.ALL, LoopMode.of(1))
        assertEquals(LoopMode.ONE, LoopMode.of(2))
        assertEquals(LoopMode.OFF, LoopMode.of(99))
        assertEquals(LoopMode.OFF, LoopMode.of(-1))
    }

    @Test fun withRepeatOffTheQueueEndsAtTheLastVideo() {
        assertEquals(AfterEnd.NEXT, VideoLogic.afterEnd(LoopMode.OFF, 0, 3))
        assertEquals(AfterEnd.NEXT, VideoLogic.afterEnd(LoopMode.OFF, 1, 3))
        assertEquals(AfterEnd.STOP, VideoLogic.afterEnd(LoopMode.OFF, 2, 3))
        assertEquals(AfterEnd.STOP, VideoLogic.afterEnd(LoopMode.OFF, 0, 1))
    }

    @Test fun repeatOneRestartsWhereverItIs() {
        for (i in 0..2) assertEquals(AfterEnd.RESTART, VideoLogic.afterEnd(LoopMode.ONE, i, 3))
        assertEquals(AfterEnd.RESTART, VideoLogic.afterEnd(LoopMode.ONE, 0, 1))
    }

    @Test fun repeatAllGoesRoundTheQueue() {
        assertEquals(AfterEnd.NEXT, VideoLogic.afterEnd(LoopMode.ALL, 0, 3))
        assertEquals(AfterEnd.FIRST, VideoLogic.afterEnd(LoopMode.ALL, 2, 3))
        // "all" of a single video is that video
        assertEquals(AfterEnd.RESTART, VideoLogic.afterEnd(LoopMode.ALL, 0, 1))
    }

    @Test fun fitAndFillTakeTurns() {
        assertEquals(AspectMode.FILL_CROP, VideoLogic.nextAspect(AspectMode.FIT))
        assertEquals(AspectMode.FIT, VideoLogic.nextAspect(AspectMode.FILL_CROP))
    }

    @Test fun theRotateButtonCyclesAutoLandscapePortrait() {
        assertEquals(1, VideoLogic.nextOrientation(0))
        assertEquals(2, VideoLogic.nextOrientation(1))
        assertEquals(0, VideoLogic.nextOrientation(2))
        assertEquals("an out-of-range saved value is treated as the last mode", 0, VideoLogic.nextOrientation(77))
    }
}
