package com.example.universalviewer.archive

import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/**
 * One entry of an archive as the browser needs it, whatever the format. Android-free.
 *
 * [encrypted] is what the format can tell from the listing alone (ZIP flags). 7z cannot: whether a file's content is encrypted is
 * only discovered when it is opened, so for 7z this stays false and [ArchiveException.Kind.PASSWORD_REQUIRED] is raised by
 * [ArchiveBackend.openEntry] instead. [skipCost] is the declared size of everything stored before this entry: for a solid 7z
 * block that is the work a preview must do first; it is -1 where the format has no such notion.
 */
class ArchiveEntryInfo(
    val name: String,
    val size: Long,
    val isDirectory: Boolean,
    val encrypted: Boolean = false,
    val isSymlink: Boolean = false,
    val index: Int = -1,
    val skipCost: Long = -1L,
    internal val handle: Any? = null
)

/** A failure the browser can explain in plain words. */
class ArchiveException(val kind: Kind, message: String, cause: Throwable? = null) : IOException(message, cause) {
    enum class Kind {
        /** The archive (header or this file) needs a password and none was given. */
        PASSWORD_REQUIRED,
        /** A password was given and the data did not decode: wrong password, or damaged data (the two cannot be told apart). */
        WRONG_PASSWORD,
        /** A compression method or filter this build cannot decode. */
        UNSUPPORTED,
        /** The archive asks for more memory than the safety limit allows (a very large dictionary). */
        TOO_MUCH_MEMORY,
        /** Not an archive of this kind, or damaged / cut short. */
        CORRUPT,
        /** A size, entry-count or expansion limit of [com.example.universalviewer.ArchivePolicy] was crossed. */
        LIMIT,
        CANCELLED
    }
}

/**
 * What the shared archive browser needs from a format. ZIP and 7z implement it; the browser (listing, folders, selection,
 * preview, extraction, limits) is written once against it.
 */
interface ArchiveBackend : Closeable {
    /** "ZIP" or "7z", for messages. */
    val format: String

    /** Entries in archive order (at most the listing limit). */
    val entries: List<ArchiveEntryInfo>

    /** True when the listing stopped at the entry limit. */
    val truncated: Boolean

    /**
     * True when the reader cannot serve two entries at once (7z: one decoder, not thread-safe). The browser then runs one
     * preview or extraction at a time and says so instead of queueing silently.
     */
    val serialized: Boolean

    /** True once a password has been supplied. */
    val hasPassword: Boolean

    /** Supplies (or replaces) the password; the backend keeps its own copy, wipes it on [close], and never logs it. */
    fun usePassword(password: CharArray)

    /**
     * A stream of the entry's *decompressed* bytes that refuses to deliver more than [maxBytes] however the headers lie,
     * checks [cancelled] between chunks and must be closed by the caller. Blocking. Failures are [ArchiveException].
     */
    fun openEntry(entry: ArchiveEntryInfo, maxBytes: Long, cancelled: () -> Boolean = { false }): InputStream
}
