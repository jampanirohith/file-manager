package com.personalserver.app.device

import com.personalserver.app.storage.StorageException

/** One storage this phone shows to paired devices: internal storage, an SD card, a USB drive. [key] is the first path segment. */
class HostMount(val key: String, val label: String, val files: HostFiles) {
    companion object {
        /** A path-safe key for a storage id ("phone", "vol:ABCD-1234"): letters, digits, dot, dash and underscore only. */
        fun keyFor(storageId: String): String = storageId.map { if (it.isLetterOrDigit() || it == '.' || it == '_' || it == '-') it else '-' }.joinToString("").ifEmpty { "storage" }
    }
}

/**
 * What a phone with more than one storage (internal storage and an SD card) shows to a paired device: the root lists the storages
 * as folders, and everything below a storage is that storage's own files. Paths start with the storage's key, so a path such as
 * `vol-ABCD-1234/DCIM/Camera` is unambiguous. The list of storages is asked for on every request, because an SD card can be
 * inserted or removed while a session is open. Nothing here can leave a storage: each one answers for its own paths only.
 */
class VolumesHostFiles(private val mounts: () -> List<HostMount>) : HostFiles {

    private class Target(val mount: HostMount?, val rest: String)

    private fun split(path: String): Target {
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return Target(null, "")
        val mount = mounts().firstOrNull { it.key == segments[0] } ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        return Target(mount, segments.drop(1).joinToString("/"))
    }

    private fun top(m: HostMount) = RemoteEntry(m.label, true, -1L, 0L, false, m.key)

    private fun prefixed(m: HostMount, e: RemoteEntry) =
        RemoteEntry(e.name, e.isDirectory, e.size, e.modifiedAt, e.hidden, if (e.path.isEmpty()) m.key else m.key + "/" + e.path)

    override fun list(path: String): List<RemoteEntry> {
        val t = split(path)
        val m = t.mount ?: return mounts().map(::top)
        return m.files.list(t.rest).map { prefixed(m, it) }
    }

    override fun stat(path: String): RemoteEntry {
        val t = split(path)
        val m = t.mount ?: return RemoteEntry("", true, -1L, 0L, false, "")
        return if (t.rest.isEmpty()) top(m) else prefixed(m, m.files.stat(t.rest))
    }

    override fun read(path: String, offset: Long, length: Int): ByteArray {
        val t = split(path)
        val m = t.mount ?: throw StorageException(StorageException.Kind.INVALID, "That is a folder")
        if (t.rest.isEmpty()) throw StorageException(StorageException.Kind.INVALID, "That is a folder")
        return m.files.read(t.rest, offset, length)
    }

    /** The storage's own figures; for the root, every storage added up (the whole phone). Unknown if any storage cannot say. */
    override fun space(path: String): Pair<Long, Long> {
        val t = split(path)
        val m = t.mount
        if (m != null) return m.files.space(t.rest)
        var total = 0L
        var free = 0L
        for (mount in mounts()) {
            val (t1, f1) = try { mount.files.space("") } catch (_: Exception) { -1L to -1L }
            if (t1 < 0 || f1 < 0) return -1L to -1L
            total += t1; free += f1
        }
        return total to free
    }

    override fun search(path: String, query: String, limit: Int): List<RemoteEntry> {
        val t = split(path)
        val m = t.mount
        if (m != null) return m.files.search(t.rest, query, limit).map { prefixed(m, it) }
        val out = ArrayList<RemoteEntry>()
        for (mount in mounts()) {
            if (out.size >= limit) break
            out += try { mount.files.search("", query, limit - out.size).map { prefixed(mount, it) } } catch (_: Exception) { emptyList() }
        }
        return out
    }

    override fun thumbnail(path: String, maxPx: Int): ByteArray? {
        val t = split(path)
        val m = t.mount ?: return null
        return if (t.rest.isEmpty()) null else m.files.thumbnail(t.rest, maxPx)
    }

    // ---- Changes: each one is passed to the storage the path starts with; the list of storages itself can't be changed. ----

    override val canChange: Boolean get() = mounts().any { it.files.canChange }

    /** The root of this phone lists its storages. */
    override fun listsStorages(path: String): Boolean = path.split('/').none { it.isNotEmpty() }

    private fun inside(path: String): Pair<HostMount, String> {
        val t = split(path)
        val m = t.mount
        if (m == null || t.rest.isEmpty()) throw StorageException(StorageException.Kind.INVALID, "A whole storage can't be changed")
        return m to t.rest
    }

    /** A folder in a storage, where the storage itself (empty rest) is fine: new things can be made in it. */
    private fun folderIn(path: String): Pair<HostMount, String> {
        val t = split(path)
        val m = t.mount ?: throw StorageException(StorageException.Kind.INVALID, "Choose a storage first")
        return m to t.rest
    }

    override fun mkdir(parent: String, name: String): RemoteEntry {
        val (m, rest) = folderIn(parent)
        return prefixed(m, m.files.mkdir(rest, name))
    }

    override fun rename(path: String, newName: String): RemoteEntry {
        val (m, rest) = inside(path)
        return prefixed(m, m.files.rename(rest, newName))
    }

    override fun move(path: String, newParent: String): RemoteEntry {
        val (m, rest) = inside(path)
        val (m2, rest2) = folderIn(newParent)
        // Between two storages a move is a copy and a removal; the asking device does that itself (it is told this is not supported here).
        if (m.key != m2.key) throw StorageException(StorageException.Kind.UNSUPPORTED, "Between storages")
        return prefixed(m, m.files.move(rest, rest2))
    }

    override fun delete(path: String): Boolean {
        val (m, rest) = inside(path)
        return m.files.delete(rest)
    }

    override fun beginUpload(parent: String, name: String, modifiedAt: Long, size: Long): HostUpload {
        val (m, rest) = folderIn(parent)
        val inner = m.files.beginUpload(rest, name, modifiedAt, size)
        return object : HostUpload {
            override fun write(bytes: ByteArray) = inner.write(bytes)
            override fun commit(): RemoteEntry = prefixed(m, inner.commit())
            override fun abort() = inner.abort()
        }
    }
}
