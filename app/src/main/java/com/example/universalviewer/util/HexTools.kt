package com.example.universalviewer.util

import com.example.universalviewer.io.RandomAccess
import java.util.Locale

/** Pure helpers for the hex viewer: row formatting, offset and query parsing, and searching a byte source. */
object HexTools {
    const val ROW = 16

    /** Hex digits needed for offsets in a source of [size] bytes (at least 8). */
    fun offsetDigits(size: Long): Int = maxOf(8, java.lang.Long.toHexString(maxOf(size - 1, 0)).length)

    /** Formats [len] bytes of [data] as rows of 16: offset, hex bytes, ASCII. [base] is the offset of data[0] and should be row-aligned. */
    fun formatRows(data: ByteArray, len: Int, base: Long, digits: Int): String {
        val out = StringBuilder(len / ROW * (digits + 2 + ROW * 3 + 2 + ROW) + 64)
        val fmt = "%0${digits}X  "
        var row = 0
        while (row < len) {
            out.append(String.format(Locale.ROOT, fmt, base + row))
            for (i in 0 until ROW) {
                if (row + i < len) {
                    val v = data[row + i].toInt() and 0xFF
                    out.append(HEX[v shr 4]).append(HEX[v and 15]).append(' ')
                } else out.append("   ")
            }
            out.append(' ')
            for (i in 0 until ROW) {
                if (row + i < len) {
                    val c = data[row + i].toInt() and 0xFF
                    out.append(if (c in 32..126) c.toChar() else '.')
                }
            }
            out.append('\n')
            row += ROW
        }
        return out.toString()
    }

    private val HEX = "0123456789ABCDEF".toCharArray()

    /** Character index of the first hex digit of byte column [col] in a formatted row. */
    fun hexColumn(digits: Int, col: Int): Int = digits + 2 + col * 3

    /** Character index of the ASCII character for byte column [col] in a formatted row. */
    fun asciiColumn(digits: Int, col: Int): Int = digits + 2 + ROW * 3 + 1 + col

    /** Length in characters of one formatted row, including its newline. */
    fun rowLength(digits: Int, bytesInRow: Int): Int = asciiColumn(digits, bytesInRow) + 1

    fun alignDown(offset: Long, granule: Int): Long = offset - (offset % granule)

    /** "0x1F40", "1F40h", "$1F40" or "8000" (decimal). Returns null when it isn't a valid offset inside [size]. */
    fun parseOffset(text: String, size: Long): Long? {
        val t = text.trim().replace("_", "").replace(",", "")
        if (t.isEmpty()) return null
        val value = try {
            when {
                t.startsWith("0x", ignoreCase = true) -> t.substring(2).toLong(16)
                t.startsWith("$") -> t.substring(1).toLong(16)
                t.endsWith("h", ignoreCase = true) -> t.dropLast(1).toLong(16)
                else -> t.toLong()
            }
        } catch (_: NumberFormatException) { return null }
        return if (value in 0 until maxOf(size, 1)) value else null
    }

    /** "hex: DE AD be ef" gives those bytes; anything else is the UTF-8 bytes of the text. Null when empty or the hex is malformed. */
    fun parseQuery(text: String): ByteArray? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("hex:", ignoreCase = true)) {
            val digits = t.substring(4).filter { !it.isWhitespace() }
            if (digits.isEmpty() || digits.length % 2 != 0 || !digits.all { it in "0123456789abcdefABCDEF" }) return null
            return ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        return t.toByteArray(Charsets.UTF_8)
    }

    /**
     * Finds [pattern] starting at [from] going [forward] or backward. Returns the offset of the match or -1. Reads in 1 MB blocks
     * and checks [cancelled] between them, so a huge file can be searched without blocking anything.
     */
    fun find(source: RandomAccess, pattern: ByteArray, from: Long, forward: Boolean, cancelled: () -> Boolean = { false }): Long {
        val size = source.size
        if (pattern.isEmpty() || size < pattern.size) return -1
        val block = 1 shl 20
        val overlap = pattern.size - 1
        val buf = ByteArray(block + overlap)
        if (forward) {
            var pos = from.coerceIn(0, size)
            while (pos < size) {
                if (cancelled()) return -1
                val want = minOf((block + overlap).toLong(), size - pos).toInt()
                val n = readFully(source, pos, buf, want)
                if (n < pattern.size) return -1
                val hit = indexOf(buf, n, pattern, 0)
                if (hit >= 0) return pos + hit
                if (pos + n >= size) return -1
                pos += n - overlap
            }
        } else {
            // A match may start at `from`, so look at bytes up to from + pattern.size - 1, then move toward the start.
            var end = minOf(from + pattern.size, size)
            while (end >= pattern.size) {
                if (cancelled()) return -1
                val start = maxOf(0L, end - block - overlap)
                val n = readFully(source, start, buf, (end - start).toInt())
                if (n < pattern.size) return -1
                var last = -1
                var at = indexOf(buf, n, pattern, 0)
                while (at >= 0) { last = at; at = indexOf(buf, n, pattern, at + 1) }
                if (last >= 0) return start + last
                if (start == 0L) return -1
                end = start + overlap
            }
        }
        return -1
    }

    private fun readFully(source: RandomAccess, pos: Long, buf: ByteArray, want: Int): Int {
        var done = 0
        while (done < want) {
            val n = source.read(pos + done, buf, done, want - done)
            if (n <= 0) break
            done += n
        }
        return done
    }

    private fun indexOf(data: ByteArray, len: Int, pattern: ByteArray, from: Int): Int {
        val first = pattern[0]
        var i = from
        val last = len - pattern.size
        while (i <= last) {
            if (data[i] == first) {
                var k = 1
                while (k < pattern.size && data[i + k] == pattern[k]) k++
                if (k == pattern.size) return i
            }
            i++
        }
        return -1
    }
}
