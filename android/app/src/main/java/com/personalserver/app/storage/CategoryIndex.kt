package com.personalserver.app.storage

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** A saved copy of the files of one category (Images, Videos, ...) and when it was made. */
class IndexSnapshot(val id: String, val items: List<StorageItem>, val builtAt: Long) {
    /** A number that changes when a file is added, removed, renamed or changed; two snapshots with the same one show the same list. */
    val signature: Long by lazy { CategoryIndex.signatureOf(items) }
}

/**
 * The structure of this phone's files by kind, kept in memory and on disk.
 *
 * Asking Android's media index for every picture of a big gallery (and checking each file) takes seconds on a mid-range phone, and used to
 * be done again on every visit to Photos, every album, every sort. Now the answer is kept: the first visit after the app starts shows the
 * copy saved on disk straight away (the list is read back from one small file, no media query and no file checks), and the real list is
 * read again in the background and replaces the copy only when something changed. Plain java.io: unit tested without Android.
 *
 * [ownerOf] turns a storage id back into what a row needs from it (its root folder, its name and what it may do); a row whose storage is
 * not mounted any more is left out.
 */
class CategoryIndex(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ownerOf: (String) -> Owner?
) {
    class Owner(val rootId: String, val label: String, val capabilities: Capabilities)

    private val memory = ConcurrentHashMap<String, IndexSnapshot>()

    private fun fileFor(id: String) = File(dir, "$id.idx")

    /** The saved copy: the one in memory, else the one on disk (read once, then kept in memory). Null when there is none. */
    fun peek(id: String): IndexSnapshot? {
        memory[id]?.let { return it }
        val read = readDisk(id) ?: return null
        return memory.putIfAbsent(id, read) ?: read
    }

    /**
     * Keeps [items] as the current list of [id] and says whether it differs from the copy that was kept before. When nothing changed the
     * disk is not written again (a start of the app with an unchanged gallery costs no write). Call off the main thread.
     */
    fun update(id: String, items: List<StorageItem>): Boolean {
        val before = peek(id)
        if (before != null && before.items.size == items.size && before.signature == signatureOf(items)) {
            memory[id] = IndexSnapshot(id, before.items, clock())
            return false
        }
        put(id, items)
        return true
    }

    /** The copy in memory only; never touches the disk. */
    fun inMemory(id: String): IndexSnapshot? = memory[id]

    /** Keeps [items] as the current list of [id]: in memory at once, on disk by the time this returns. Call off the main thread. */
    fun put(id: String, items: List<StorageItem>): IndexSnapshot {
        val snapshot = IndexSnapshot(id, items, clock())
        memory[id] = snapshot
        writeDisk(snapshot)
        return snapshot
    }

    /** Throws away every copy, in memory and on disk (Settings, "Clear temporary files"). */
    fun clear() {
        memory.clear()
        dir.listFiles()?.forEach { it.delete() }
    }

    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    // ---- Disk ---------------------------------------------------------------------------------------------

    private fun writeDisk(s: IndexSnapshot) {
        try {
            dir.mkdirs()
            val target = fileFor(s.id)
            val temp = File(dir, target.name + ".tmp")
            val storages = s.items.map { it.storageId }.distinct()
            DataOutputStream(BufferedOutputStream(temp.outputStream(), 64 * 1024)).use { out ->
                out.writeInt(MAGIC)
                out.writeLong(s.builtAt)
                out.writeShort(storages.size)
                storages.forEach { out.writeUTF(it) }
                out.writeInt(s.items.size)
                for (item in s.items) {
                    out.writeShort(storages.indexOf(item.storageId))
                    out.writeUTF(item.itemId)
                    out.writeUTF(item.name)
                    out.writeLong(item.size)
                    out.writeLong(item.modifiedAt)
                    out.writeUTF(item.mime.orEmpty())
                    out.writeLong(item.durationMs)
                }
            }
            if (!temp.renameTo(target)) { target.delete(); if (!temp.renameTo(target)) temp.delete() }
        } catch (_: Exception) { }
    }

    private fun readDisk(id: String): IndexSnapshot? {
        val f = fileFor(id)
        if (!f.isFile) return null
        return try {
            DataInputStream(BufferedInputStream(f.inputStream(), 64 * 1024)).use { input ->
                if (input.readInt() != MAGIC) throw IOException("Not an index")
                val builtAt = input.readLong()
                val storages = List(input.readUnsignedShort()) { input.readUTF() }
                val owners = storages.map { ownerOf(it) }
                val n = input.readInt()
                if (n < 0 || n > MAX_ITEMS) throw IOException("Bad count")
                val out = ArrayList<StorageItem>(n)
                repeat(n) {
                    val s = input.readUnsignedShort()
                    val path = input.readUTF()
                    val name = input.readUTF()
                    val size = input.readLong()
                    val modified = input.readLong()
                    val mime = input.readUTF().ifEmpty { null }
                    val duration = input.readLong()
                    val owner = owners.getOrNull(s)
                    if (owner != null) out += rebuild(storages[s], owner, path, name, size, modified, mime, duration)
                }
                IndexSnapshot(id, out, builtAt)
            }
        } catch (_: Exception) { f.delete(); null }
    }

    companion object {
        private const val MAGIC = 0x55564958   // "UVIX"
        private const val MAX_ITEMS = 2_000_000

        /** The row of a file of [owner] at [path]; the same shape the media query makes, so a saved row and a fresh one compare equal. */
        fun rebuild(storageId: String, owner: Owner, path: String, name: String, size: Long, modifiedAt: Long, mime: String?, durationMs: Long) = StorageItem(
            storageId = storageId, itemId = path, parentId = path.substringBeforeLast('/', "").ifEmpty { null }, name = name, isDirectory = false,
            size = size, modifiedAt = modifiedAt, mime = mime, isHidden = name.startsWith("."), capabilities = owner.capabilities,
            relativePath = path.removePrefix(owner.rootId).trimStart('/'), sourceLabel = owner.label, durationMs = durationMs
        )

        fun signatureOf(items: List<StorageItem>): Long {
            var h = 1125899906842597L
            for (i in items) {
                h = 31 * h + i.itemId.hashCode()
                h = 31 * h + i.size
                h = 31 * h + i.modifiedAt
            }
            return 31 * h + items.size
        }
    }
}
