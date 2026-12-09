package com.example.universalviewer.text

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CoderResult
import java.nio.charset.CodingErrorAction

/** Result of sniffing the start of a file. */
class DetectedText(
    val charset: Charset,
    /** Bytes of byte-order mark to skip. */
    val bomBytes: Int,
    /** True for UTF-16/32, which the line engine cannot scan byte-wise; callers transcode to UTF-8 first. */
    val wide: Boolean
)

object TextCharset {
    private val WINDOWS_1252: Charset = try { Charset.forName("windows-1252") } catch (_: Exception) { Charsets.ISO_8859_1 }

    /** Detects the encoding of a text sample (BOM, then UTF-16 heuristics, then UTF-8 validity, else Windows-1252). */
    fun detect(head: ByteArray): DetectedText {
        val n = head.size
        fun b(i: Int) = head[i].toInt() and 0xFF
        if (n >= 3 && b(0) == 0xEF && b(1) == 0xBB && b(2) == 0xBF) return DetectedText(Charsets.UTF_8, 3, false)
        if (n >= 4 && b(0) == 0xFF && b(1) == 0xFE && b(2) == 0 && b(3) == 0) return DetectedText(Charset.forName("UTF-32LE"), 4, true)
        if (n >= 4 && b(0) == 0 && b(1) == 0 && b(2) == 0xFE && b(3) == 0xFF) return DetectedText(Charset.forName("UTF-32BE"), 4, true)
        if (n >= 2 && b(0) == 0xFF && b(1) == 0xFE) return DetectedText(Charsets.UTF_16LE, 2, true)
        if (n >= 2 && b(0) == 0xFE && b(1) == 0xFF) return DetectedText(Charsets.UTF_16BE, 2, true)
        if (n >= 8) {
            var evenZero = 0
            var oddZero = 0
            val limit = minOf(n, 2048)
            for (i in 0 until limit) if (head[i].toInt() == 0) { if (i % 2 == 0) evenZero++ else oddZero++ }
            val pairs = limit / 2
            if (oddZero > pairs * 0.3 && evenZero == 0) return DetectedText(Charsets.UTF_16LE, 0, true)
            if (evenZero > pairs * 0.3 && oddZero == 0) return DetectedText(Charsets.UTF_16BE, 0, true)
        }
        return if (isValidUtf8Prefix(head)) DetectedText(Charsets.UTF_8, 0, false) else DetectedText(WINDOWS_1252, 0, false)
    }

    /** True if [bytes] is valid UTF-8, tolerating a multi-byte sequence cut off at the end of the sample. */
    fun isValidUtf8Prefix(bytes: ByteArray): Boolean {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val input = ByteBuffer.wrap(bytes)
        val out = CharBuffer.allocate(4096)
        while (true) {
            val r: CoderResult = decoder.decode(input, out, false)
            if (r.isError) return false
            if (r.isUnderflow) return true
            out.clear()
        }
    }

    /**
     * Heuristic for "show as text rather than hex": no NUL bytes (outside UTF-16/32) and very few control characters.
     */
    fun looksLikeText(sample: ByteArray): Boolean {
        if (sample.isEmpty()) return true
        val det = detect(sample)
        if (det.wide) return true
        var control = 0
        for (v in sample) {
            val x = v.toInt() and 0xFF
            if (x == 0) return false
            if (x < 0x09 || (x in 0x0E..0x1F) || x == 0x7F) control++
        }
        return control <= maxOf(3, sample.size / 50)
    }
}
