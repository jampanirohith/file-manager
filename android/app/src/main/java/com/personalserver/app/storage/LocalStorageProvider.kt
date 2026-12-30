package com.personalserver.app.storage

import com.personalserver.app.FileClassifier
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.ArrayDeque
import java.util.UUID

/**
 * Files under one directory of this device (internal shared storage, or an SD / USB volume's root).
 *
 * Item ids are canonical absolute paths. Every id is checked to lie inside [root] after symbolic links are resolved, so a crafted
 * id (or a link planted inside the folder) can never reach anything outside the location. Writes go to a hidden `.partial` file and
 * are renamed into place only on commit, so a crash or a cancel never leaves half a file under its real name.
 */
class LocalStorageProvider(
    override val id: String,
    override val label: String,
    override val kind: LocationKind,
    root: File,
    private val spaceOf: (File) -> StorageInfo? = { f -> StorageInfo(f.totalSpace, f.usableSpace) },
    private val mimeOf: (String) -> String = { name -> FileClassifier.mimeForName(name) },
    private val readOnly: Boolean = false
) : StorageProvider {

    private val rootFile: File = root.canonicalFile
    override val rootId: String = rootFile.path

    private fun caps(file: File): Capabilities {
        if (readOnly) return Capabilities.READ_ONLY
        return if (file.canWrite()) Capabilities.FULL else Capabilities.READ_ONLY
    }

    private fun resolve(itemId: String): File {
        val f = File(itemId)
        val canonical = try { f.canonicalFile } catch (e: IOException) { throw StorageException(StorageException.Kind.IO, "Bad path", e) }
        if (!isInside(canonical)) throw StorageException(StorageException.Kind.DENIED, "Outside this location")
        return canonical
    }

    /** True when [path] lies inside this location (symbolic links resolved). */
    fun owns(path: String): Boolean = try { isInside(File(path).canonicalFile) } catch (_: IOException) { false }

    private fun isInside(file: File): Boolean {
        val p = file.toPath()
        return p == rootFile.toPath() || p.startsWith(rootFile.toPath())
    }

    private fun toItem(f: File): StorageItem {
        val dir = f.isDirectory
        return StorageItem(
            storageId = id, itemId = f.path, parentId = if (f.path == rootFile.path) null else f.parent,
            name = if (f.path == rootFile.path) label else f.name, isDirectory = dir,
            size = if (dir) -1L else f.length(), modifiedAt = f.lastModified(),
            mime = if (dir) null else mimeOf(f.name), isHidden = f.name.startsWith("."),
            capabilities = caps(f), relativePath = relative(f), sourceLabel = label
        )
    }

    private fun relative(f: File): String = f.path.removePrefix(rootFile.path).trimStart('/')

    override fun getItem(itemId: String): StorageItem? {
        val f = try { resolve(itemId) } catch (e: StorageException) { return null }
        return if (f.exists()) toItem(f) else null
    }

    override fun listChildren(parentId: String): List<StorageItem> {
        val dir = resolve(parentId)
        if (!dir.isDirectory) throw StorageException(StorageException.Kind.NOT_FOUND, "Not a folder")
        val children = dir.listFiles() ?: throw StorageException(StorageException.Kind.DENIED, "Can't read this folder")
        // One file-system call per entry (type, size and date together) instead of five. Every call on a phone's storage is a round trip to
        // the system's file service, so a folder of a few thousand files on an SD card used to take seconds. The folder's own write
        // permission stands for the files in it: shared storage has no per-file permissions.
        val caps = caps(dir)
        val out = ArrayList<StorageItem>(children.size)
        for (f in children) {
            if (isPartial(f.name) || isInternal(dir, f)) continue
            // A file that disappears while listing, or cannot be read, is simply skipped.
            val item = try { toItemFast(f, caps) } catch (_: java.io.IOException) { continue } catch (_: RuntimeException) { continue }
            out += item
        }
        return out
    }

    private fun toItemFast(f: File, caps: Capabilities): StorageItem {
        val a = java.nio.file.Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        val dir = a.isDirectory
        return StorageItem(
            storageId = id, itemId = f.path, parentId = f.parent,
            name = f.name, isDirectory = dir,
            size = if (dir) -1L else a.size(), modifiedAt = a.lastModifiedTime().toMillis(),
            mime = if (dir) null else mimeOf(f.name), isHidden = f.name.startsWith("."),
            capabilities = caps, relativePath = relative(f), sourceLabel = label
        )
    }

    override fun childCount(itemId: String): Int {
        val dir = try { resolve(itemId) } catch (e: StorageException) { return -1 }
        val names = dir.listFiles() ?: return -1
        return names.count { !isPartial(it.name) && !isInternal(dir, it) }
    }

    /** The app's own folder at the root of a volume (Common Storage, the recycle bin) is never shown as a user folder. */
    private fun isInternal(parent: File, child: File) = isInternalName(child.name) && parent == rootFile

    override fun info(): StorageInfo? = try { spaceOf(rootFile) } catch (_: Exception) { null }

    override fun openRead(itemId: String): InputStream {
        val f = resolve(itemId)
        if (f.isDirectory) throw StorageException(StorageException.Kind.INVALID, "That is a folder")
        return try { FileInputStream(f) } catch (e: IOException) { throw map(e) }
    }

    override fun openRange(itemId: String, offset: Long, length: Long): InputStream {
        val f = resolve(itemId)
        val raf = try { RandomAccessFile(f, "r") } catch (e: IOException) { throw map(e) }
        raf.seek(offset)
        return LimitedInput(object : InputStream() {
            override fun read(): Int = raf.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
            override fun close() = raf.close()
        }, length)
    }

    override fun openWrite(parentId: String, name: String, mime: String?, modifiedAt: Long): WriteSession {
        requireWritable()
        val dir = resolve(parentId)
        checkName(name)
        if (!dir.isDirectory) throw StorageException(StorageException.Kind.NOT_FOUND, "Not a folder")
        val target = File(dir, name)
        val partial = File(dir, ".${name.take(80)}.${UUID.randomUUID().toString().take(8)}$PARTIAL_SUFFIX")
        val out = try { FileOutputStream(partial) } catch (e: IOException) { throw map(e) }
        return object : WriteSession {
            override val stream: OutputStream = out
            private var done = false
            override fun commit(): StorageItem {
                check(!done); done = true
                try {
                    out.flush(); out.fd.sync(); out.close()
                    if (target.exists()) throw StorageException(StorageException.Kind.EXISTS, "\"$name\" already exists")
                    move(partial, target)
                    if (modifiedAt > 0) target.setLastModified(modifiedAt)
                } catch (e: StorageException) {
                    partial.delete(); throw e
                } catch (e: IOException) {
                    partial.delete(); throw map(e)
                }
                return toItem(target)
            }
            override fun abort() {
                if (done) return
                done = true
                try { out.close() } catch (_: IOException) { }
                partial.delete()
            }
        }
    }

    override fun createDirectory(parentId: String, name: String): StorageItem {
        requireWritable()
        val dir = resolve(parentId)
        checkName(name)
        val target = File(dir, name)
        if (target.exists()) throw StorageException(StorageException.Kind.EXISTS, "\"$name\" already exists")
        if (!target.mkdir()) throw StorageException(StorageException.Kind.IO, "Couldn't create the folder")
        return toItem(target)
    }

    override fun rename(itemId: String, newName: String): StorageItem {
        requireWritable()
        val f = resolve(itemId)
        if (f == rootFile) throw StorageException(StorageException.Kind.INVALID, "Can't rename the root")
        checkName(newName)
        val target = File(f.parentFile, newName)
        if (target.path == f.path) return toItem(f)
        val onlyCaseDiffers = target.path.equals(f.path, ignoreCase = true)
        if (target.exists() && !onlyCaseDiffers) throw StorageException(StorageException.Kind.EXISTS, "\"$newName\" already exists")
        if (onlyCaseDiffers) {
            // A case-insensitive volume cannot rename "a" to "A" in one step.
            val temp = File(f.parentFile, ".rename-${UUID.randomUUID().toString().take(8)}$PARTIAL_SUFFIX")
            if (!f.renameTo(temp) || !temp.renameTo(target)) { temp.renameTo(f); throw StorageException(StorageException.Kind.IO, "Couldn't rename") }
        } else if (!f.renameTo(target)) throw StorageException(StorageException.Kind.IO, "Couldn't rename")
        return toItem(target)
    }

    override fun delete(itemId: String) {
        requireWritable()
        val f = resolve(itemId)
        if (f == rootFile) throw StorageException(StorageException.Kind.INVALID, "Can't delete the root")
        deleteTree(f)
    }

    private fun deleteTree(f: File) {
        // A symbolic link is removed itself; what it points at is never followed.
        val isLink = Files.isSymbolicLink(f.toPath())
        if (!isLink && f.isDirectory) f.listFiles()?.forEach { deleteTree(it) }
        if (!f.delete() && f.exists()) throw StorageException(StorageException.Kind.IO, "Couldn't delete ${f.name}")
    }

    override fun move(itemId: String, newParentId: String): StorageItem {
        requireWritable()
        val f = resolve(itemId)
        val dir = resolve(newParentId)
        if (f == rootFile) throw StorageException(StorageException.Kind.INVALID, "Can't move the root")
        if (!dir.isDirectory) throw StorageException(StorageException.Kind.NOT_FOUND, "Not a folder")
        if (f.isDirectory && (dir == f || dir.toPath().startsWith(f.toPath()))) throw StorageException(StorageException.Kind.INVALID, "Can't move a folder into itself")
        val target = File(dir, f.name)
        if (target.exists()) throw StorageException(StorageException.Kind.EXISTS, "\"${f.name}\" already exists there")
        try { move(f, target) } catch (e: IOException) { throw StorageException(StorageException.Kind.UNSUPPORTED, "Can't move across volumes directly", e) }
        return toItem(target)
    }

    override fun search(rootItemId: String, query: String, limit: Int, cancel: CancelToken): List<StorageItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val start = resolve(rootItemId)
        val found = ArrayList<StorageItem>()
        val queue = ArrayDeque<File>()
        queue.add(start)
        while (queue.isNotEmpty() && found.size < limit) {
            cancel.check()
            val dir = queue.poll() ?: break
            val children = dir.listFiles() ?: continue
            for (c in children) {
                if (isPartial(c.name) || isInternal(dir, c)) continue
                if (c.name.contains(q, ignoreCase = true)) { found += toItem(c); if (found.size >= limit) break }
                if (c.isDirectory && !Files.isSymbolicLink(c.toPath())) queue.add(c)
            }
        }
        return found
    }

    override fun localFile(itemId: String): File? = File(itemId)

    override fun pathChain(itemId: String): List<StorageItem> {
        var f: File? = try { resolve(itemId) } catch (e: StorageException) { return emptyList() }
        val chain = ArrayList<StorageItem>()
        while (f != null && isInside(f)) {
            chain += toItem(f)
            if (f == rootFile) break
            f = f.parentFile
        }
        return chain.reversed()
    }

    // ---- helpers ----

    private fun requireWritable() {
        if (readOnly) throw StorageException(StorageException.Kind.DENIED, "This location is read-only")
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath())
        }
    }

    private fun map(e: IOException): StorageException {
        val m = e.message.orEmpty()
        return when {
            m.contains("ENOSPC", true) || m.contains("No space", true) -> StorageException(StorageException.Kind.NO_SPACE, "Not enough space", e)
            m.contains("EACCES", true) || m.contains("Permission denied", true) -> StorageException(StorageException.Kind.DENIED, "Permission denied", e)
            m.contains("ENOENT", true) || m.contains("No such file", true) -> StorageException(StorageException.Kind.NOT_FOUND, "Not found", e)
            else -> StorageException(StorageException.Kind.IO, m.ifBlank { "I/O error" }, e)
        }
    }

    companion object {
        const val PARTIAL_SUFFIX = ".uvpartial"
        /** Hidden folder at the root of each volume that holds the app's own data (see TrashStore). */
        const val INTERNAL_DIR = ".PersonalServer"

        /** What the oldest installs called that folder. Its contents are moved into [INTERNAL_DIR] the first time a volume is used. */
        const val LEGACY_INTERNAL_DIR = ".UniversalFiles"

        /** What the installs named File Manager called it. Moved over like the one above. */
        const val LEGACY_INTERNAL_DIR_FM = ".FileManager"

        /** Every name the app's own folder has had, oldest first. */
        val LEGACY_INTERNAL_DIRS = listOf(LEGACY_INTERNAL_DIR, LEGACY_INTERNAL_DIR_FM)

        /** True for any name of the app's own folder: none of them is ever shown as a user folder. */
        fun isInternalName(name: String) = name == INTERNAL_DIR || name in LEGACY_INTERNAL_DIRS

        private val migrated = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** The app's own folder on the volume at [root], after moving anything an older version left in the old one. */
        fun internalDir(root: File): File {
            val key = try { root.canonicalPath } catch (_: Exception) { root.absolutePath }
            if (migrated.add(key)) migrateInternalDir(root)
            return File(root, INTERNAL_DIR)
        }

        /**
         * Moves what the older names ([LEGACY_INTERNAL_DIRS]) hold (the recycle bin, Common Storage) into [INTERNAL_DIR]. A plain rename when the new
         * folder does not exist yet, otherwise item by item without replacing anything. Never throws; whatever cannot be moved stays
         * in the old folder, which remains hidden and protected like the new one. Returns true when the old folder is gone afterwards.
         */
        fun migrateInternalDir(root: File): Boolean {
            val new = File(root, INTERNAL_DIR)
            var allGone = true
            // Newest old name first, so what the latest version had wins over what an older one left (nothing present is ever replaced).
            for (name in LEGACY_INTERNAL_DIRS.reversed()) {
                val old = File(root, name)
                try {
                    if (!old.isDirectory) continue
                    if (!new.exists() && old.renameTo(new)) continue
                    if (!new.isDirectory && !new.mkdirs()) { allGone = false; continue }
                    mergeInto(old, new, 0)
                    if (old.listFiles().isNullOrEmpty()) old.delete()
                } catch (_: Exception) {
                    // Keep going with what is there; the next start tries again.
                }
                if (old.exists()) allGone = false
            }
            return allGone
        }

        /** Moves what is in [from] into [to] without replacing anything: a folder present on both sides is merged, a file present on both stays put. */
        private fun mergeInto(from: File, to: File, depth: Int) {
            if (depth > 12) return
            for (child in from.listFiles().orEmpty()) {
                val target = File(to, child.name)
                when {
                    !target.exists() -> child.renameTo(target)
                    child.isDirectory && target.isDirectory -> {
                        mergeInto(child, target, depth + 1)
                        if (child.listFiles().isNullOrEmpty()) child.delete()
                    }
                }
            }
        }
        fun isPartial(name: String) = name.endsWith(PARTIAL_SUFFIX)

        /** A file or folder name that is safe on every volume: no separators, no control characters, not "." or "..", 255 bytes at most. */
        fun checkName(name: String) {
            val bad = name.isBlank() || name == "." || name == ".." || name.any { it == '/' || it == '\u0000' || it.isISOControl() } ||
                name.toByteArray(Charsets.UTF_8).size > 255 || name != name.trim('\n')
            if (bad) throw StorageException(StorageException.Kind.INVALID, "That name can't be used")
        }
    }
}
