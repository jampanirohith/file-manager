package com.personalserver.app.fm

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.personalserver.app.FileClassifier
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.StorageItem
import java.io.FileNotFoundException

/**
 * Hands the viewers a file that lives on another phone or in Drive as if it were an ordinary file of this phone.
 *
 * A picture opened from another device used to open alone, because a viewer can only step through addresses it was given and a file
 * that is not on this phone has no address until it has been copied. Now every picture of the folder gets an address here at once, and a
 * picture is fetched (once, into the same temporary copies [OpenCache] keeps) at the moment a viewer actually opens it, which happens on
 * the viewer's own worker thread. The pictures next to the one on screen are asked for ahead of time by the viewer, so swiping is smooth.
 *
 * The address carries everything needed to find the file again: the location, the file's id there, its name, size and date. It is
 * readable only by this app (and by apps the viewers hand it to for Share or Open with, through a one-time grant).
 */
class RemoteContentProvider : ContentProvider() {

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = FileClassifier.mimeForName(nameOf(uri))

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection?.takeIf { it.isNotEmpty() } ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(arrayOf(*columns))
        cursor.addRow(columns.map { c ->
            when (c) {
                OpenableColumns.DISPLAY_NAME -> nameOf(uri)
                OpenableColumns.SIZE -> sizeOf(uri).takeIf { it >= 0 }
                else -> null
            }
        })
        return cursor
    }

    /** Copies the file here if it has not been copied yet (this blocks the calling binder thread until it is done) and opens the copy. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("This file can only be read")
        val context = context ?: throw FileNotFoundException("Not ready")
        val file = try { local(context, uri) } catch (e: Exception) { throw FileNotFoundException(e.message ?: "The file could not be fetched") }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Read only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read only")

    companion object {
        const val SUFFIX = ".remote"

        fun authority(context: Context) = context.packageName + SUFFIX

        fun nameOf(uri: Uri): String = uri.lastPathSegment.orEmpty()
        fun sizeOf(uri: Uri): Long = uri.getQueryParameter("s")?.toLongOrNull() ?: -1L

        /** True for an address made by [uriFor]. */
        fun isRemote(uri: Uri): Boolean = uri.scheme == "content" && uri.authority?.endsWith(SUFFIX) == true

        /** The address of [item] (a file of a paired device or Drive account) as the viewers will receive it. */
        fun uriFor(context: Context, item: StorageItem): Uri = Uri.Builder()
            .scheme("content").authority(authority(context))
            .appendPath("f").appendPath(item.name)
            .appendQueryParameter("p", item.storageId)
            .appendQueryParameter("i", item.itemId)
            .appendQueryParameter("s", item.size.toString())
            .appendQueryParameter("m", item.modifiedAt.toString())
            .build()

        /** The local copy of the file [uri] stands for, fetched if needed. Blocking: call off the main thread. */
        fun local(context: Context, uri: Uri, cancel: CancelToken = CancelToken(), progress: (Long) -> Unit = {}): java.io.File {
            val storageId = uri.getQueryParameter("p") ?: throw FileNotFoundException("Unknown location")
            val itemId = uri.getQueryParameter("i") ?: throw FileNotFoundException("Unknown file")
            val provider = AppServices.get(context).registry.get(storageId) ?: throw FileNotFoundException("That location isn't available any more")
            val item = StorageItem(storageId, itemId, null, nameOf(uri), false, sizeOf(uri), uri.getQueryParameter("m")?.toLongOrNull() ?: 0L)
            return OpenCache.materialize(context, provider, item, cancel, progress)
        }
    }
}
