package com.example.universalviewer.text

import com.example.universalviewer.io.RandomAccess
import java.nio.charset.Charset

/**
 * Sparse line index over a byte source: one checkpoint (byte offset) every [stride] lines. That makes
 * "show lines N..N+k" an O(stride) operation for files of any size without holding the file or a full
 * per-line table in memory. Handles \n, \r\n and lone \r line endings. The charset must be
 * ASCII-compatible (UTF-8, Windows-1252, ISO-8859-x); UTF-16/32 files are transcoded before indexing.
 */
class LineIndex(
    private val source: RandomAccess,
    val charset: Charset = Charsets.UTF_8,
    private val startOffset: Long = 0L,
    val stride: Int = 128
) {
    private var offsets = LongArray(1024)
    private var offsetCount = 0

    @Volatile var lineCount: Long = 0L
        private set
    @Volatile var scannedBytes: Long = 0L
        private set
    @Volatile var complete: Boolean = false
        private set
    @Volatile var longestLineBytes: Long = 0L
        private set

    val sizeBytes: Long get() = source.size

    @Synchronized private fun addCheckpoint(offset: Long) {
        if (offsetCount == offsets.size) offsets = offsets.copyOf(offsets.size * 2)
        offsets[offsetCount++] = offset
    }

    @Synchronized private fun checkpoint(k: Int): Long = if (k in 0 until offsetCount) offsets[k] else -1L

    /** Scans the whole source. Safe to call on a worker thread; readers may call [readLines] while it runs. */
    fun build(cancelled: () -> Boolean = { false }, progress: ((scanned: Long, lines: Long) -> Unit)? = null) {
        val size = source.size
        val buf = ByteArray(256 * 1024)
        var pos = startOffset
        var lines = 0L
        var lineStart = startOffset
        var pendingCR = false
        var lastReport = 0L
        addCheckpoint(startOffset)
        while (pos < size) {
            if (cancelled()) return
            val n = source.read(pos, buf, 0, buf.size)
            if (n <= 0) break
            var i = 0
            if (pendingCR) {
                // The previous chunk ended with \r; a following \n belongs to the same terminator.
                pendingCR = false
                if (buf[0] == '\n'.code.toByte()) {
                    i = 1
                    lineStart = pos + 1
                    if (lines % stride == 0L) fixCheckpoint(lines, lineStart)
                }
            }
            while (i < n) {
                val c = buf[i]
                if (c == '\n'.code.toByte()) {
                    val len = pos + i - lineStart
                    if (len > longestLineBytes) longestLineBytes = len
                    lines++
                    lineStart = pos + i + 1
                    if (lines % stride == 0L) addCheckpoint(lineStart)
                    lineCount = lines
                } else if (c == '\r'.code.toByte()) {
                    val len = pos + i - lineStart
                    if (len > longestLineBytes) longestLineBytes = len
                    lines++
                    if (i + 1 < n) {
                        if (buf[i + 1] == '\n'.code.toByte()) i++
                        lineStart = pos + i + 1
                        if (lines % stride == 0L) addCheckpoint(lineStart)
                    } else {
                        // Terminator may continue in the next chunk; provisional start after the \r.
                        pendingCR = true
                        lineStart = pos + i + 1
                        if (lines % stride == 0L) addCheckpoint(lineStart)
                    }
                    lineCount = lines
                }
                i++
            }
            pos += n
            scannedBytes = pos
            if (progress != null && pos - lastReport >= 4L * 1024 * 1024) { lastReport = pos; progress(pos, lines) }
        }
        if (lineStart < size) {
            val len = size - lineStart
            if (len > longestLineBytes) longestLineBytes = len
            lines++
        }
        lineCount = lines
        scannedBytes = size
        complete = true
        progress?.invoke(size, lines)
    }

    /** A "\r" at a chunk end followed by "\n" in the next chunk moves the provisional checkpoint by one byte. */
    @Synchronized private fun fixCheckpoint(lineNumber: Long, offset: Long) {
        val k = (lineNumber / stride).toInt()
        if (k in 0 until offsetCount) offsets[k] = offset
    }

    /**
     * Returns up to [count] lines starting at 0-based [first]. Lines longer than [maxChars] are shortened and marked.
     * Returns fewer lines (possibly none) if the index has not reached them yet.
     */
    fun readLines(first: Long, count: Int, maxChars: Int = 20_000): List<String> {
        if (first < 0 || count <= 0) return emptyList()
        val known = lineCount
        if (first >= known && complete) return emptyList()
        val cp = (first / stride).toInt()
        var pos = checkpoint(cp)
        if (pos < 0) return emptyList()
        var toSkip = first - cp.toLong() * stride
        val result = ArrayList<String>(count)
        val size = source.size
        val keep = maxChars.coerceAtLeast(64) * 4
        val chunk = ByteArray(64 * 1024)
        var line = ByteArray(minOf(keep, 512))
        var lineLen = 0
        var totalLen = 0L
        var inLine = false
        var prevCR = false
        fun flush() {
            if (toSkip > 0) { toSkip-- } else {
                var text = String(line, 0, lineLen, charset)
                if (text.length > maxChars) text = text.substring(0, maxChars)
                if (totalLen > lineLen) text += "… [+${totalLen - lineLen} bytes not shown]"
                result.add(text)
            }
            lineLen = 0; totalLen = 0; inLine = false
        }
        while (pos < size && result.size < count) {
            val n = source.read(pos, chunk, 0, chunk.size)
            if (n <= 0) break
            var i = 0
            while (i < n && result.size < count) {
                val c = chunk[i]
                if (prevCR) {
                    prevCR = false
                    if (c == '\n'.code.toByte()) { i++; continue }
                }
                if (c == '\n'.code.toByte()) {
                    flush()
                } else if (c == '\r'.code.toByte()) {
                    flush()
                    prevCR = true
                } else {
                    inLine = true
                    totalLen++
                    if (lineLen < keep) {
                        if (lineLen == line.size) line = line.copyOf(minOf(keep, line.size * 2))
                        line[lineLen++] = c
                    }
                }
                i++
            }
            pos += n
        }
        if (result.size < count && inLine) flush()
        return result
    }

    /** Case-insensitive search by line, starting at (startLine, startColumn). Returns line to column or null. */
    fun find(
        query: String,
        startLine: Long,
        startColumn: Int,
        forward: Boolean,
        cancelled: () -> Boolean = { false }
    ): Pair<Long, Int>? {
        if (query.isEmpty()) return null
        val total = lineCount
        if (total == 0L) return null
        val block = 256
        if (forward) {
            var line = startLine.coerceIn(0, total - 1)
            var firstBlock = true
            while (line < total) {
                if (cancelled()) return null
                val lines = readLines(line, block)
                if (lines.isEmpty()) break
                for ((k, text) in lines.withIndex()) {
                    val from = if (firstBlock && k == 0) startColumn.coerceAtLeast(0) else 0
                    val idx = if (from <= text.length) text.indexOf(query, from, ignoreCase = true) else -1
                    if (idx >= 0) return (line + k) to idx
                }
                firstBlock = false
                line += lines.size
            }
        } else {
            var end = startLine.coerceIn(0, total - 1)
            var first = true
            while (end >= 0) {
                if (cancelled()) return null
                val begin = maxOf(0L, end - block + 1)
                val lines = readLines(begin, (end - begin + 1).toInt())
                if (lines.isEmpty()) break
                for (k in lines.indices.reversed()) {
                    val text = lines[k]
                    val limit = if (first && k == lines.size - 1) (startColumn - 1) else text.length
                    if (limit < 0) continue
                    val idx = text.lastIndexOf(query, limit.coerceAtMost(text.length), ignoreCase = true)
                    if (idx >= 0) return (begin + k) to idx
                }
                first = false
                end = begin - 1
            }
        }
        return null
    }
}
