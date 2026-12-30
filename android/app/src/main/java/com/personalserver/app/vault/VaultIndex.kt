package com.personalserver.app.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.SecureRandom

/** One file or folder of the vault. Files keep their bytes in `blobs/<id>.bin`; folders exist only here. */
class VaultNode(val id: String, val parentId: String, val name: String, val isDir: Boolean, val size: Long, val modifiedAt: Long) {
    fun copy(parentId: String = this.parentId, name: String = this.name, size: Long = this.size, modifiedAt: Long = this.modifiedAt) =
        VaultNode(id, parentId, name, isDir, size, modifiedAt)
}

/**
 * The names, folders, sizes and dates of what is in the vault. It lives in memory while the vault is unlocked and is stored encrypted,
 * so even the file names are not readable from the phone's storage. Not thread-safe: the owner ([VaultSession]) serialises access.
 */
class VaultIndex {
    companion object {
        const val ROOT = "root"
        private const val MAGIC = 0x55564931 // "UVI1"
        private val random = SecureRandom()

        fun parse(bytes: ByteArray): VaultIndex {
            val index = VaultIndex()
            try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readInt() != MAGIC) throw IOException("Not a vault index")
                    val count = input.readInt()
                    if (count < 0 || count > 2_000_000) throw IOException("Bad vault index")
                    repeat(count) {
                        val id = input.readUTF(); val parent = input.readUTF(); val name = input.readUTF()
                        val dir = input.readBoolean(); val size = input.readLong(); val modified = input.readLong()
                        index.nodes[id] = VaultNode(id, parent, name, dir, size, modified)
                    }
                }
            } catch (e: IOException) { throw e } catch (e: Exception) { throw IOException("Bad vault index", e) }
            return index
        }
    }

    private val nodes = LinkedHashMap<String, VaultNode>()
    private val rootNode = VaultNode(ROOT, "", "", true, 0L, 0L)

    val count: Int get() = nodes.size

    fun newId(): String {
        while (true) {
            val bytes = ByteArray(12).also { random.nextBytes(it) }
            val id = bytes.joinToString("") { "%02x".format(it) }
            if (id !in nodes) return id
        }
    }

    fun get(id: String): VaultNode? = if (id == ROOT) rootNode else nodes[id]

    fun children(parentId: String): List<VaultNode> = nodes.values.filter { it.parentId == parentId }

    /** True when [parentId] already holds something called [name] (names are compared ignoring case, so "A.txt" and "a.txt" never sit together). */
    fun nameTaken(parentId: String, name: String, exceptId: String? = null): Boolean =
        nodes.values.any { it.parentId == parentId && it.id != exceptId && it.name.equals(name, ignoreCase = true) }

    /** [name] if it is free in [parentId], otherwise "name (1).ext", "name (2).ext" and so on. */
    fun uniqueName(parentId: String, name: String): String {
        if (!nameTaken(parentId, name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot); val ext = name.substring(dot)
        var n = 1
        while (nameTaken(parentId, "$base ($n)$ext")) n++
        return "$base ($n)$ext"
    }

    fun add(node: VaultNode): VaultNode {
        require(get(node.parentId)?.isDir == true) { "The parent folder does not exist" }
        nodes[node.id] = node
        return node
    }

    fun replace(node: VaultNode) { if (node.id in nodes) nodes[node.id] = node }

    fun rename(id: String, newName: String): VaultNode {
        val node = nodes[id] ?: throw IllegalArgumentException("Unknown item")
        return node.copy(name = newName).also { nodes[id] = it }
    }

    /** Moves [id] under [newParent]. A folder cannot go into itself or into something inside itself. */
    fun move(id: String, newParent: String): VaultNode {
        val node = nodes[id] ?: throw IllegalArgumentException("Unknown item")
        require(get(newParent)?.isDir == true) { "The destination folder does not exist" }
        require(!isInside(newParent, id)) { "A folder cannot be moved into itself" }
        return node.copy(parentId = newParent).also { nodes[id] = it }
    }

    /** Whether [id] is [ancestor] or somewhere below it (everything is inside the root). */
    fun isInside(id: String, ancestor: String): Boolean {
        var current: String? = id
        var guard = 0
        while (current != null && guard++ < 10_000) {
            if (current == ancestor) return true
            if (current == ROOT) return false
            current = nodes[current]?.parentId
        }
        return false
    }

    /** Removes [id] and everything below it. Returns the ids of the removed FILES, whose encrypted data the caller then deletes. */
    fun remove(id: String): List<String> {
        val node = nodes[id] ?: return emptyList()
        val files = ArrayList<String>()
        fun walk(n: VaultNode) {
            if (n.isDir) children(n.id).forEach { walk(it) } else files += n.id
            nodes.remove(n.id)
        }
        walk(node)
        return files
    }

    /** The folders from the root down to [id], root first (the root itself is included). */
    fun chain(id: String): List<VaultNode> {
        val out = ArrayList<VaultNode>()
        var current = get(id)
        var guard = 0
        while (current != null && guard++ < 10_000) {
            out += current
            if (current.id == ROOT) break
            current = get(current.parentId)
        }
        return out.reversed()
    }

    fun search(rootId: String, query: String, limit: Int): List<VaultNode> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return nodes.values.filter { it.name.lowercase().contains(q) && isInside(it.parentId, rootId) }.take(limit)
    }

    fun totalBytes(): Long = nodes.values.filter { !it.isDir }.sumOf { it.size.coerceAtLeast(0) }
    fun fileCount(): Int = nodes.values.count { !it.isDir }

    /** Number of entries directly in [parentId]. */
    fun childCount(parentId: String): Int = nodes.values.count { it.parentId == parentId }

    fun serialize(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(nodes.size)
            for (n in nodes.values) {
                out.writeUTF(n.id); out.writeUTF(n.parentId); out.writeUTF(n.name)
                out.writeBoolean(n.isDir); out.writeLong(n.size); out.writeLong(n.modifiedAt)
            }
        }
        return bytes.toByteArray()
    }
}
