package com.personalserver.app.vault

import com.personalserver.app.storage.Capabilities
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.OfflineState
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageInfo
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.WriteSession
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The private vault as one more storage: browsed, searched, copied into and out of and opened like the others, but everything in it is
 * encrypted at rest (names too) and it answers only while the vault is unlocked. Moving a file in from any storage is the normal Move,
 * which reads the source, writes it encrypted here and removes the original.
 */
class VaultProvider(private val session: VaultSession, override val label: String = "Private vault") : StorageProvider {
    companion object {
        const val ID = "vault"

        /** No streaming (the player would need a plain address) and no offline pinning: the vault is already on this phone. */
        val CAPABILITIES: Capabilities = Capabilities.of(Capability.READ, Capability.WRITE, Capability.CREATE, Capability.RENAME, Capability.DELETE, Capability.MOVE, Capability.SEARCH)
    }

    override val id: String = ID
    override val kind: LocationKind = LocationKind.VAULT
    override val rootId: String = VaultIndex.ROOT

    private val store get() = session.store

    private fun item(n: VaultNode, index: VaultIndex): StorageItem = StorageItem(
        storageId = ID, itemId = n.id, parentId = if (n.id == VaultIndex.ROOT) null else n.parentId,
        name = if (n.id == VaultIndex.ROOT) label else n.name, isDirectory = n.isDir,
        size = if (n.isDir) -1L else n.size, modifiedAt = n.modifiedAt, capabilities = CAPABILITIES,
        isHidden = false, offlineState = OfflineState.LOCAL, isVirtual = true
    )

    private fun checkName(name: String) {
        if (name.isBlank() || name.length > 255 || name.contains('/') || name == "." || name == "..") throw StorageException(StorageException.Kind.INVALID, "That name can't be used")
    }

    /** The vault itself, which is only a name and what it allows, so it can be listed among the storages (and offered as a destination) while it is locked. */
    private fun root(): StorageItem = StorageItem(
        storageId = ID, itemId = VaultIndex.ROOT, parentId = null, name = label, isDirectory = true, size = -1L, modifiedAt = 0L,
        capabilities = CAPABILITIES, isHidden = false, offlineState = OfflineState.LOCAL, isVirtual = true
    )

    override fun getItem(itemId: String): StorageItem? =
        if (itemId == VaultIndex.ROOT) root() else session.read { index, _ -> index.get(itemId)?.let { item(it, index) } }

    override fun listChildren(parentId: String): List<StorageItem> = session.read { index, _ ->
        val parent = index.get(parentId)
        if (parent == null || !parent.isDir) throw StorageException(StorageException.Kind.NOT_FOUND, "That folder isn't in the vault")
        index.children(parentId).map { item(it, index) }
    }

    override fun childCount(itemId: String): Int = try { session.read { index, _ -> index.childCount(itemId) } } catch (_: StorageException) { -1 }

    override fun info(): StorageInfo? = null

    override fun openRead(itemId: String): InputStream = openRange(itemId, 0L, Long.MAX_VALUE)

