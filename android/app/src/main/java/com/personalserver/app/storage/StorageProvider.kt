package com.personalserver.app.storage

import java.io.InputStream
import java.io.OutputStream

/** A file being written. Nothing is visible in the destination until [commit]; [abort] leaves no trace. */
interface WriteSession {
    val stream: OutputStream
    fun commit(): StorageItem
    fun abort()
}

/**
 * One storage location (this phone, an SD card, Common Storage, a Drive account, a paired device).
 *
 * All calls are blocking and must be made off the main thread. Every id is meaningful only to the provider that produced it.
 * Operations a provider cannot do throw [StorageException] with kind UNSUPPORTED; the UI avoids offering them by reading
 * [StorageItem.capabilities].
 */
interface StorageProvider {
    val id: String
    val label: String
    val kind: LocationKind
    val rootId: String

    /**
     * True for a place across a network (Google Drive, a paired phone) whose files can be read again from any byte offset
     * ([openRange] is a real range request). Copies from such a place wait out a broken connection and continue where they stopped.
     */
    val resumable: Boolean get() = false

    fun getItem(itemId: String): StorageItem?
    fun listChildren(parentId: String): List<StorageItem>
    fun info(): StorageInfo?

    /** How many entries a folder holds, for "3 items" under a folder name; -1 when unknown or too expensive to find out. */
    fun childCount(itemId: String): Int = -1

    fun openRead(itemId: String): InputStream

    /** Bytes [offset, offset+length) of a file; the default skips on a normal stream, providers with real ranges override it. */
    fun openRange(itemId: String, offset: Long, length: Long): InputStream {
        val input = openRead(itemId)
        var left = offset
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped <= 0) { input.close(); throw StorageException(StorageException.Kind.IO, "Cannot seek") }
            left -= skipped
        }
        return LimitedInput(input, length)
    }

    fun openWrite(parentId: String, name: String, mime: String? = null, modifiedAt: Long = 0L): WriteSession
    fun createDirectory(parentId: String, name: String): StorageItem
    fun rename(itemId: String, newName: String): StorageItem
    fun delete(itemId: String)
    fun move(itemId: String, newParentId: String): StorageItem =
        throw StorageException(StorageException.Kind.UNSUPPORTED, "Move is not supported here")

    fun search(rootItemId: String, query: String, limit: Int, cancel: CancelToken): List<StorageItem> =
        throw StorageException(StorageException.Kind.UNSUPPORTED, "Search is not supported here")

    /**
     * A small preview picture (JPEG or PNG bytes, about [maxPx] pixels on the long side) of a file that does not live on this phone:
     * a picture or video on a paired device, a Drive file with a preview. Null when there is none. Blocking; local files are decoded
     * by the thumbnail loader itself and never come here.
     */
    fun thumbnail(itemId: String, maxPx: Int): ByteArray? = null

    /** The real file on this device behind [itemId], or null when the item is not an ordinary local file (remote, cloud). */
    fun localFile(itemId: String): java.io.File? = null

    /** The chain from the root to [itemId], root first, for the breadcrumb. Empty when the item is unknown. */
    fun pathChain(itemId: String): List<StorageItem>
}

/** Reads at most [limit] bytes of [source]. */
class LimitedInput(private val source: InputStream, private var limit: Long) : InputStream() {
    override fun read(): Int {
        if (limit <= 0) return -1
        val b = source.read()
        if (b >= 0) limit--
        return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (limit <= 0) return -1
        val n = source.read(b, off, minOf(len.toLong(), limit).toInt())
        if (n > 0) limit -= n
        return n
    }
    override fun available(): Int = minOf(source.available().toLong(), limit).toInt()
    override fun close() = source.close()
}
