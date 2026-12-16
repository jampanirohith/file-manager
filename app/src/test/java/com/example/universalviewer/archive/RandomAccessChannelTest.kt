package com.example.universalviewer.archive

import com.example.universalviewer.io.BytesRandomAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException

class RandomAccessChannelTest {
    private val data = ByteArray(200_000) { (it * 7).toByte() }

    @Test fun readsSequentiallyAndAfterSeeking() {
        val ch = RandomAccessChannel(BytesRandomAccess(data))
        val buf = ByteBuffer.allocate(1000)
        assertEquals(1000, ch.read(buf))
        assertEquals(data[0], buf.get(0)); assertEquals(1000L, ch.position())
        ch.position(150_000)
        buf.clear(); ch.read(buf)
        assertEquals(data[150_000], buf.get(0))
        assertEquals(data.size.toLong(), ch.size())
    }

    @Test fun readsPastTheScratchSizeInSeveralCallsAndStopsAtTheEnd() {
        val ch = RandomAccessChannel(BytesRandomAccess(data))
        val all = ByteBuffer.allocate(data.size)
        while (ch.read(all) > 0) { }
        assertEquals(data.size, all.position())
        assertTrue(all.array().contentEquals(data))
        assertEquals(-1, ch.read(ByteBuffer.allocate(10)))
    }

    @Test fun isReadOnly() {
        val ch = RandomAccessChannel(BytesRandomAccess(data))
        try { ch.write(ByteBuffer.allocate(1)); fail() } catch (_: NonWritableChannelException) { }
        try { ch.truncate(1); fail() } catch (_: NonWritableChannelException) { }
    }

    @Test fun closingDoesNotCloseASharedSourceUnlessAsked() {
        var closed = false
        val src = object : com.example.universalviewer.io.RandomAccess by BytesRandomAccess(data) { override fun close() { closed = true } }
        RandomAccessChannel(src, closeSource = false).close()
        assertFalse(closed)
        val ch = RandomAccessChannel(src, closeSource = true); ch.close()
        assertTrue(closed)
        try { ch.read(ByteBuffer.allocate(1)); fail() } catch (_: ClosedChannelException) { }
    }
}