    override fun openRange(itemId: String, offset: Long, length: Long): InputStream = session.read { index, master ->
        val node = index.get(itemId) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "That file isn't in the vault")
        if (node.isDir) throw StorageException(StorageException.Kind.INVALID, "That is a folder")
        try { VaultBlob.reader(store.blobFile(node.id), VaultCrypto.fileKey(master, node.id), offset, length) }
        catch (e: IOException) { throw StorageException(StorageException.Kind.IO, e.message ?: "The vault file could not be read", e) }
    }

    override fun openWrite(parentId: String, name: String, mime: String?, modifiedAt: Long): WriteSession {
        checkName(name)
        // The id and the key are fixed now; the name only enters the list when the write is committed.
        val (id, key) = session.read { index, master ->
            val parent = index.get(parentId)
            if (parent == null || !parent.isDir) throw StorageException(StorageException.Kind.NOT_FOUND, "Not a folder")
            val fresh = index.newId()
            fresh to VaultCrypto.fileKey(master, fresh)
        }
        val partial = store.pendingBlob(id)
        val writer = try { VaultBlob.Writer(partial, key) } catch (e: IOException) { throw StorageException(StorageException.Kind.IO, e.message ?: "The vault could not be written", e) }
        return object : WriteSession {
            override val stream: OutputStream = writer
            private var done = false
            override fun commit(): StorageItem {
                check(!done); done = true
                try {
                    writer.close()
                    val finished = store.blobFile(id)
                    return session.change { index, _ ->
                        if (index.get(parentId)?.isDir != true) throw StorageException(StorageException.Kind.NOT_FOUND, "Not a folder")
                        if (index.nameTaken(parentId, name)) throw StorageException(StorageException.Kind.EXISTS, "\"$name\" already exists")
                        if (!partial.renameTo(finished)) throw StorageException(StorageException.Kind.IO, "The vault file could not be saved")
                        val node = VaultNode(id, parentId, name, false, writer.written, if (modifiedAt > 0) modifiedAt else System.currentTimeMillis())
                        index.add(node)
                        item(node, index)
                    }
                } catch (e: StorageException) { partial.delete(); throw e }
                catch (e: IOException) { partial.delete(); throw mapDisk(e) }
            }
            override fun abort() { if (done) return; done = true; writer.abort() }
        }
    }

    private fun mapDisk(e: IOException): StorageException =
        if (e.message?.contains("ENOSPC", true) == true || e.message?.contains("No space", true) == true) StorageException(StorageException.Kind.NO_SPACE, "Not enough space on this phone", e)
        else StorageException(StorageException.Kind.IO, e.message ?: "The vault could not be written", e)

    override fun createDirectory(parentId: String, name: String): StorageItem {
        checkName(name)
        return session.change { index, _ ->
            val parent = index.get(parentId)
            if (parent == null || !parent.isDir) throw StorageException(StorageException.Kind.NOT_FOUND, "Not a folder")
            if (index.nameTaken(parentId, name)) throw StorageException(StorageException.Kind.EXISTS, "\"$name\" already exists")
            item(index.add(VaultNode(index.newId(), parentId, name, true, 0L, System.currentTimeMillis())), index)
        }
    }

    override fun rename(itemId: String, newName: String): StorageItem {
        checkName(newName)
        return session.change { index, _ ->
            val node = index.get(itemId)?.takeIf { itemId != VaultIndex.ROOT } ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not in the vault")
            if (index.nameTaken(node.parentId, newName, exceptId = itemId)) throw StorageException(StorageException.Kind.EXISTS, "\"$newName\" already exists")
            item(index.rename(itemId, newName), index)
        }
    }

    override fun delete(itemId: String) {
        if (itemId == VaultIndex.ROOT) throw StorageException(StorageException.Kind.INVALID, "The vault itself can't be deleted here")
        val files = session.change { index, _ -> index.remove(itemId) }
        // The names are gone from the list first; the encrypted data follows. A crash in between leaves unreachable data, never a name without data.
        store.deleteBlobs(files)
    }

    override fun move(itemId: String, newParentId: String): StorageItem = session.change { index, _ ->
        val node = index.get(itemId)?.takeIf { itemId != VaultIndex.ROOT } ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not in the vault")
        if (index.nameTaken(newParentId, node.name, exceptId = itemId)) throw StorageException(StorageException.Kind.EXISTS, "\"${node.name}\" already exists there")
        try { item(index.move(itemId, newParentId), index) }
        catch (e: IllegalArgumentException) { throw StorageException(StorageException.Kind.INVALID, e.message ?: "Can't move there") }
    }

    override fun search(rootItemId: String, query: String, limit: Int, cancel: CancelToken): List<StorageItem> {
        // Searching is for the screens only: once the person has locked the vault it finds nothing, even while a transfer still holds the key.
        if (!session.isUnlocked) throw StorageException(StorageException.Kind.DENIED, "The private vault is locked")
        return session.read { index, _ -> index.search(rootItemId, query, limit).map { item(it, index) } }
    }

    override fun pathChain(itemId: String): List<StorageItem> = session.read { index, _ -> index.chain(itemId).map { item(it, index) } }
}
