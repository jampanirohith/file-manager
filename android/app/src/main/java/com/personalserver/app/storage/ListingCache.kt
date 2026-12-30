package com.personalserver.app.storage

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A folder listing as it was the last time the location could be reached. */
class CachedListing(
    /** When it was saved (epoch millis). */
    val savedAt: Long,
    /** The folder, root first, as the breadcrumb shows it. */
    val chain: List<StorageItem>,
    val items: List<StorageItem>
)

/**
 * Folder listings of locations that are not on this phone (a paired device, Google Drive), kept on disk so the folders - and the
 * names of the files in them - can still be browsed when that location cannot be reached. One small file per folder, written in a
 * temporary file and renamed, so a crash never leaves half a listing. Plain Kotlin and java.io: unit tested without Android.
 *
 * Only metadata is kept (names, sizes, dates), never file contents; "Clear temporary files" in Settings removes it.
 */
class ListingCache(
    private val dir: File,
    private val maxFolders: Int = 600,
    private val maxItemsPerFolder: Int = 20_000,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private fun fileFor(storageId: String, folderId: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("$storageId\n$folderId".toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.lst")
    }

    /** Saves a listing. Never throws: a cache that cannot be written is simply not there. */
    fun put(storageId: String, folderId: String, chain: List<StorageItem>, items: List<StorageItem>) {
        try {
            dir.mkdirs()
            val target = fileFor(storageId, folderId)
            val temp = File(dir, target.name + ".tmp")
            DataOutputStream(BufferedOutputStream(temp.outputStream())).use { out ->
                out.writeInt(MAGIC)
                out.writeLong(clock())
                out.writeUTF(storageId); out.writeUTF(folderId)
                out.writeShort(chain.size.coerceAtMost(64))
                chain.take(64).forEach { write(out, it) }
                val kept = items.take(maxItemsPerFolder)
                out.writeInt(kept.size)
                kept.forEach { write(out, it) }
            }
            if (!temp.renameTo(target)) { target.delete(); if (!temp.renameTo(target)) temp.delete() }
            trim()
        } catch (_: Exception) { }
    }

    /** The saved listing, or null when there is none (or it cannot be read: a damaged file is removed). */
    fun get(storageId: String, folderId: String): CachedListing? {
        val f = fileFor(storageId, folderId)
        if (!f.isFile) return null
        return try {
            DataInputStream(BufferedInputStream(f.inputStream())).use { input ->
                if (input.readInt() != MAGIC) throw IOException("Not a listing")
                val savedAt = input.readLong()
                if (input.readUTF() != storageId || input.readUTF() != folderId) throw IOException("Wrong listing")
                val chain = List(input.readUnsignedShort()) { read(input, storageId) }
                val n = input.readInt()
                if (n < 0 || n > 1_000_000) throw IOException("Bad count")
                CachedListing(savedAt, chain, List(n) { read(input, storageId) })
            }
        } catch (_: Exception) { f.delete(); null }
    }

    /** True when something is saved for this folder, without reading it. */
    fun has(storageId: String, folderId: String): Boolean = fileFor(storageId, folderId).isFile

    /** When the folder was last saved (epoch millis), or 0. */
    fun savedAt(storageId: String, folderId: String): Long = fileFor(storageId, folderId).takeIf { it.isFile }?.lastModified() ?: 0L

    /** Forgets the listing of one folder. */
    fun remove(storageId: String, folderId: String) { fileFor(storageId, folderId).delete() }

    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clear() { dir.listFiles()?.forEach { it.delete() } }

    /** Forgets everything saved for one location (when a device or an account is removed). */
    fun forget(storageId: String) {
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".lst")) try {
                DataInputStream(f.inputStream().buffered()).use { i -> if (i.readInt() != MAGIC) f.delete() else { i.readLong(); if (i.readUTF() == storageId) f.delete() } }
            } catch (_: Exception) { f.delete() }
        }
    }

    private fun trim() {
        val files = dir.listFiles { f -> f.name.endsWith(".lst") } ?: return
        if (files.size <= maxFolders) return
        files.sortedBy { it.lastModified() }.take(files.size - maxFolders).forEach { it.delete() }
    }

    private fun write(out: DataOutputStream, i: StorageItem) {
        out.writeUTF(i.itemId); out.writeUTF(i.parentId ?: NONE)
        out.writeUTF(i.name.take(600))
        out.writeBoolean(i.isDirectory); out.writeBoolean(i.isHidden)
        out.writeLong(i.size); out.writeLong(i.modifiedAt)
        out.writeUTF(i.mime ?: NONE)
        out.writeInt(i.capabilities.mask)
        out.writeUTF(i.relativePath ?: NONE); out.writeUTF(i.revision ?: NONE); out.writeUTF(i.sourceLabel ?: NONE)
        out.writeByte(i.offlineState.ordinal); out.writeBoolean(i.isVirtual)
    }

    private fun read(input: DataInputStream, storageId: String): StorageItem {
        val itemId = input.readUTF(); val parent = input.readUTF(); val name = input.readUTF()
        val dir = input.readBoolean(); val hidden = input.readBoolean()
        val size = input.readLong(); val modified = input.readLong()
        val mime = input.readUTF(); val caps = input.readInt()
        val rel = input.readUTF(); val rev = input.readUTF(); val label = input.readUTF()
        val offline = OfflineState.values().getOrElse(input.readUnsignedByte()) { OfflineState.REMOTE_ONLY }
        val virtual = input.readBoolean()
        return StorageItem(
            storageId = storageId, itemId = itemId, parentId = parent.takeUnless { it == NONE }, name = name, isDirectory = dir, size = size,
            modifiedAt = modified, mime = mime.takeUnless { it == NONE }, isHidden = hidden, capabilities = Capabilities.fromMask(caps),
            relativePath = rel.takeUnless { it == NONE }, revision = rev.takeUnless { it == NONE }, sourceLabel = label.takeUnless { it == NONE },
            offlineState = offline, isVirtual = virtual
        )
    }

    private companion object {
        const val MAGIC = 0x4C535433   // "LST3"
        /** Stands for null in the file; no real id or name is this string. */
        const val NONE = "\u0000-"
    }
}
