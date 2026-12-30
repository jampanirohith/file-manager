package com.personalserver.app.storage

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

/** One deleted file or folder that can still be restored. */
class TrashEntry(
    val id: String,
    val name: String,
    /** The folder it was deleted from (an absolute path on the same volume). */
    val originalParent: String,
    val deletedAt: Long,
    val isDirectory: Boolean,
    val size: Long
) {
    /** Whole days left before the entry is removed for good, at least 0. */
    fun daysLeft(now: Long, retentionDays: Int): Int =
        (retentionDays - ((now - deletedAt) / DAY_MS).toInt()).coerceAtLeast(0)

    private companion object { const val DAY_MS = 24L * 60 * 60 * 1000 }
}

/**
 * The "Recently deleted" bin of one volume: deleted items are moved (an instant rename on the same volume) into a hidden folder at the
 * volume's root and removed for good after [retentionDays] days. Nothing outside the volume root is ever touched.
 * Layout: `<root>/.PersonalServer/Trash/<id>/item/<name>` plus `<root>/.PersonalServer/Trash/<id>/meta.properties`. Older versions used
 * `.UniversalFiles` and `.FileManager`; what they hold is moved over by [LocalStorageProvider.internalDir].
 */
class TrashStore(
    volumeRoot: File,
    private val clock: () -> Long = System::currentTimeMillis,
    val retentionDays: Int = 30
) {
    private val root: File = volumeRoot.canonicalFile
    private val internalRoot = LocalStorageProvider.internalDir(root)
    private val bin = File(internalRoot, "Trash")

    private fun ensureBin() {
        if (!bin.isDirectory && !bin.mkdirs() && !bin.isDirectory) throw StorageException(StorageException.Kind.IO, "Can't create the recycle bin")
        val nomedia = File(bin.parentFile, ".nomedia")
        if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
    }

    private companion object { const val COMMON_DIR = "CommonStorage" }

    private fun isInsideRoot(f: File) = f.toPath().startsWith(root.toPath()) && f.toPath() != root.toPath()

    /** Moves [file] into the bin. Throws when it is outside the volume, is the bin itself, or cannot be moved. */
    fun trash(file: File): TrashEntry {
        val source = try { file.canonicalFile } catch (e: IOException) { throw StorageException(StorageException.Kind.IO, "Bad path", e) }
        if (!isInsideRoot(source)) throw StorageException(StorageException.Kind.DENIED, "Outside this location")
        // The app's own folders (the current one and the one older versions used) are not the user's to delete, except what is inside
        // Common Storage (those are the user's files).
        for (name in listOf(LocalStorageProvider.INTERNAL_DIR) + LocalStorageProvider.LEGACY_INTERNAL_DIRS) {
            val internal = File(root, name).toPath()
            val common = File(File(root, name), COMMON_DIR).toPath()
            if (source.toPath().startsWith(internal) && !(source.toPath().startsWith(common) && source.toPath() != common)) throw StorageException(StorageException.Kind.INVALID, "That folder belongs to the app")
        }
        if (!source.exists()) throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        ensureBin()
        val id = UUID.randomUUID().toString().replace("-", "")
        val holder = File(bin, id)
        val itemDir = File(holder, "item")
        if (!itemDir.mkdirs()) throw StorageException(StorageException.Kind.IO, "Can't create the recycle bin")
        val size = if (source.isDirectory) folderSize(source) else source.length()
        val entry = TrashEntry(id, source.name, source.parentFile!!.path, clock(), source.isDirectory, size)
        try {
            Files.move(source.toPath(), File(itemDir, source.name).toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            holder.deleteRecursively()
            throw StorageException(StorageException.Kind.IO, "Couldn't move \"${source.name}\" to Recently deleted", e)
        }
        writeMeta(holder, entry)
        return entry
    }

    fun list(): List<TrashEntry> {
        val dirs = bin.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { readMeta(it) }.sortedByDescending { it.deletedAt }
    }

    fun count(): Int = list().size

    /** Puts the item back where it was (recreating missing folders). A name already taken there gets " (1)" style numbering. Returns the restored file. */
    fun restore(entry: TrashEntry): File {
        val stored = storedFile(entry) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "This item is no longer in the bin")
        val parent = File(entry.originalParent)
        if (!parent.canonicalFile.toPath().startsWith(root.toPath())) throw StorageException(StorageException.Kind.DENIED, "Outside this location")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw StorageException(StorageException.Kind.IO, "Can't recreate the folder")
        val taken = parent.list()?.toSet() ?: emptySet()
        val target = File(parent, FileOps.uniqueName(taken, entry.name))
        try {
            Files.move(stored.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            throw StorageException(StorageException.Kind.IO, "Couldn't restore \"${entry.name}\"", e)
        }
        File(bin, entry.id).deleteRecursively()
        return target
    }

    /** Deletes one item for good. */
    fun purge(entry: TrashEntry) {
        val holder = File(bin, entry.id)
        if (holder.parentFile?.canonicalFile != bin.canonicalFile) return
        holder.deleteRecursively()
    }

    /** Removes everything older than the retention period; returns how many items went. */
    fun purgeExpired(): Int {
        val limit = clock() - retentionDays * 24L * 60 * 60 * 1000
        var n = 0
        for (e in list()) if (e.deletedAt <= limit) { purge(e); n++ }
        return n
    }

    fun emptyAll(): Int { val all = list(); all.forEach { purge(it) }; return all.size }

    private fun storedFile(entry: TrashEntry): File? {
        val dir = File(File(bin, entry.id), "item")
        return File(dir, entry.name).takeIf { it.exists() && it.parentFile?.canonicalFile == dir.canonicalFile }
    }

    private fun writeMeta(holder: File, e: TrashEntry) {
        val p = Properties()
        p.setProperty("name", e.name); p.setProperty("parent", e.originalParent); p.setProperty("deletedAt", e.deletedAt.toString())
        p.setProperty("dir", e.isDirectory.toString()); p.setProperty("size", e.size.toString())
        File(holder, "meta.properties").outputStream().use { p.store(it, null) }
    }

    private fun readMeta(holder: File): TrashEntry? {
        return try {
            val p = Properties()
            File(holder, "meta.properties").inputStream().use { p.load(it) }
            val name = p.getProperty("name") ?: return null
            val parent = p.getProperty("parent") ?: return null
            val at = p.getProperty("deletedAt")?.toLongOrNull() ?: return null
            TrashEntry(holder.name, name, parent, at, p.getProperty("dir") == "true", p.getProperty("size")?.toLongOrNull() ?: -1L)
        } catch (_: Exception) { null }
    }

    private fun folderSize(dir: File): Long {
        var sum = 0L
        dir.listFiles()?.forEach { sum += if (it.isDirectory && !Files.isSymbolicLink(it.toPath())) folderSize(it) else it.length() }
        return sum
    }
}
