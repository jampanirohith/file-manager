package com.example.universalviewer.io

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Minimal random-access byte source. Everything that needs seeking (ZIP central directory, PDF xref,
 * large-text line index, CSV rows, hex view) works against this instead of an Android class so the
 * engines can be unit-tested on the JVM and so a content:// URI never has to be copied into memory.
 */
interface RandomAccess : Closeable {
    val size: Long

    /** Reads up to [len] bytes at [pos]. Returns the number of bytes read, or -1 at end of data. */
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
}

fun RandomAccess.readFully(pos: Long, buf: ByteArray, off: Int = 0, len: Int = buf.size): Boolean {
    var done = 0
    while (done < len) {
        val n = read(pos + done, buf, off + done, len - done)
        if (n <= 0) return false
        done += n
    }
    return true
}

/** Reads exactly [len] bytes (clamped to what is available) starting at [pos]. */
fun RandomAccess.readBytes(pos: Long, len: Int): ByteArray {
    if (pos < 0 || pos >= size || len <= 0) return ByteArray(0)
    val n = minOf(len.toLong(), size - pos).toInt()
    val out = ByteArray(n)
    var done = 0
    while (done < n) {
        val r = read(pos + done, out, done, n - done)
        if (r <= 0) break
        done += r
    }
    return if (done == n) out else out.copyOf(done)
}

/** A [RandomAccess] over a [FileChannel] (positional reads are thread-safe). [base] supports asset descriptors with a start offset. */
class ChannelRandomAccess(
    private val channel: FileChannel,
    private val base: Long,
    override val size: Long,
    private val onClose: (() -> Unit)? = null
) : RandomAccess {
    override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (pos < 0 || pos >= size) return -1
        val want = minOf(len.toLong(), size - pos).toInt()
        if (want <= 0) return 0
        return channel.read(ByteBuffer.wrap(buf, off, want), base + pos)
    }

    override fun close() {
        try { channel.close() } catch (_: IOException) { }
        try { onClose?.invoke() } catch (_: Exception) { }
    }
}

class BytesRandomAccess(private val data: ByteArray) : RandomAccess {
    override val size: Long get() = data.size.toLong()
    override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (pos < 0 || pos >= data.size) return -1
        val n = minOf(len.toLong(), data.size - pos).toInt()
        System.arraycopy(data, pos.toInt(), buf, off, n)
        return n
    }
    override fun close() {}
}

/** Sequential view of [start, end) of a [RandomAccess]. Closing it does NOT close the source. */
class RandomAccessInputStream(
    private val source: RandomAccess,
    start: Long = 0L,
    private val end: Long = source.size
) : InputStream() {
    private var pos = start
    private var mark = start

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos >= end) return -1
        val want = minOf(len.toLong(), end - pos).toInt()
        val n = source.read(pos, b, off, want)
        if (n <= 0) return -1
        pos += n
        return n
    }

    override fun skip(n: Long): Long {
        val s = minOf(n.coerceAtLeast(0), end - pos)
        pos += s
        return s
    }

    override fun available(): Int = minOf(end - pos, Int.MAX_VALUE.toLong()).toInt()
    override fun markSupported(): Boolean = true
    override fun mark(readlimit: Int) { mark = pos }
    override fun reset() { pos = mark }
}
