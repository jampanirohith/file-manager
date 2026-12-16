package com.example.universalviewer.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class BoundedReadTest {

    @Test
    fun readsEverythingUpToTheLimit() {
        val data = ByteArray(1000) { (it % 251).toByte() }
        assertArrayEquals(data, BoundedRead.readAtMost(ByteArrayInputStream(data), 1000))
    }

    @Test
    fun oneByteOverTheLimitIsRefused() {
        assertNull(BoundedRead.readAtMost(ByteArrayInputStream(ByteArray(1001)), 1000))
    }

    @Test
    fun anEmptyStreamIsAnEmptyArray() {
        assertEquals(0, BoundedRead.readAtMost(ByteArrayInputStream(ByteArray(0)), 10)!!.size)
    }

    @Test
    fun anEndlessStreamIsAbandonedAtTheLimitInsteadOfFillingMemory() {
        var served = 0L
        val endless = object : InputStream() {
            override fun read(): Int { served++; return 7 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { served += len; return len }
        }
        assertNull(BoundedRead.readAtMost(endless, 64 * 1024))
        // Stopped within one buffer of the limit, not after reading an unbounded amount.
        assertTrue("read $served bytes", served <= 64 * 1024 + 16 * 1024)
    }

    @Test
    fun readsAcrossShortReads() {
        val data = ByteArray(5000) { it.toByte() }
        val dribble = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) return -1
                val n = minOf(7, len, data.size - pos)
                System.arraycopy(data, pos, b, off, n); pos += n
                return n
            }
        }
        assertArrayEquals(data, BoundedRead.readAtMost(dribble, 5000))
    }

    @Test
    fun theSvgLimitIsSmallEnoughToBeASafetyNetAndLargeEnoughForRealDrawings() {
        assertNotNull(BoundedRead.readAtMost(ByteArrayInputStream(ByteArray(1024 * 1024)), BoundedRead.MAX_SVG_BYTES))
        assertNull(BoundedRead.readAtMost(ByteArrayInputStream(ByteArray(BoundedRead.MAX_SVG_BYTES + 1)), BoundedRead.MAX_SVG_BYTES))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aNegativeLimitIsABug() {
        BoundedRead.readAtMost(ByteArrayInputStream(ByteArray(1)), -1)
    }
}
