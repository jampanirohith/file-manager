package com.example.universalviewer.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextScaleTest {
    @Test fun scaleIsClampedAtBothEnds() {
        assertEquals(TextScale.MIN, TextScale.clamp(0.1f), 0f)
        assertEquals(TextScale.MAX, TextScale.clamp(40f), 0f)
        assertEquals(1f, TextScale.clamp(Float.NaN), 0f)
    }

    @Test fun theOldTwoHundredPercentCeilingIsGone() {
        // 15 sp * 3.0 = 45 sp: well past the previous 30 sp (200 %) cap.
        assertEquals(45f, TextScale.sp(TextScale.NORMAL_BASE_SP, TextScale.MAX), 0.001f)
        assertEquals(300, TextScale.percent(TextScale.MAX))
    }

    @Test fun pinchStepsMultiplyAndStopAtTheLimits() {
        var s = 1f
        repeat(50) { s = TextScale.next(s, 1.1f) }
        assertEquals(TextScale.MAX, s, 0f)
        repeat(100) { s = TextScale.next(s, 0.9f) }
        assertEquals(TextScale.MIN, s, 0f)
    }

    @Test fun theSameScaleGivesProportionalSizesInBothReaders() {
        val normal = TextScale.sp(TextScale.NORMAL_BASE_SP, 1.5f)
        val large = TextScale.sp(TextScale.LARGE_BASE_SP, 1.5f)
        assertEquals(1.5f, normal / TextScale.NORMAL_BASE_SP, 0.001f)
        assertEquals(1.5f, large / TextScale.LARGE_BASE_SP, 0.001f)
    }

    @Test fun legacyAbsoluteSizesKeepTheirLook() {
        assertEquals(1f, TextScale.fromLegacySp(15f), 0.001f)
        assertEquals(2f, TextScale.fromLegacySp(30f), 0.001f)
        assertEquals(TextScale.MIN, TextScale.fromLegacySp(10f), 0.05f)
    }

    @Test fun tinyJitterIsNotAChange() {
        assertFalse(TextScale.isMeaningful(1f, 1.001f))
        assertTrue(TextScale.isMeaningful(1f, 1.02f))
    }

    @Test fun sizeNeverFallsBelowReadableFloor() {
        assertTrue(TextScale.sp(10f, TextScale.MIN) >= 9f)
    }
}
