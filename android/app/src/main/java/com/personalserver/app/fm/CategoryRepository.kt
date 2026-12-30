package com.personalserver.app.fm

import android.content.Context
import android.provider.MediaStore
import com.personalserver.app.FileClassifier
import com.personalserver.app.hub.Diag
import com.personalserver.app.storage.Capabilities
import com.personalserver.app.storage.CategoryIndex
import com.personalserver.app.storage.Categories
import com.personalserver.app.storage.Category
import com.personalserver.app.storage.SortSpec
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageRegistry
import java.io.File

/**
 * Files grouped by kind, read from the system media index (MediaStore) so a count is one query, not a walk over the whole phone.
 * Images, videos and music follow the media permissions; documents, archives, APKs and the rest need All files access.
 * Files the index does not know yet (just created, or in a folder Android does not scan) appear after the next media scan.
 *
 * A query the system refuses is never reported as "nothing found": it is written to Diagnostics and thrown, so the screen can say so.
 */
class CategoryRepository(private val context: Context, private val registry: StorageRegistry) {

    /** The length of a video is a column of the media index from Android 10; before that the list simply has no durations. */
    private val hasDuration = android.os.Build.VERSION.SDK_INT >= 29

    private val projection = arrayOf(
        MediaStore.Files.FileColumns.DATA, MediaStore.Files.FileColumns.DISPLAY_NAME, MediaStore.Files.FileColumns.SIZE,
        MediaStore.Files.FileColumns.DATE_MODIFIED, MediaStore.Files.FileColumns.MIME_TYPE
    ).let { if (hasDuration) it + "duration" else it }

    private val uri get() = MediaStore.Files.getContentUri("external")

    /** How many files the category holds, or -1 when it cannot be counted (no access, or Downloads, which is a folder). */
    fun count(category: Category): Int {
        val sel = Categories.selection(category) ?: return -1
        return try {
            context.contentResolver.query(uri, arrayOf(MediaStore.Files.FileColumns._ID), sel.clause, sel.args.toTypedArray(), null)?.use { it.count } ?: -1
        } catch (e: Exception) { Diag.log("category", "counting ${category.id} failed", e); -1 }
    }

    /**
     * The files of [category], at most [limit], in the order of [sort]. Rows whose file is gone or outside every location are dropped.
     * The query orders by one plain column and the chosen order is applied in memory; if even that is refused the query is tried again
     * without any order. Throws [StorageException] when the system refuses every attempt.
     */
    fun list(category: Category, sort: SortSpec, limit: Int = LIMIT): List<StorageItem> = listRaw(category, limit, verify = true).sortedWith(sort.comparator())

    /**
     * The same rows in the order Android gave them (newest change first), unsorted. With [verify] false no file is looked at: the media
     * index is trusted, which is what makes a gallery of twenty thousand pictures appear in a moment (looking at each file went through
     * Android's file layer one by one and took seconds). A file the index still lists after it was deleted is dropped by the next
     * [verify] pass, which the screens run in the background and apply when it found a difference.
     */
    fun listRaw(category: Category, limit: Int = LIMIT, verify: Boolean = false): List<StorageItem> {
        val sel = Categories.selection(category) ?: return emptyList()
        var failure: Exception? = null
        for (order in listOf<String?>(Categories.QUERY_ORDER, null)) {
            try {
                return read(sel.clause, sel.args, order, limit, verify)
            } catch (e: SecurityException) {
                Diag.log("category", "${category.id}: the system refused the query", e)
                throw StorageException(StorageException.Kind.DENIED, "Access to files hasn't been allowed", e)
            } catch (e: Exception) {
                Diag.log("category", "${category.id}: query failed${if (order == null) "" else ", trying again without an order"}", e)
                failure = e
            }
        }
        throw StorageException(StorageException.Kind.IO, "Android didn't give the list of ${category.label.lowercase()}. Open Settings, Diagnostics for the reason.", failure)
    }

    private fun read(clause: String, args: List<String>, order: String?, limit: Int, verify: Boolean): List<StorageItem> {
        val out = ArrayList<StorageItem>()
        val cursor = context.contentResolver.query(uri, projection, clause, args.toTypedArray(), order)
            ?: throw StorageException(StorageException.Kind.IO, "The media index did not answer")
        cursor.use { c ->
            val iData = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
            val iName = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val iSize = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
            val iDate = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)
            val iMime = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
            val iDuration = if (hasDuration) c.getColumnIndex("duration") else -1
            // One lookup per volume, not one per row: the owners and what each may do are worked out once.
            val owners = registry.all().filterIsInstance<com.personalserver.app.storage.LocalStorageProvider>().sortedByDescending { it.rootId.length }
            val owned = owners.associate { it.id to CategoryIndex.Owner(it.rootId, it.label, it.getItem(it.rootId)?.capabilities ?: Capabilities.READ_ONLY) }
            while (c.moveToNext() && out.size < limit) {
                val path = c.getString(iData) ?: continue
                if (verify && !File(path).isFile) continue
                // A plain text comparison: the media index stores real paths, and asking the file system to resolve every path (what owns() does)
                // went through Android's file layer several times per row, which was most of the time a big category took to appear.
                val owner = owners.firstOrNull { underRoot(path, it.rootId) } ?: continue
                val name = c.getString(iName)?.takeIf { it.isNotBlank() } ?: path.substringAfterLast('/')
                out += CategoryIndex.rebuild(
                    owner.id, owned.getValue(owner.id), path, name, c.getLong(iSize), c.getLong(iDate) * 1000L,
                    c.getString(iMime) ?: FileClassifier.mimeForName(name),
                    if (iDuration >= 0 && !c.isNull(iDuration)) c.getLong(iDuration).coerceAtLeast(0L) else 0L
                )
            }
        }
        return out
    }

    companion object {
        const val LIMIT = 20_000

        /** True when [path] is [root] or lies inside it, by text alone ("/storage/emulated/0/DCIM/a.jpg" is under "/storage/emulated/0", "/storage/emulated/01/a" is not). */
        fun underRoot(path: String, root: String): Boolean {
            if (root.isEmpty() || !path.startsWith(root)) return false
            return path.length == root.length || root.endsWith("/") || path[root.length] == '/'
        }
    }
}
