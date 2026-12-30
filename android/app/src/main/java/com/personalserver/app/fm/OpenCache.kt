package com.personalserver.app.fm

import android.content.Context
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider
import java.io.File
import java.security.MessageDigest

/**
 * Local copies of files that do not live on this phone (a Drive file, a file on a paired phone), made so a viewer or another app can
 * read them. Copies sit in the app's cache, are reused while the source has not changed, and are removed after two weeks (or sooner,
 * oldest first, when together they pass [MAX_BYTES]). A file that was opened once can be opened again while its phone is out of reach:
 * [cachedCopy] is what the saved folder views use to tell which files are still on this phone.
 */
object OpenCache {
    private const val DIR = "fm-open"
    private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    private const val MAX_BYTES = 2L * 1024 * 1024 * 1024

    /** One lock per file, so two viewers asking for the same picture at once fetch it once (the second waits and then finds the copy). */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun dirFor(context: Context, storageId: String, itemId: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("$storageId\n$itemId".toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, DIR), digest)
    }

    /** The copy of [item] made earlier, if it is still here and complete. Never touches the network; the source's date is not compared. */
    fun cachedCopy(context: Context, storageId: String, item: StorageItem): File? {
        if (item.isDirectory) return null
        // A file the person saved offline counts first: it is never removed by the clean-up below.
        AppServices.get(context).offline.fileFor(storageId, item.itemId)?.let { return it }
        val f = File(dirFor(context, storageId, item.itemId), item.name)
        return f.takeIf { it.isFile && (item.size < 0 || it.length() == item.size) }
    }

    /** Returns a readable local file for [item], copying it first when needed. Blocking; call off the main thread. */
    fun materialize(context: Context, provider: StorageProvider, item: StorageItem, cancel: CancelToken, progress: (Long) -> Unit = {}): File {
        if (item.isDirectory) throw StorageException(StorageException.Kind.INVALID, "That is a folder")
        val offline = AppServices.get(context).offline
        offline.currentFor(provider.id, item)?.let { return it }
        val dir = dirFor(context, provider.id, item.itemId)
        val target = File(dir, item.name)
        synchronized(locks.getOrPut(target.path) { Any() }) {
            if (target.isFile && item.size >= 0 && target.length() == item.size && (item.modifiedAt <= 0 || target.lastModified() >= item.modifiedAt)) return target
            dir.mkdirs()
            val partial = File(dir, item.name + ".part")
            try {
                // A Drive file or a file of another phone is read through ResumableInput: a short break in the connection is waited out and
                // the copy continues from the same byte, so a file that was nearly there does not fail on a bad moment.
                val services = AppServices.get(context)
                com.personalserver.app.storage.FileOps.openSource(provider, item, cancel, services.network, com.personalserver.app.storage.RetryPolicy.SHORT).use { input ->
                    partial.outputStream().use { out ->
                        val buf = ByteArray(256 * 1024)
                        var total = 0L
                        while (true) {
                            cancel.check()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                            progress(total)
                        }
                    }
                }
                if (target.exists()) target.delete()
                if (!partial.renameTo(target)) throw StorageException(StorageException.Kind.IO, "Couldn't save a local copy")
                if (item.modifiedAt > 0) target.setLastModified(item.modifiedAt)
                return target
            } catch (e: Throwable) {
                partial.delete()
                // The source cannot be reached but a copy was saved offline (maybe of an older version): that is what opens.
                if (e is StorageException && (e.kind == StorageException.Kind.OFFLINE || e.kind == StorageException.Kind.IO || e.kind == StorageException.Kind.DENIED)) {
                    offline.fileFor(provider.id, item.itemId)?.let { return it }
                }
                throw e
            }
        }
    }

    /** Bytes the temporary copies use right now (shown in Settings). */
    fun size(context: Context): Long = File(context.cacheDir, DIR).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Removes every temporary copy (Settings, "Clear temporary files"). Best effort. */
    fun clear(context: Context) { File(context.cacheDir, DIR).deleteRecursively() }

    /** Deletes copies older than [MAX_AGE_MS], then the oldest ones while the rest is over [MAX_BYTES]. Best effort. */
    fun cleanup(context: Context, now: Long = System.currentTimeMillis()) {
        val root = File(context.cacheDir, DIR)
        val kept = ArrayList<Pair<File, Long>>()
        root.listFiles()?.forEach { dir ->
            val newest = dir.listFiles()?.maxOfOrNull { it.lastModified() } ?: 0L
            val used = maxOf(newest, dir.lastModified())
            if (now - used > MAX_AGE_MS) dir.deleteRecursively() else kept += dir to used
        }
        var total = kept.sumOf { (d, _) -> d.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
        for ((dir, _) in kept.sortedBy { it.second }) {
            if (total <= MAX_BYTES) break
            total -= dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            dir.deleteRecursively()
        }
    }
}
