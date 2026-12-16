package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempShareRecordsTest {
    private val day = 24L * 60 * 60 * 1000
    private fun line(created: Long, uri: String) = TempShareRecords.encode(TempShareRecords.Record(created, uri))

    @Test
    fun aFileThatWasRemovedForgetsItsRecord() {
        val lines = setOf(line(0, "content://media/a"))
        assertTrue(TempShareRecords.survivors(lines, removed = setOf("content://media/a"), nowMillis = 8 * day, retentionDays = 7).isEmpty())
    }

    @Test
    fun aFileThatCouldNotBeRemovedKeepsItsRecordSoTheNextStartRetries() {
        val lines = setOf(line(0, "content://media/a"))
        val kept = TempShareRecords.survivors(lines, removed = emptySet(), nowMillis = 8 * day, retentionDays = 7)
        assertEquals(lines, kept)
    }

    @Test
    fun aFileThatNeverGetsRemovedIsGivenUpOnAfterTheGraceWindow() {
        val lines = setOf(line(0, "content://media/a"))
        val atLimit = (7 + TempShareRecords.GIVE_UP_DAYS_AFTER_EXPIRY) * day
        assertEquals(lines, TempShareRecords.survivors(lines, emptySet(), atLimit - 1, 7))
        assertTrue(TempShareRecords.survivors(lines, emptySet(), atLimit, 7).isEmpty())
    }

    @Test
    fun recordsThatHaveNotExpiredAreNeverTouched() {
        val fresh = line(6 * day, "content://media/fresh")
        val kept = TempShareRecords.survivors(setOf(fresh), removed = emptySet(), nowMillis = 8 * day, retentionDays = 7)
        assertEquals(setOf(fresh), kept)
    }

    @Test
    fun unreadableLinesAreDropped() {
        val kept = TempShareRecords.survivors(setOf("garbage", line(0, "content://media/a")), emptySet(), 1 * day, 7)
        assertFalse("garbage" in kept)
        assertEquals(1, kept.size)
    }

    @Test
    fun aRemovedFileDoesNotTakeAnotherRecordWithIt() {
        val a = line(0, "content://media/a")
        val b = line(0, "content://media/b")
        val kept = TempShareRecords.survivors(setOf(a, b), removed = setOf("content://media/a"), nowMillis = 8 * day, retentionDays = 7)
        assertEquals(setOf(b), kept)
    }
}
