package com.personalserver.app.commonstorage

import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.Capabilities
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageInfo
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.WriteSession
import java.io.InputStream

/**
 * Common Storage as a location: the replica folder, shown like any folder, with each item's sync state. Changes made here are picked up
 * by the engine (a scan) and travel to the other devices; Delete goes through the recycle bin, never straight to nothing.
 */
class CommonStorageProvider(
    private val engine: CommonEngine,
    private val activePeers: () -> Set<String>,
    /** Called after a change made through this provider, so a sync can be scheduled. */
    private val onChanged: () -> Unit = {},
    spaceOf: (java.io.File) -> StorageInfo? = { f -> StorageInfo(f.totalSpace, f.usableSpace) }
) : StorageProvider {

    private val local = LocalStorageProvider(ID, "Common Storage", LocationKind.COMMON, engine.root, spaceOf)
    override val id: String = ID
    override val label: String = "Common Storage"
    override val kind = LocationKind.COMMON
    override val rootId: String = local.rootId

    private fun rel(item: StorageItem) = item.itemId.removePrefix(local.rootId).trimStart('/')

    private fun decorate(item: StorageItem): StorageItem {
        val r = rel(item)
        val state = if (r.isEmpty()) com.personalserver.app.storage.SyncState.NONE else engine.stateOf(r, activePeers())
        return item.copy(syncState = state, sourceLabel = "Common Storage", capabilities = if (item.capabilities.has(com.personalserver.app.storage.Capability.WRITE)) Capabilities.FULL else item.capabilities)
    }

    private fun hidden(item: StorageItem) = rel(item).substringBefore('/') == CommonEngine.PARTIAL_DIR || item.name.endsWith(".uvpartial")

    override fun getItem(itemId: String): StorageItem? = local.getItem(itemId)?.takeUnless(::hidden)?.let(::decorate)
    override fun listChildren(parentId: String): List<StorageItem> = local.listChildren(parentId).filterNot(::hidden).map(::decorate)
    override fun childCount(itemId: String): Int = local.childCount(itemId)
    override fun info(): StorageInfo? = local.info()
    override fun openRead(itemId: String): InputStream = local.openRead(itemId)
    override fun openRange(itemId: String, offset: Long, length: Long): InputStream = local.openRange(itemId, offset, length)
    override fun pathChain(itemId: String): List<StorageItem> = local.pathChain(itemId).map(::decorate)
    override fun localFile(itemId: String): java.io.File? = local.localFile(itemId)

    override fun openWrite(parentId: String, name: String, mime: String?, modifiedAt: Long): WriteSession {
        val inner = local.openWrite(parentId, name, mime, modifiedAt)
        return object : WriteSession {
            override val stream = inner.stream
            override fun commit(): StorageItem = decorate(inner.commit()).also { engine.scan(); onChanged() }
            override fun abort() = inner.abort()
        }
    }

    override fun createDirectory(parentId: String, name: String): StorageItem = decorate(local.createDirectory(parentId, name)).also { engine.scan(); onChanged() }
    override fun rename(itemId: String, newName: String): StorageItem = decorate(local.rename(itemId, newName)).also { engine.scan(); onChanged() }
    override fun move(itemId: String, newParentId: String): StorageItem = decorate(local.move(itemId, newParentId)).also { engine.scan(); onChanged() }

    /** Delete keeps the item in the recycle bin for 30 days on every device that applies it. */
    override fun delete(itemId: String) { engine.deleteToBin(rel(local.getItem(itemId) ?: return)); onChanged() }

    override fun search(rootItemId: String, query: String, limit: Int, cancel: CancelToken): List<StorageItem> =
        local.search(rootItemId, query, limit, cancel).filterNot(::hidden).map(::decorate)

    companion object { const val ID = "common" }
}
