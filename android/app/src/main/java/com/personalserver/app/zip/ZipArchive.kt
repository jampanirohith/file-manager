package com.personalserver.app.zip

import com.personalserver.app.io.RandomAccess
import com.personalserver.app.io.readBytes
import com.personalserver.app.io.readFully
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Calendar
import java.util.zip.DataFormatException
import java.util.zip.Inflater

class ZipFormatException(message: String) : IOException(message)
class ZipLimitException(message: String) : IOException(message)
class ZipEncryptedException(message: String) : IOException(message)

class ZipEntryInfo(
    val name: String,
    val isDirectory: Boolean,
    val compressedSize: Long,
    val size: Long,
    val method: Int,
    val crc: Long,
    val localHeaderOffset: Long,
    val flags: Int,
    val modifiedMillis: Long,
    val externalAttributes: Long,
    val versionMadeBy: Int,
    /** The time of day as ZIP stores it; ZipCrypto's password check uses its top byte when the sizes were written after the data. */
    val dosTime: Int = 0,
    /** Set for WinZip AES entries (method 99): their real compression method and key size. */
    val aes: ZipAesInfo? = null
) {
    val encrypted: Boolean get() = (flags and 1) != 0 || method == 99

    /** "Strong encryption" (PKWARE's certificate-based scheme, flag bit 6) is not something this reader can open. */
    val unsupportedEncryption: Boolean get() = (flags and 0x40) != 0 || (method == 99 && aes == null)

    /** How the data is compressed once decrypted: the entry's method, or the one named in the AES field. */
    val actualMethod: Int get() = aes?.actualMethod ?: method

    /** Unix symlink bit in the external attributes (created on a Unix host). */
    val isSymlink: Boolean
        get() = (versionMadeBy shr 8) == 3 && ((externalAttributes shr 16) and 0xF000L) == 0xA000L
}

/**
 * Random-access ZIP reader built on the central directory, so listing and opening one entry never
 * decompresses or even reads the rest of the archive. Supports ZIP64 and UTF-8 / legacy names.
 * Pure Kotlin on purpose: unit-testable on the JVM and independent of android.* classes.
 */
