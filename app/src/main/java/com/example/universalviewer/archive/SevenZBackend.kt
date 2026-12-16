package com.example.universalviewer.archive

import com.example.universalviewer.archive.ArchiveException.Kind
import com.example.universalviewer.io.RandomAccess
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZFileOptions
import java.io.IOException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * 7z through Apache Commons Compress' `SevenZFile`, behind [ArchiveBackend].
 *
 * What it guarantees, and why:
 *  - **Streaming, never in memory.** The library reads through a [RandomAccessChannel] over the app's own [RandomAccess]
 *    (a seekable descriptor, or the bounded cache copy for pipes). Only headers are parsed up front; file data is decoded on demand.
 *  - **One reader at a time.** `SevenZFile` is not thread-safe, so every read goes through one [Semaphore]: an entry stream holds
 *    it until it is closed, and a second request waits (cancellably) instead of racing. The browser also tells the person when
 *    something else is still running. Never share one instance between a preview and an extraction.
 *  - **Honest size limits.** [openEntry] counts the bytes actually decoded and refuses past the caller's limit, whatever the
 *    header declares; the caller adds the [com.example.universalviewer.ArchivePolicy.Guard] totals and ratio check on top.
 *  - **Bounded memory.** A 7z can ask for an enormous LZMA dictionary; the reader is opened with a memory ceiling
 *    ([DEFAULT_MEMORY_LIMIT_KIB]) and says so instead of crashing.
 *  - **Passwords** are kept only as a private char array, wiped on [close] and on replacement, and never logged. A header that is
 *    itself encrypted needs the password before anything can be listed ([Kind.PASSWORD_REQUIRED] from [open]); encrypted
 *    *content* with a plain header lists normally and asks when a file is opened.
 *  - **Solid archives** make a late entry expensive: everything before it in its block must be decoded first. Nothing here
 *    pretends otherwise; [ArchiveEntryInfo.skipCost] lets the browser refuse or warn.
 *
 * Methods actually covered by this project's tests: Copy, LZMA, LZMA2, BZip2, Deflate, the BCJ filter, and AES-256/SHA-256
 * encryption (content and headers). Anything the library cannot decode (for example PPMd or Zstandard in the library version in
 * use) is reported as *unsupported*, not as corruption. Encrypted content is only discovered when a file is *read* (the library
 * decrypts lazily), so a first read raises PASSWORD_REQUIRED; [ArchiveBackend.openEntry] callers that need to know up front
 * read one byte of the first file they will need.
 */
