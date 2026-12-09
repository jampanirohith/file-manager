package com.example.universalviewer

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** BOM-aware, never-throwing text decoding (plan section 8.1). Android-free. */
object TextDecoding {

    data class Decoded(val text: String, val charsetName: String, val hadBom: Boolean)

    /**
     * [truncated] says the bytes were cut off at an arbitrary point (a size-capped read), so a dangling
     * partial UTF-8 sequence at the end is dropped instead of being taken as evidence of another encoding.
     */
    fun decode(bytes: ByteArray, truncated: Boolean = false): Decoded = decode(bytes, htmlHint = false, truncated = truncated)

    /** Like [decode], but a `<meta charset>` in the first KB decides when there is no BOM and the bytes are not UTF-8. */
    fun decodeHtml(bytes: ByteArray, truncated: Boolean = false): Decoded = decode(bytes, htmlHint = true, truncated = truncated)

    private fun decode(bytes: ByteArray, htmlHint: Boolean, truncated: Boolean): Decoded {
        if (bytes.isEmpty()) return Decoded("", "UTF-8", false)
        bom(bytes)?.let { (name, length) ->
            val charset = Charset.forName(name)
            return Decoded(String(bytes, length, bytes.size - length, charset), name, true)
        }
        // UTF-16 text is "valid UTF-8" too (NUL is a legal byte), so look for its NUL pattern first.
        guessBomlessUtf16(bytes)?.let { name ->
            return Decoded(String(bytes, Charset.forName(name)), name, false)
        }
        strictUtf8(bytes, if (truncated) 3 else 0)?.let { return Decoded(it, "UTF-8", false) }
        if (htmlHint) {
            sniffMetaCharset(bytes)?.let { name ->
                runCatching { Charset.forName(name) }.getOrNull()?.let { charset ->
                    return Decoded(String(bytes, charset), charset.name(), false)
                }
            }
        }
        val fallback = runCatching { Charset.forName("windows-1252") }.getOrDefault(StandardCharsets.ISO_8859_1)
        return Decoded(String(bytes, fallback), fallback.name(), false)
    }

    private fun bom(bytes: ByteArray): Pair<String, Int>? {
        fun at(i: Int) = if (i < bytes.size) bytes[i].toInt() and 0xFF else -1
        return when {
            at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> "UTF-8" to 3
            at(0) == 0xFF && at(1) == 0xFE && at(2) == 0x00 && at(3) == 0x00 -> "UTF-32LE" to 4
            at(0) == 0x00 && at(1) == 0x00 && at(2) == 0xFE && at(3) == 0xFF -> "UTF-32BE" to 4
            at(0) == 0xFF && at(1) == 0xFE -> "UTF-16LE" to 2
            at(0) == 0xFE && at(1) == 0xFF -> "UTF-16BE" to 2
            else -> null
        }
    }

    /** Strict UTF-8; with [maxTrim] > 0 the last bytes may be a cut multi-byte sequence (truncated reads). */
    private fun strictUtf8(bytes: ByteArray, maxTrim: Int): String? {
        for (trim in 0..maxTrim) {
            val length = bytes.size - trim
            if (length < 0) return null
            try {
                return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 0, length))
                    .toString()
            } catch (_: CharacterCodingException) {
            }
        }
        return null
    }

    /** ASCII-heavy UTF-16 without a BOM shows a NUL in every second byte. */
    private fun guessBomlessUtf16(bytes: ByteArray): String? {
        if (bytes.size < 4) return null
        val sample = minOf(bytes.size, 4096) / 2 * 2
        var evenNul = 0
        var oddNul = 0
        var i = 0
        while (i < sample) {
            if (bytes[i].toInt() == 0) evenNul++
            if (bytes[i + 1].toInt() == 0) oddNul++
            i += 2
        }
        val pairs = sample / 2
        // The non-NUL half must look like characters (letters, digits, punctuation, newlines), not binary noise.
        var printable = 0
        var other = 0
        for (k in 0 until sample) {
            val v = bytes[k].toInt() and 0xFF
            if (v == 0) continue
            if (v >= 0x20 || v == 9 || v == 10 || v == 13) printable++ else other++
        }
        if (printable + other == 0 || printable * 10 < (printable + other) * 9) return null
        return when {
            oddNul * 10 >= pairs * 4 && evenNul * 10 < pairs -> "UTF-16LE"
            evenNul * 10 >= pairs * 4 && oddNul * 10 < pairs -> "UTF-16BE"
            else -> null
        }
    }

    private val metaCharset = Regex("""<meta[^>]+charset\s*=\s*["']?\s*([A-Za-z0-9_\-:.]+)""", RegexOption.IGNORE_CASE)

    private fun sniffMetaCharset(bytes: ByteArray): String? {
        val head = String(bytes, 0, minOf(bytes.size, 2048), StandardCharsets.ISO_8859_1)
        return metaCharset.find(head)?.groupValues?.get(1)
    }

    /**
     * True when [head] looks like text in any BOM-announced or UTF-8 / UTF-16 encoding.
     * Binary data (NULs without a UTF-16 pattern, many control bytes) returns false.
     */
    fun looksLikeText(head: ByteArray): Boolean {
        if (head.isEmpty()) return true
        if (bom(head) != null) return true
        val hasNul = head.any { it.toInt() == 0 }
        if (hasNul) return guessBomlessUtf16(head) != null
        if (!FileClassifier.isValidUtf8Prefix(head)) {
            // Legacy single-byte text (windows-1252 etc.): accept when control bytes are rare.
            return controlRatioLow(head)
        }
        return controlRatioLow(head)
    }

    private fun controlRatioLow(bytes: ByteArray): Boolean {
        var control = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v < 0x09 || v in 0x0E..0x1F) control++
        }
        return control < (bytes.size / 40).coerceAtLeast(3)
    }
}
