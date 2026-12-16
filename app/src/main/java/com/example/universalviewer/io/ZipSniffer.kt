package com.example.universalviewer.io

import com.example.universalviewer.office.OfficeFormats
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Names the entries of a ZIP package from a plain *stream*, for providers that cannot seek (cloud and messaging apps hand out
 * pipes). Nothing is written to disk and nothing is held beyond a few entry names: local file headers are read in order and the
 * scan stops the moment the package identifies itself (OOXML main part, or the ODF `mimetype` entry), or when a limit is
 * reached. The limits are the bomb guard: compressed bytes read, inflated bytes discarded, entries seen. Android-free so it is
 * unit tested.
 *
 * A seekable provider never comes here: the central directory answers instantly there (see FileTypeDetector).
 */
object ZipSniffer {

    class Limits(
        val maxEntries: Int = 5_000,
        /** Bytes read from the provider, whatever the entries are. */
        val maxStreamBytes: Long = 24L * 1024 * 1024,
        /** Bytes inflated and thrown away while skipping entries that are not needed. */
        val maxInflatedBytes: Long = 48L * 1024 * 1024
    )

    class Result(
        /** Entry names in archive order, as far as the scan got. */
        val names: List<String>,
        /** The ODF `mimetype` entry's text, when the package has one. */
        val odfMime: String?,
        /** True when the end of the archive was reached; false when the scan stopped early (identified, limit, error). */
        val reachedEnd: Boolean
    ) {
        /** The package kind the entries show (see [OfficeFormats.fromEntryNames]), or null. */
        val officeKind: String? get() = OfficeFormats.fromEntryNames(effectiveNames())

        /** Names with the entries an ODF mimetype implies, so name-based rules see a complete ODF marker. */
        fun effectiveNames(): List<String> =
            if (odfMime != null && odfMime.startsWith("application/vnd.oasis.opendocument."))
                names + listOf("mimetype", "content.xml").filter { m -> names.none { it.equals(m, true) } }
            else names
    }

    fun sniff(input: InputStream, limits: Limits = Limits(), cancelled: () -> Boolean = { false }): Result {
        val names = ArrayList<String>()
        var odf: String? = null
        var end = false
        val counted = CountingStream(input, limits.maxStreamBytes)
        try {
            ZipInputStream(counted).use { zip ->
                var inflated = 0L
                val buffer = ByteArray(8 * 1024)
                while (names.size < limits.maxEntries) {
                    if (cancelled()) break
                    val entry = zip.nextEntry
                    if (entry == null) { end = true; break }
                    val name = entry.name
                    names.add(name)
                    val isMime = name.equals("mimetype", ignoreCase = true)
                    var mimeBytes = 0
                    val mime = if (isMime) ByteArray(256) else null
                    // Read (and discard) the entry; only a tiny mimetype is kept.
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        if (mime != null && mimeBytes < mime.size) {
                            val take = minOf(n, mime.size - mimeBytes)
                            System.arraycopy(buffer, 0, mime, mimeBytes, take)
                            mimeBytes += take
                        }
                        inflated += n
                        if (inflated > limits.maxInflatedBytes || cancelled()) throw StopScan()
                    }
                    if (mime != null) odf = String(mime, 0, mimeBytes, Charsets.US_ASCII).trim().takeIf { it.isNotEmpty() }
                    val kind = OfficeFormats.fromEntryNames(names)
                    if (kind != null || odf?.startsWith("application/vnd.oasis.opendocument.") == true) break
                }
            }
        } catch (_: StopScan) {
        } catch (_: IOException) {
            // Truncated stream, unsupported entry layout or a bound reached: whatever was named is still useful.
        } catch (_: IllegalArgumentException) {
            // A file name the decoder rejects.
        }
        return Result(names, odf, end)
    }

    private class StopScan : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    private class CountingStream(input: InputStream, private val limit: Long) : FilterInputStream(input) {
        private var total = 0L
        override fun read(): Int {
            val b = super.read()
            if (b >= 0 && ++total > limit) throw IOException("stream limit")
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val room = limit - total
            if (room <= 0) throw IOException("stream limit")
            val n = super.read(b, off, minOf(len.toLong(), room).toInt())
            if (n > 0) total += n
            return n
        }
        override fun skip(n: Long): Long {
            val s = super.skip(minOf(n, (limit - total).coerceAtLeast(0)))
            total += s
            return s
        }
    }

    /** The head of a file starts like a ZIP local header (or an empty / spanned archive marker). */
    fun looksLikeZip(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            (head[2] == 0x03.toByte() || head[2] == 0x05.toByte() || head[2] == 0x07.toByte())

    /** Legacy OLE2 compound file: `.doc` / `.xls` / `.ppt`, but also password-protected modern Office files. */
    fun looksLikeOle2(head: ByteArray): Boolean =
        head.size >= 8 && head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() && head[2] == 0x11.toByte() && head[3] == 0xE0.toByte() &&
            head[4] == 0xA1.toByte() && head[5] == 0xB1.toByte() && head[6] == 0x1A.toByte() && head[7] == 0xE1.toByte()

    @Suppress("unused")
    private fun lower(s: String) = s.lowercase(Locale.ROOT)
}