class SevenZBackend private constructor(
    private val source: RandomAccess,
    private val displayName: String,
    private val memoryLimitKiB: Int
) : ArchiveBackend {

    override val format = "7z"
    override val serialized = true

    private val gate = Semaphore(1)
    @Volatile private var closed = false
    private var password: CharArray? = null
    private var file: SevenZFile? = null
    private var libraryEntries: List<SevenZArchiveEntry> = emptyList()

    override var entries: List<ArchiveEntryInfo> = emptyList()
        private set
    override var truncated: Boolean = false
        private set
    override val hasPassword: Boolean get() = password != null

    // ---- opening ------------------------------------------------------------------------------------------

    private fun openLibrary(): SevenZFile {
        val options = SevenZFileOptions.builder()
            .withMaxMemoryLimitInKb(memoryLimitKiB)
            .withUseDefaultNameForUnnamedEntries(true)
            .withTryToRecoverBrokenArchives(false)
            .build()
        // The library gets a channel that does not close the source, so it can be reopened (new password) without losing it.
        val channel: SeekableByteChannel = RandomAccessChannel(source, closeSource = false)
        return try {
            SevenZFile(channel, displayName, password?.copyOf(), options)
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw translate(t)
        }
    }

    private fun load(maxEntries: Int, cancelled: () -> Boolean) {
        val f = openLibrary()
        file = f
        val list = ArrayList<ArchiveEntryInfo>()
        val lib = ArrayList<SevenZArchiveEntry>()
        var running = 0L
        var cut = false
        var index = 0
        try {
            for (e in f.entries) {
                if (cancelled()) throw ArchiveException(Kind.CANCELLED, "Reading was cancelled.")
                lib.add(e)
                val i = index++
                if (e.isAntiItem) continue
                if (list.size >= maxEntries) { cut = true; break }
                val dir = e.isDirectory
                val size = if (dir) -1L else e.size
                val unixMode = if (e.hasWindowsAttributes && (e.windowsAttributes and UNIX_EXTENSION) != 0) (e.windowsAttributes ushr 16) and 0xFFFF else 0
                val link = (unixMode and S_IFMT) == S_IFLNK
                list.add(ArchiveEntryInfo(e.name.orEmpty(), size, dir, encrypted = false, isSymlink = link, index = i, skipCost = running))
                if (e.hasStream() && e.size > 0) running += e.size
            }
        } catch (t: Throwable) {
            throw translate(t)
        }
        libraryEntries = lib
        entries = list
        truncated = cut
    }

    // ---- ArchiveBackend -----------------------------------------------------------------------------------

    override fun usePassword(password: CharArray) {
        acquire { false }
        try {
            this.password?.fill('\u0000')
            this.password = password.copyOf()
            password.fill('\u0000')
            // A header-encrypted archive can only be listed with the password, so the library is reopened with it.
            runCatching { file?.close() }
            file = null
            val f = openLibrary()
            file = f
            // The library's entry objects belong to the instance that made them: lookups are by index into the new instance's list.
            libraryEntries = f.entries.toList()
        } finally {
            gate.release()
        }
    }

    override fun openEntry(entry: ArchiveEntryInfo, maxBytes: Long, cancelled: () -> Boolean): InputStream {
        acquire(cancelled)
        var handedOver = false
        try {
            if (cancelled()) throw ArchiveException(Kind.CANCELLED, "Cancelled.")
            val f = file ?: throw ArchiveException(Kind.CORRUPT, "The archive is closed.")
            val lib = libraryEntries.getOrNull(entry.index) ?: throw IllegalArgumentException("Not an entry of this archive")
            val stream = try { f.getInputStream(lib) } catch (t: Throwable) { throw translate(t) }
            handedOver = true
            return EntryStream(stream, maxBytes, cancelled)
        } finally {
            if (!handedOver) gate.release()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // Waits for an in-flight read to end; callers release the viewer from a background thread for that reason.
        gate.acquireUninterruptibly()
        try {
            runCatching { file?.close() }
            file = null
            runCatching { source.close() }
            password?.fill('\u0000')
            password = null
        } finally {
            gate.release()
        }
    }

    /** Takes the single reader slot, giving up when [cancelled] turns true. */
    private fun acquire(cancelled: () -> Boolean) {
        while (!gate.tryAcquire(100, TimeUnit.MILLISECONDS)) {
            if (cancelled()) throw ArchiveException(Kind.CANCELLED, "Cancelled.")
            if (closed) throw ArchiveException(Kind.CANCELLED, "The archive was closed.")
        }
        if (closed) { gate.release(); throw ArchiveException(Kind.CANCELLED, "The archive was closed.") }
    }

    /** Counts what is really decoded, enforces the caller's limit and the cancel flag, translates library failures, frees the slot on close. */
    private inner class EntryStream(
        private val inner: InputStream,
        private val maxBytes: Long,
        private val cancelled: () -> Boolean
    ) : InputStream() {
        private var total = 0L
        private var done = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (cancelled()) throw ArchiveException(Kind.CANCELLED, "Cancelled.")
            // One byte past the limit is allowed through so the overflow is *seen* (and refused) rather than silently clipped.
            val room = maxBytes - total + 1
            val n = try { inner.read(b, off, minOf(len.toLong(), room).toInt()) } catch (t: Throwable) { throw translate(t) }
            if (n > 0) {
                total += n
                if (total > maxBytes) throw ArchiveException(Kind.LIMIT, "The file expands beyond the allowed size.")
            }
            return n
        }

        override fun close() {
            if (done) return
            done = true
            try { runCatching { inner.close() } } finally { gate.release() }
        }
    }

    // ---- failures -----------------------------------------------------------------------------------------

    private fun translate(t: Throwable): ArchiveException = when {
        t is ArchiveException -> t
        t is java.util.concurrent.CancellationException -> ArchiveException(Kind.CANCELLED, "Cancelled.", t)
        t is PasswordRequiredException -> ArchiveException(Kind.PASSWORD_REQUIRED, "A password is required.", t)
        t is MemoryLimitException -> ArchiveException(Kind.TOO_MUCH_MEMORY,
            "This archive needs about ${t.memoryNeededInKb / 1024} MB of memory to open; the limit here is ${t.memoryLimitInKb / 1024} MB.", t)
        t is OutOfMemoryError -> ArchiveException(Kind.TOO_MUCH_MEMORY, "Not enough memory to open this archive.", t)
        t is NoClassDefFoundError || t is UnsupportedOperationException ->
            ArchiveException(Kind.UNSUPPORTED, "This archive uses a compression method this build can't read.", t)
        t is IOException -> classifyIo(t)
        t is RuntimeException -> failedRead(t)
        else -> failedRead(t)
    }

    private fun classifyIo(e: IOException): ArchiveException {
        val m = e.message.orEmpty()
        return when {
            m.contains("unsupported", ignoreCase = true) ->
                ArchiveException(Kind.UNSUPPORTED, "This archive uses a compression method or option this build can't read ($m).".replace(Regex("\\s+"), " "), e)
            m.contains("multi-volume", ignoreCase = true) || m.contains("multivolume", ignoreCase = true) ->
                ArchiveException(Kind.UNSUPPORTED, "Multi-part (.7z.001) archives aren't supported yet.", e)
            else -> failedRead(e)
        }
    }

    /** Data that does not decode: with a password it is most likely the wrong one; without, the file is damaged. */
    private fun failedRead(t: Throwable): ArchiveException =
        if (password != null) ArchiveException(Kind.WRONG_PASSWORD, "The password may be wrong, or the archive is damaged.", t)
        else ArchiveException(Kind.CORRUPT, "The archive is damaged or isn't a valid 7z file.", t)

    companion object {
        /** Ceiling for the LZMA dictionary and similar buffers (KiB). 7-Zip's own presets top out at 64 MB for everyday use. */
        const val DEFAULT_MEMORY_LIMIT_KIB = 128 * 1024

        private const val UNIX_EXTENSION = 0x8000
        private const val S_IFMT = 0xF000
        private const val S_IFLNK = 0xA000

        /**
         * Opens [source]. [password] (copied; the caller's array is left untouched) is needed up front only when the headers are
         * encrypted. On failure [source] is *not* closed: whoever opened it decides.
         */
        fun open(
            source: RandomAccess,
            displayName: String,
            password: CharArray? = null,
            maxEntries: Int,
            memoryLimitKiB: Int = DEFAULT_MEMORY_LIMIT_KIB,
            cancelled: () -> Boolean = { false }
        ): SevenZBackend {
            val backend = SevenZBackend(source, displayName, memoryLimitKiB)
            backend.password = password?.copyOf()
            try {
                backend.load(maxEntries, cancelled)
            } catch (t: Throwable) {
                backend.password?.fill('\u0000')
                runCatching { backend.file?.close() }
                throw t
            }
            return backend
        }
    }
}
