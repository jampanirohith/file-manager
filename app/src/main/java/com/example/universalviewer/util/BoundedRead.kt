package com.example.universalviewer.util

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Reads a stream into memory without ever holding more than a fixed number of bytes. Android-free so it can be unit tested. */
object BoundedRead {

    /** Largest SVG the picture viewer will hand to the web view. Real drawings are far smaller; this keeps a hostile file from filling memory. */
    const val MAX_SVG_BYTES = 4 * 1024 * 1024

    /**
     * All bytes of [input], or null when there are more than [maxBytes]. The stream is read in small pieces and abandoned
     * as soon as the limit is passed, so a huge or endless source costs at most [maxBytes] plus one buffer.
     */
    fun readAtMost(input: InputStream, maxBytes: Int): ByteArray? {
        require(maxBytes >= 0) { "maxBytes must not be negative" }
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024).coerceAtLeast(16))
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