class ZipArchive private constructor(
    private val source: RandomAccess,
    val entries: List<ZipEntryInfo>,
    /** True when the directory held more entries than [open]'s `maxEntries` and `truncate` was requested. */
    val truncated: Boolean = false
) : java.io.Closeable {

    private val byName: Map<String, ZipEntryInfo> by lazy {
        val map = HashMap<String, ZipEntryInfo>(entries.size * 2)
        for (e in entries) if (!map.containsKey(e.name)) map[e.name] = e
        map
    }

    fun find(name: String): ZipEntryInfo? = byName[name]

    val totalUncompressed: Long get() = entries.sumOf { if (it.isDirectory) 0L else it.size.coerceAtLeast(0) }
    val totalCompressed: Long get() = entries.sumOf { if (it.isDirectory) 0L else it.compressedSize.coerceAtLeast(0) }

    /**
     * Opens the uncompressed content of [entry]. The stream throws [ZipLimitException] if the entry
     * inflates to more than [maxBytes] (guarding against forged size fields and archive bombs).
     */
    fun open(entry: ZipEntryInfo, maxBytes: Long = Long.MAX_VALUE, password: CharArray? = null): InputStream {
        if (entry.encrypted && entry.unsupportedEncryption) throw ZipFormatException("\"${entry.name}\" uses an encryption method this viewer can't open")
        if (entry.encrypted && (password == null || password.isEmpty())) throw ZipEncryptedException("\"${entry.name}\" is password-protected")
        if (entry.isDirectory) return ByteArrayInputStream(ByteArray(0))
        val header = source.readBytes(entry.localHeaderOffset, 30)
        if (header.size < 30) throw ZipFormatException("Truncated local header for ${entry.name}")
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != 0x04034b50) throw ZipFormatException("Bad local header for ${entry.name}")
        val nameLen = bb.getShort(26).toInt() and 0xFFFF
        val extraLen = bb.getShort(28).toInt() and 0xFFFF
        val dataStart = entry.localHeaderOffset + 30 + nameLen + extraLen
        val dataEnd = dataStart + entry.compressedSize
        if (dataEnd > source.size) throw ZipFormatException("Entry data runs past the end of the file: ${entry.name}")
        val raw = SourceStream(source, dataStart, dataEnd)
        val declared = if (entry.size >= 0) entry.size else Long.MAX_VALUE
        val cap = minOf(maxBytes, declared)
        // Decrypting comes first, then inflating, then (for ZipCrypto, which has no integrity check of its own) the checksum.
        val stored: InputStream
        var storedLimit = entry.compressedSize
        var checksum = !entry.encrypted || entry.aes?.keepsCrc == true
        if (!entry.encrypted) {
            stored = raw
        } else {
            val bytes = ZipDecryption.bytesOf(password!!)
            try {
                val aes = entry.aes
                if (aes != null) {
                    stored = ZipDecryption.aes(raw, aes, bytes, entry.compressedSize)
                    storedLimit = entry.compressedSize - aes.saltBytes - 2 - 10
                } else {
                    // The check byte is the top byte of the CRC, or of the time for a writer that did not know the CRC yet (flag bit 3).
                    val check = if ((entry.flags and 0x08) != 0) intArrayOf((entry.dosTime ushr 8) and 0xFF, ((entry.crc ushr 24) and 0xFF).toInt()) else intArrayOf(((entry.crc ushr 24) and 0xFF).toInt())
                    stored = ZipDecryption.traditional(raw, bytes, check)
                    storedLimit = entry.compressedSize - 12
                    checksum = true
                }
            } catch (e: IOException) { raw.close(); throw e } finally { java.util.Arrays.fill(bytes, 0) }
        }
        val method = entry.actualMethod
        var plain: InputStream = when (method) {
            0 -> LimitedStream(stored, minOf(maxBytes, storedLimit))
            8 -> LimitedStream(InflateStream(stored), cap)
            else -> throw ZipFormatException("Unsupported compression method $method")
        }
        if (entry.encrypted && checksum && entry.crc != 0L) plain = ZipDecryption.CrcCheckStream(plain, entry.crc)
        return plain
    }

    fun readBytes(entry: ZipEntryInfo, maxBytes: Long, password: CharArray? = null): ByteArray {
        if (entry.size > maxBytes) throw ZipLimitException("\"${entry.name}\" is larger than the ${maxBytes / (1024 * 1024)} MB limit")
        open(entry, maxBytes, password).use { input ->
            val out = java.io.ByteArrayOutputStream(if (entry.size in 1..maxBytes) entry.size.toInt() else 8192)
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    override fun close() = source.close()

    // ---- Streams -----------------------------------------------------------------------

    private class SourceStream(private val src: RandomAccess, private var pos: Long, private val end: Long) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= end) return -1
            val n = src.read(pos, b, off, minOf(len.toLong(), end - pos).toInt())
            if (n <= 0) return -1
            pos += n
            return n
        }
        override fun available(): Int = minOf(end - pos, Int.MAX_VALUE.toLong()).toInt()
    }

    private class InflateStream(private val input: InputStream) : InputStream() {
        private val inflater = Inflater(true)
        private val buffer = ByteArray(16 * 1024)
        private var finished = false
        private var sentDummy = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (finished) return -1
            try {
                while (true) {
                    val n = inflater.inflate(b, off, len)
                    if (n > 0) return n
                    if (inflater.finished()) { finished = true; return -1 }
                    if (inflater.needsDictionary()) throw ZipFormatException("Unsupported deflate dictionary")
                    if (inflater.needsInput()) {
                        val read = input.read(buffer, 0, buffer.size)
                        if (read < 0) {
                            if (sentDummy) { finished = true; throw ZipFormatException("Unexpected end of compressed data") }
                            sentDummy = true
                            inflater.setInput(byteArrayOf(0))
                        } else {
                            inflater.setInput(buffer, 0, read)
                        }
                    }
                }
            } catch (e: DataFormatException) {
                throw ZipFormatException("Corrupt compressed data: ${e.message}")
            }
        }

        override fun close() {
            inflater.end()
            input.close()
        }
    }

    private class LimitedStream(private val input: InputStream, private val limit: Long) : InputStream() {
        private var total = 0L
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val room = limit - total
            val n = input.read(b, off, if (room >= Int.MAX_VALUE) len else minOf(len.toLong(), room + 1).toInt())
            if (n < 0) return -1
            total += n
            if (total > limit) throw ZipLimitException("Archive entry is larger than its declared size")
            return n
        }
        override fun close() = input.close()
    }

    companion object {
        const val MAX_CENTRAL_DIRECTORY_BYTES = 64L * 1024 * 1024

        /**
         * Reads the central directory. With [truncate] a directory that is larger than [maxEntries] yields the first
         * [maxEntries] entries and sets [truncated]; without it such an archive is refused with [ZipLimitException].
         * [cancelled] is polled while the directory is parsed.
         */
        fun open(source: RandomAccess, maxEntries: Int = 500_000, truncate: Boolean = false, cancelled: () -> Boolean = { false }, maxDirectoryBytes: Long = MAX_CENTRAL_DIRECTORY_BYTES): ZipArchive {
            val size = source.size
            if (size < 22) throw ZipFormatException("Not a ZIP archive (too small)")
            // End-of-central-directory record is within the last 64 KiB + 22 bytes.
            val tailLen = minOf(size, 65_557L).toInt()
            val tail = source.readBytes(size - tailLen, tailLen)
            var eocd = -1
            for (i in tail.size - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() && tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()) {
                    val commentLen = (tail[i + 20].toInt() and 0xFF) or ((tail[i + 21].toInt() and 0xFF) shl 8)
                    if (i + 22 + commentLen <= tail.size) { eocd = i; break }
                }
            }
            if (eocd < 0) throw ZipFormatException("Not a ZIP archive (no end-of-central-directory record)")
            val eb = ByteBuffer.wrap(tail, eocd, 22).order(ByteOrder.LITTLE_ENDIAN)
            var totalEntries = (eb.getShort(eocd + 10).toInt() and 0xFFFF).toLong()
            var cdSize = eb.getInt(eocd + 12).toLong() and 0xFFFFFFFFL
            var cdOffset = eb.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
            val eocdAbs = size - tailLen + eocd
            if (totalEntries == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
                // ZIP64: locator sits immediately before the EOCD.
                val locPos = eocdAbs - 20
                if (locPos >= 0) {
                    val loc = source.readBytes(locPos, 20)
                    val lb = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
                    if (loc.size == 20 && lb.getInt(0) == 0x07064b50) {
                        val z64Pos = lb.getLong(8)
                        val z = source.readBytes(z64Pos, 56)
                        val zb = ByteBuffer.wrap(z).order(ByteOrder.LITTLE_ENDIAN)
                        if (z.size == 56 && zb.getInt(0) == 0x06064b50) {
                            totalEntries = zb.getLong(32)
                            cdSize = zb.getLong(40)
                            cdOffset = zb.getLong(48)
                        }
                    }
                }
            }
            if (cdSize < 0 || cdSize > maxDirectoryBytes) throw ZipLimitException("This archive's directory is too large to open safely")
            if (cdOffset < 0 || cdOffset + cdSize > size) {
                // Some self-extracting archives shift offsets; derive from the EOCD position.
                val shifted = eocdAbs - cdSize
                if (shifted < 0) throw ZipFormatException("Corrupt ZIP directory")
                cdOffset = shifted
            }
            if (totalEntries > maxEntries && !truncate) throw ZipLimitException("This archive has $totalEntries entries (limit $maxEntries)")

            val cd = ByteArray(cdSize.toInt())
            if (!source.readFully(cdOffset, cd)) throw ZipFormatException("Truncated ZIP directory")
            val bb = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
            val list = ArrayList<ZipEntryInfo>(minOf(totalEntries, 100_000L).toInt())
            var p = 0
            var truncated = false
            while (p + 46 <= cd.size) {
                if (bb.getInt(p) != 0x02014b50) break
                if (list.size >= maxEntries) { truncated = true; break }
                if ((list.size and 0x3FF) == 0 && cancelled()) throw java.util.concurrent.CancellationException("cancelled")
                val madeBy = bb.getShort(p + 4).toInt() and 0xFFFF
                val flags = bb.getShort(p + 8).toInt() and 0xFFFF
                val method = bb.getShort(p + 10).toInt() and 0xFFFF
                val dosTime = bb.getShort(p + 12).toInt() and 0xFFFF
                val dosDate = bb.getShort(p + 14).toInt() and 0xFFFF
                val crc = bb.getInt(p + 16).toLong() and 0xFFFFFFFFL
                var compSize = bb.getInt(p + 20).toLong() and 0xFFFFFFFFL
                var uncompSize = bb.getInt(p + 24).toLong() and 0xFFFFFFFFL
                val nameLen = bb.getShort(p + 28).toInt() and 0xFFFF
                val extraLen = bb.getShort(p + 30).toInt() and 0xFFFF
                val commentLen = bb.getShort(p + 32).toInt() and 0xFFFF
                val extAttr = bb.getInt(p + 38).toLong() and 0xFFFFFFFFL
                var localOffset = bb.getInt(p + 42).toLong() and 0xFFFFFFFFL
                val nameStart = p + 46
                val extraStart = nameStart + nameLen
                val next = extraStart + extraLen + commentLen
                if (next > cd.size) break

                var unicodeName: String? = null
                var aesInfo: ZipAesInfo? = null
                var q = extraStart
                val extraEnd = extraStart + extraLen
                while (q + 4 <= extraEnd) {
                    val id = bb.getShort(q).toInt() and 0xFFFF
                    val len = bb.getShort(q + 2).toInt() and 0xFFFF
                    val dataAt = q + 4
                    if (dataAt + len > extraEnd) break
                    if (id == 0x0001) {
                        var z = dataAt
                        if (uncompSize == 0xFFFFFFFFL && z + 8 <= dataAt + len) { uncompSize = bb.getLong(z); z += 8 }
                        if (compSize == 0xFFFFFFFFL && z + 8 <= dataAt + len) { compSize = bb.getLong(z); z += 8 }
                        if (localOffset == 0xFFFFFFFFL && z + 8 <= dataAt + len) { localOffset = bb.getLong(z); z += 8 }
                    } else if (id == 0x9901 && len >= 7) {
                        // WinZip AES: version (1 = AE-1, 2 = AE-2), "AE", strength (1/2/3 = 128/192/256 bit), the real compression method.
                        aesInfo = ZipAesInfo(bb.getShort(dataAt).toInt() and 0xFFFF, cd[dataAt + 4].toInt() and 0xFF, bb.getShort(dataAt + 5).toInt() and 0xFFFF)
                    } else if (id == 0x7075 && len >= 5 && cd[dataAt].toInt() == 1) {
                        unicodeName = String(cd, dataAt + 5, len - 5, Charsets.UTF_8)
                    }
                    q = dataAt + len
                }

                val rawName = decodeName(cd, nameStart, nameLen, (flags and 0x0800) != 0)
                val name = unicodeName ?: rawName
                val isDir = name.endsWith("/") || name.endsWith("\\") ||
                    ((extAttr and 0x10L) != 0L && uncompSize == 0L)
                list.add(
                    ZipEntryInfo(
                        name = name,
                        isDirectory = isDir,
                        compressedSize = compSize,
                        size = uncompSize,
                        method = method,
                        crc = crc,
                        localHeaderOffset = localOffset,
                        flags = flags,
                        modifiedMillis = dosToMillis(dosDate, dosTime),
                        externalAttributes = extAttr,
                        versionMadeBy = madeBy,
                        dosTime = dosTime,
                        aes = aesInfo?.takeIf { it.strengthCode in 1..3 }
                    )
                )
                p = next
            }
            return ZipArchive(source, list, truncated)
        }

        private fun decodeName(buf: ByteArray, off: Int, len: Int, utf8Flag: Boolean): String {
            if (utf8Flag) return String(buf, off, len, Charsets.UTF_8)
            try {
                val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                return dec.decode(ByteBuffer.wrap(buf, off, len)).toString()
            } catch (_: CharacterCodingException) { }
            val legacy: Charset = try { Charset.forName("IBM437") } catch (_: Exception) { Charsets.ISO_8859_1 }
            return String(buf, off, len, legacy)
        }

        private fun dosToMillis(date: Int, time: Int): Long {
            if (date == 0) return 0L
            return try {
                val cal = Calendar.getInstance()
                cal.clear()
                cal.set(((date shr 9) and 0x7F) + 1980, (((date shr 5) and 0x0F) - 1).coerceIn(0, 11), (date and 0x1F).coerceAtLeast(1),
                    (time shr 11) and 0x1F, (time shr 5) and 0x3F, (time and 0x1F) * 2)
                cal.timeInMillis
            } catch (_: Exception) { 0L }
        }
    }
}

