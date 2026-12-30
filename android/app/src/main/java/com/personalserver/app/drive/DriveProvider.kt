package com.personalserver.app.drive

import com.personalserver.app.FileClassifier
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.Capabilities
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.LimitedInput
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.OfflineState
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageInfo
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.WriteSession
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Where files kept for offline use live. The provider only asks "is there a copy of this item?" and says "keep this" / "forget this". */
interface PinStore {
    fun file(accountId: String, fileId: String): File?
    fun newFile(accountId: String, fileId: String, name: String): File
    fun commit(accountId: String, fileId: String, file: File, remoteModifiedAt: Long)
    fun remove(accountId: String, fileId: String)
    fun remoteModifiedAt(accountId: String, fileId: String): Long
}

/** Google Docs, Sheets, Slides and Drawings are not files: they are exported to an Office format (or PDF) when opened. */
object DriveExport {
    class Target(val mime: String, val extension: String)
    private val targets = mapOf(
        "application/vnd.google-apps.document" to Target("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
        "application/vnd.google-apps.spreadsheet" to Target("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
        "application/vnd.google-apps.presentation" to Target("application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx"),
        "application/vnd.google-apps.drawing" to Target("application/pdf", "pdf")
    )
    fun targetFor(mime: String): Target? = targets[mime]
    fun displayName(name: String, mime: String): String {
        val t = targets[mime] ?: return name
        return if (name.endsWith("." + t.extension, ignoreCase = true)) name else "$name.${t.extension}"
    }
}

/**
 * One Google account's Drive as a storage location. Ids are Drive file ids ("root" is My Drive). Folder listings are kept for a minute
 * and served from that copy when Drive cannot be reached, so browsing does not break on a bad connection. Delete moves to Drive's trash.
 * Files the user chose to keep offline are read from the phone and never from the network.
 */
class DriveProvider(
    private val account: String,
    private val api: DriveApi,
    private val pins: PinStore?,
    private val tempDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheTtlMs: Long = 60_000L
) : StorageProvider {

    override val id: String = idFor(account)
    /** The account's address: with several Google accounts added, that is what tells the storages apart ("Google Drive" is the kind, shown under it). */
    override val label: String = account
    override val kind = LocationKind.DRIVE
    override val rootId: String = ROOT
    override val resumable: Boolean get() = true

    private class Cached(val at: Long, val files: List<DriveFile>)
    private val listings = ConcurrentHashMap<String, Cached>()
    private val meta = ConcurrentHashMap<String, DriveFile>()

    /**
     * Drive's own id of the top folder. "root" is only another name for it: Drive answers to both, but reports the real id as the parent of every
     * top-level file and as the id of the folder itself. Without knowing it, the top of My Drive showed up as a second "My Drive" in the path
     * and Back stopped there once more on its way out. Null until it has been learned (one request, kept); unknown while Drive cannot be reached.
     */
    @Volatile private var topId: String? = null
    @Volatile private var topAsked = false

    private fun isRoot(id: String?) = id == null || id == ROOT || id == topId

    /** The id a listing is kept under: the real id of the top folder and "root" are one place. */
    private fun key(id: String) = if (isRoot(id)) ROOT else id

    private fun learnTop() {
        if (topAsked) return
        val real = try { api.get(ROOT).id } catch (_: StorageException) { return }
        topAsked = true
        if (real.isNotEmpty() && real != ROOT) topId = real
    }

    private fun caps(f: DriveFile): Capabilities {
        var c = Capabilities.of(Capability.READ, Capability.SEARCH)
        if (!f.isGoogleDoc && !f.isFolder) c += Capability.STREAM
        if (f.canEdit && f.canAddChildren) c = c + Capability.WRITE + Capability.CREATE
        if (f.canRename) c += Capability.RENAME
        if (f.canDelete) c = c + Capability.DELETE + Capability.MOVE
        return c
    }

    private fun item(f: DriveFile, parent: String?): StorageItem {
        meta[f.id] = f
        val name = DriveExport.displayName(f.name, f.mimeType)
        val pinned = !f.isFolder && pins?.file(account, f.id) != null
        return StorageItem(
            storageId = id, itemId = f.id, parentId = (parent ?: f.parents.firstOrNull())?.let { key(it) }, name = name, isDirectory = f.isFolder,
            size = if (f.isFolder || f.isGoogleDoc) -1L else f.size, modifiedAt = f.modifiedAt,
            mime = if (f.isFolder) null else DriveExport.targetFor(f.mimeType)?.mime ?: f.mimeType.takeUnless { it == "application/octet-stream" } ?: FileClassifier.mimeForName(name),
            isHidden = false, capabilities = caps(f), relativePath = null, revision = f.md5 ?: f.modifiedAt.toString(),
            offlineState = if (pinned) OfflineState.PINNED else OfflineState.REMOTE_ONLY, sourceLabel = label, isVirtual = true
        )
    }

    private fun rootItem() = StorageItem(id, ROOT, null, ROOT_NAME, true, capabilities = Capabilities.FULL - Capability.DELETE - Capability.RENAME - Capability.MOVE,
        offlineState = OfflineState.REMOTE_ONLY, sourceLabel = label, isVirtual = true)

    override fun getItem(itemId: String): StorageItem? {
        if (isRoot(itemId)) return rootItem()
        return try { item(fetch(itemId), null) } catch (e: StorageException) { if (e.kind == StorageException.Kind.NOT_FOUND) null else throw e }
    }

    private fun fetch(itemId: String): DriveFile = meta[itemId] ?: api.get(itemId).also { meta[itemId] = it }

    override fun listChildren(parentId: String): List<StorageItem> {
        val parent = key(parentId)
        val cached = listings[parent]
        if (cached != null && clock() - cached.at < cacheTtlMs) return cached.files.map { item(it, parent) }
        return try {
            val files = api.listAll(parent)
            listings[parent] = Cached(clock(), files)
            files.map { item(it, parent) }
        } catch (e: StorageException) {
            // No connection: show the last listing rather than an error, if there is one.
            if (e.kind == StorageException.Kind.OFFLINE && cached != null) cached.files.map { item(it, parent) } else throw e
        }
    }

    override fun thumbnail(itemId: String, maxPx: Int): ByteArray? {
        val f = try { fetch(itemId) } catch (_: StorageException) { return null }
        val link = f.thumbnailLink ?: return null
        api.thumbnail(link, maxPx)?.let { return it }
        // The link is short-lived: one more try with a fresh one before giving up.
        val fresh = try { api.get(itemId).also { meta[itemId] = it } } catch (_: StorageException) { return null }
        return fresh.thumbnailLink?.takeIf { it != link }?.let { api.thumbnail(it, maxPx) }
    }

    override fun info(): StorageInfo? = try {
        val a = api.about()
        StorageInfo(if (a.limit > 0) a.limit else -1L, if (a.limit > 0) (a.limit - a.usage).coerceAtLeast(0) else -1L, a.email)
    } catch (e: StorageException) { null }

    /** The account's address and quota, for the Home card. */
    fun about(): DriveAbout = api.about()

    override fun openRead(itemId: String): InputStream = openRange(itemId, 0, Long.MAX_VALUE)

    override fun openRange(itemId: String, offset: Long, length: Long): InputStream {
        val f = fetch(itemId)
        if (f.isFolder) throw StorageException(StorageException.Kind.INVALID, "That is a folder")
        pins?.file(account, itemId)?.let { local ->
            // A kept copy is used while it is current, or whenever Drive cannot be reached.
            val fresh = pins.remoteModifiedAt(account, itemId) >= f.modifiedAt
            if (fresh || !reachable()) return LimitedInput(local.inputStream().also { skip(it, offset) }, length)
        }
        DriveExport.targetFor(f.mimeType)?.let { t -> return LimitedInput(skipped(api.export(itemId, t.mime), offset), length) }
        if (f.isGoogleDoc) throw StorageException(StorageException.Kind.UNSUPPORTED, "This kind of Google file can't be opened here")
        return api.download(itemId, offset, if (length == Long.MAX_VALUE) null else length)
    }

    private fun skipped(input: InputStream, offset: Long): InputStream { skip(input, offset); return input }
    private fun skip(input: InputStream, offset: Long) { var left = offset; while (left > 0) { val n = input.skip(left); if (n <= 0) break; left -= n } }
    private fun reachable(): Boolean = try { api.about(); true } catch (_: StorageException) { false }

    // ---- Keep offline ------------------------------------------------------------------------------------

    /** Downloads [itemId] into the offline store. Returns the local file. Blocking. */
    fun pin(itemId: String, cancel: CancelToken, progress: (Long) -> Unit = {}): File {
        val store = pins ?: throw StorageException(StorageException.Kind.UNSUPPORTED, "Keeping files offline is not available")
        val f = fetch(itemId)
        if (f.isFolder) throw StorageException(StorageException.Kind.UNSUPPORTED, "Only files can be kept offline")
        val target = store.newFile(account, itemId, DriveExport.displayName(f.name, f.mimeType))
        var done = 0L
        try {
            (DriveExport.targetFor(f.mimeType)?.let { api.export(itemId, it.mime) } ?: api.download(itemId)).use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancel.cancelled) throw StorageException(StorageException.Kind.CANCELLED, "Cancelled")
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n; progress(done)
                    }
                }
            }
            store.commit(account, itemId, target, f.modifiedAt)
            listings.clear()
            return store.file(account, itemId) ?: target
        } catch (e: Exception) { target.delete(); throw e }
    }

    fun unpin(itemId: String) { pins?.remove(account, itemId); listings.clear() }

    // ---- Changes -----------------------------------------------------------------------------------------

    override fun openWrite(parentId: String, name: String, mime: String?, modifiedAt: Long): WriteSession {
        tempDir.mkdirs()
        val temp = File(tempDir, "upload-" + UUID.randomUUID() + ".tmp")
        val out = temp.outputStream().buffered()
        return object : WriteSession {
            override val stream: OutputStream = out
            override fun commit(): StorageItem {
                out.close()
                try {
                    val uploaded = api.upload(parentId, name, mime ?: FileClassifier.mimeForName(name), temp, modifiedAt)
                    listings.remove(key(parentId))
                    return item(uploaded, parentId)
                } finally { temp.delete() }
            }
            override fun abort() { runCatching { out.close() }; temp.delete() }
        }
    }

    override fun createDirectory(parentId: String, name: String): StorageItem =
        item(api.createFolder(parentId, name), parentId).also { listings.remove(key(parentId)) }

    override fun rename(itemId: String, newName: String): StorageItem {
        val f = fetch(itemId)
        val updated = api.rename(itemId, newName)
        f.parents.forEach { listings.remove(key(it)) }
        return item(updated, null)
    }

    override fun delete(itemId: String) {
        val f = fetch(itemId)
        api.trash(itemId)
        meta.remove(itemId); pins?.remove(account, itemId)
        f.parents.forEach { listings.remove(key(it)) }
    }

    override fun move(itemId: String, newParentId: String): StorageItem {
        val f = fetch(itemId)
        val from = f.parents.firstOrNull() ?: throw StorageException(StorageException.Kind.UNSUPPORTED, "This item can't be moved")
        val updated = api.move(itemId, from, newParentId)
        listings.remove(key(from)); listings.remove(key(newParentId))
        return item(updated, newParentId)
    }

    override fun search(rootItemId: String, query: String, limit: Int, cancel: CancelToken): List<StorageItem> {
        val out = ArrayList<StorageItem>(); var token: String? = null
        do {
            if (cancel.cancelled) break
            val page = api.search(query, token, minOf(100, limit))
            out += page.files.map { item(it, null) }; token = page.next
        } while (token != null && out.size < limit)
        return out.take(limit)
    }

    override fun pathChain(itemId: String): List<StorageItem> {
        val chain = ArrayList<StorageItem>()
        if (!isRoot(itemId)) learnTop()
        var cur: String? = itemId
        var guard = 0
        while (cur != null && !isRoot(cur) && guard++ < 64) {
            val f = try { fetch(cur) } catch (e: StorageException) { break }
            // The top folder under its real id is the root item added below, not one more folder of the path. When Drive could not be asked for
            // that id (no connection), it is the one folder without a parent that Drive calls "My Drive".
            if (f.isFolder && f.parents.isEmpty() && (f.id == topId || (topId == null && f.name == ROOT_NAME))) break
            chain += item(f, null)
            cur = f.parents.firstOrNull()
        }
        chain += rootItem()
        return chain.reversed()
    }

    /** Forgets cached listings (pull to refresh). */
    fun refresh() { listings.clear(); meta.clear() }

    companion object {
        const val ROOT = "root"
        /** What Drive calls the top folder. */
        const val ROOT_NAME = "My Drive"

        /**
         * A path saved by an earlier version, where the real top folder follows the root item under the same name ("My Drive > My Drive > Docs"),
         * without the repeated first step. Any other path is returned as it is.
         */
        fun cleanChain(chain: List<StorageItem>): List<StorageItem> {
            if (chain.size >= 2 && chain[0].itemId == ROOT && chain[1].itemId != ROOT && chain[1].isDirectory && chain[1].name == chain[0].name) {
                return listOf(chain[0]) + chain.drop(2)
            }
            return chain
        }
        const val PREFIX = "drive:"
        fun idFor(account: String) = PREFIX + account.lowercase()
    }
}
