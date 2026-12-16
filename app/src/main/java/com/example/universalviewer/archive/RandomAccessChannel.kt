package com.example.universalviewer.archive

import com.example.universalviewer.io.RandomAccess
import com.example.universalviewer.io.readFully
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel

/**
 * Read-only [SeekableByteChannel] over a [RandomAccess], so a library that wants a channel (Commons Compress' 7z reader) can
 * read straight from a content descriptor or the bounded cache copy, without the archive ever being held in memory.
 *
 * [closeSource] decides whether closing the channel closes the source: the 7z backend keeps the source for the life of the
 * viewer and hands the library a channel that does not close it, so the library may be reopened with a password.
 */
class RandomAccessChannel(private val source: RandomAccess, private val closeSource: Boolean = false) : SeekableByteChannel {
    private var position = 0L
    private var open = true
    private val scratch = ByteArray(64 * 1024)

    override fun read(dst: ByteBuffer): Int {
        ensureOpen()
        if (!dst.hasRemaining()) return 0
        val available = source.size - position
        if (available <= 0) return -1
        val want = minOf(dst.remaining().toLong(), available, scratch.size.toLong()).toInt()
        if (!source.readFully(position, scratch, 0, want)) throw IOException("Unexpected end of data at $position")
        dst.put(scratch, 0, want)
        position += want
        return want
    }

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
    override fun position(): Long { ensureOpen(); return position }
    override fun position(newPosition: Long): SeekableByteChannel {
        ensureOpen()
        if (newPosition < 0) throw IllegalArgumentException("negative position")
        position = newPosition
        return this
    }
    override fun size(): Long { ensureOpen(); return source.size }
    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
    override fun isOpen(): Boolean = open
    override fun close() {
        if (!open) return
        open = false
        if (closeSource) source.close()
    }

    private fun ensureOpen() { if (!open) throw java.nio.channels.ClosedChannelException() }
}