/** Path rules shared by every place that turns an archive entry name into a UI path or a file name. */
object ZipPaths {
    /** Forward slashes, no leading "./" or "/", no duplicate separators. */
    fun normalize(raw: String): String {
        var s = raw.replace('\\', '/')
        while (s.contains("//")) s = s.replace("//", "/")
        while (s.startsWith("./")) s = s.substring(2)
        return s.trimStart('/')
    }

    /**
     * Returns the normalised relative path if it is safe to materialise under a destination folder, else null:
     * rejects "..", absolute paths, drive letters and NUL bytes (Zip Slip).
     */
    fun safeRelative(raw: String): String? {
        if (raw.indexOf('\u0000') >= 0) return null
        val s = raw.replace('\\', '/')
        if (s.startsWith("/")) return null
        if (s.length >= 2 && s[1] == ':' && s[0].isLetter()) return null
        val parts = s.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return null
        if (parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    fun isHiddenJunk(path: String): Boolean {
        val n = normalize(path)
        return n.startsWith("__MACOSX/") || n.contains("/__MACOSX/") ||
            n.substringAfterLast('/').let { it == ".DS_Store" || it == "Thumbs.db" || it.startsWith("._") }
    }
}

/** Limits applied to archive browsing and extraction. */
object ZipSafety {
    const val MAX_PREVIEW_BYTES = 64L * 1024 * 1024
    const val MAX_EXTRACT_ENTRY_BYTES = 4L * 1024 * 1024 * 1024
    const val MAX_EXTRACT_TOTAL_BYTES = 8L * 1024 * 1024 * 1024
    const val MAX_ENTRIES = 200_000
    const val MAX_RATIO = 1000.0

    /** Returns a human-readable refusal reason, or null when the whole-archive extraction looks acceptable. */
    fun extractionProblem(archive: ZipArchive): String? {
        if (archive.entries.size > MAX_ENTRIES) return "This archive has ${archive.entries.size} entries, which is above the safety limit of $MAX_ENTRIES."
        val total = archive.totalUncompressed
        if (total > MAX_EXTRACT_TOTAL_BYTES) return "This archive would expand to ${total / (1024L * 1024 * 1024)} GB, which is above the safety limit."
        val comp = archive.totalCompressed.coerceAtLeast(1)
        if (total > 256L * 1024 * 1024 && total.toDouble() / comp > MAX_RATIO) return "This archive expands more than ${MAX_RATIO.toInt()}x, which looks like an archive bomb."
        return null
    }

    fun entryProblem(entry: ZipEntryInfo): String? {
        if (entry.encrypted && entry.unsupportedEncryption) return "\"${entry.name.substringAfterLast('/')}\" uses an encryption method that isn't supported."
        if (entry.size > MAX_EXTRACT_ENTRY_BYTES) return "\"${entry.name.substringAfterLast('/')}\" is too large to extract."
        val comp = entry.compressedSize.coerceAtLeast(1)
        if (entry.size > 128L * 1024 * 1024 && entry.size.toDouble() / comp > MAX_RATIO) return "\"${entry.name.substringAfterLast('/')}\" expands more than ${MAX_RATIO.toInt()}x and was skipped."
        return null
    }
}
