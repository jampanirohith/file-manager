package com.personalserver.app.fm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.personalserver.app.FileClassifier
import com.personalserver.app.FileType
import com.personalserver.app.hub.Diag
import com.personalserver.app.storage.Categories
import com.personalserver.app.storage.Category
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.ThumbDiskCache
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** A decoded preview and, for an APK, the app's own name and version. */
class Thumb(val bitmap: Bitmap?, val appLabel: String? = null, val appVersion: String? = null)

/**
 * Pictures and video frames for the file lists, and app icons for APKs.
 *
 * Files on this phone are decoded here (sampled to the size asked for, three background threads). Pictures and videos on a paired
 * phone are asked for from that phone as small JPEGs, and Drive files from Google's own preview, on two other threads so a slow
 * network never holds up local files. Every remote picture is saved on disk, so the second visit is instant and a folder still shows
 * its pictures when that phone is out of reach. A location that fails to answer is left alone for half a minute instead of being
 * asked again for every row.
 */
class ThumbLoader(context: Context, private val lookup: (String) -> StorageProvider?) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    // The picture that was asked for last is the one on screen: a fast scroll must not wait for the rows it has already left behind.
    // The pictures a screen is waiting for are made at the usual "background" priority (as image loaders do); at the lowest priority they were
    // starved by the very scrolling they were made for, and a grid filled in slowly. Only the work done ahead of time (below) runs at the lowest.
    private val pool = newestFirst(Runtime.getRuntime().availableProcessors().coerceIn(2, 4), "uv-thumbs", Thread.NORM_PRIORITY - 1)
    private val remotePool = newestFirst(2, "uv-thumbs-remote", Thread.NORM_PRIORITY - 1)
    /** Makes the pictures a screen is likely to need next while the phone is idle (see [warm]); one thread, lowest priority. */
    private val warmPool = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-thumbs-warm", Thread.MIN_PRIORITY))
    @Volatile private var warmGeneration = 0
    private val disk = ThumbDiskCache(File(appContext.cacheDir, "fm-thumbs"))
    private val resting = ConcurrentHashMap<String, Long>()
    // An eighth of the memory an app may use, the size Android's own guide for bitmap caches gives; a bigger one keeps a few screens of
    // pictures, so scrolling back up does not decode them again.
    private val cache = object : LruCache<String, Thumb>((Runtime.getRuntime().maxMemory() / 8).toInt().coerceIn(8 * 1024 * 1024, 64 * 1024 * 1024)) {
        override fun sizeOf(key: String, value: Thumb) = (value.bitmap?.byteCount ?: 64) + 64
    }

    /** Whether [item] can have a preview at all: a picture, a video or the cover of a song anywhere, an APK on this phone, a Drive file Google made a preview of. */
    fun wantsThumb(item: StorageItem): Boolean {
        if (item.isDirectory) return false
        val provider = lookup(item.storageId) ?: return false
        val type = FileClassifier.byName(item.name)
        val visual = (type == FileType.IMAGE && !item.name.endsWith(".svg", true)) || type == FileType.VIDEO
        val song = type == FileType.AUDIO
        return when {
            provider.localFile(item.itemId) != null -> visual || song || Categories.of(item.name) == Category.APK
            provider.kind == LocationKind.DEVICE -> visual || song
            provider.kind == LocationKind.DRIVE -> true
            else -> false
        }
    }

    private fun key(item: StorageItem, px: Int) = "${item.storageId}|${item.itemId}|${item.modifiedAt}|${item.size}|$px"

    /** The cached preview, or null. Cheap; safe to call while binding a row. */
    fun peek(item: StorageItem, sizePx: Int): Thumb? = cache.get(key(item, sizePx))

    /** Decodes in the background and calls [onReady] on the main thread, unless [stillWanted] says the row has been reused. */
    fun load(item: StorageItem, sizePx: Int, stillWanted: () -> Boolean, onReady: (Thumb) -> Unit) {
        val k = key(item, sizePx)
        cache.get(k)?.let { onReady(it); return }
        val provider = lookup(item.storageId) ?: return
        val local = provider.localFile(item.itemId)
        val executor = if (local != null) pool else remotePool
        executor.execute {
            if (!stillWanted()) return@execute
            val thumb = try { if (local != null) decodeLocal(item, local, sizePx) else decodeRemote(item, provider, sizePx) } catch (_: Throwable) { Thumb(null) }
            // A failed remote try is not remembered, so the next visit (the phone may be back) tries again.
            if (local != null || thumb.bitmap != null) cache.put(k, thumb)
            // Uploads the pixels to the GPU here, on this thread, so the first frame that shows the picture does not stall on it.
            thumb.bitmap?.prepareToDraw()
            main.post { if (stillWanted()) onReady(thumb) }
        }
    }

    fun clear() { cache.evictAll() }

    /** The cache trims itself when the system is short of memory, so a thumbnail screen never takes the app down with it. */
    fun trimMemory(aggressive: Boolean) { if (aggressive) cache.evictAll() else cache.trimToSize(cache.size() / 2) }

    /** Removes the saved pictures of other phones and of Drive (Settings, "Clear temporary files"). */
    fun clearDisk() { disk.clear() }

    fun diskSize(): Long = disk.size()

    // ---- This phone ---------------------------------------------------------------------------------------

    private fun decodeLocal(item: StorageItem, file: File, sizePx: Int): Thumb = when (FileClassifier.byName(item.name)) {
        FileType.IMAGE -> Thumb(localImage(item, file, sizePx))
        FileType.VIDEO -> Thumb(videoFrame(item, file, sizePx))
        FileType.AUDIO -> Thumb(songArt(item, file, sizePx))
        else -> decodeApk(file.path, sizePx)
    }

    /**
     * A picture of this phone at the size a grid cell needs. The small copy is kept on disk (about 15 kB), so the next visit, and the
     * next start of the app, reads that instead of decoding a 12-megapixel photo again.
     */
    private fun localImage(item: StorageItem, file: File, sizePx: Int): Bitmap? {
        val bucket = ThumbDiskCache.bucket(sizePx)
        val diskKey = imageKey(item, file, bucket)
        disk.get(diskKey)?.let { bytes -> ThumbDecoder.imageBytes(bytes, sizePx)?.let { return it } }
        val full = ThumbDecoder.image(file.path, bucket) ?: return null
        val small = ThumbDecoder.coverScale(full, bucket)
        disk.put(diskKey, ThumbDecoder.jpeg(small, 80))
        return small
    }

    private fun imageKey(item: StorageItem, file: File, bucket: Int) = "img|${file.path}|${item.modifiedAt}|${item.size}|$bucket"
    private fun videoKey(item: StorageItem, file: File, bucket: Int) = "local|${file.path}|${item.modifiedAt}|${item.size}|$bucket"

    /**
     * Makes the pictures of [items] (this phone's pictures and videos) ahead of time and keeps them on disk, newest first, at most
     * [limit] of them and never again for one that is already saved. Runs on a low-priority thread and stops when [stopWarming] is called.
     * Nothing is held in memory: the point is that a screen opened later finds them on disk.
     */
    fun warm(items: List<StorageItem>, sizePx: Int, limit: Int = 240) = warmAll(listOf(items to sizePx), limit)

    /** [warm] for several lists at their own sizes (album covers, then the first rows of the picture grid), sharing one [limit]. */
    fun warmAll(groups: List<Pair<List<StorageItem>, Int>>, limit: Int = 240) {
        val generation = ++warmGeneration
        warmPool.execute {
            var made = 0
            for ((items, sizePx) in groups) for (item in items) {
                if (generation != warmGeneration || made >= limit) return@execute
                try { if (warmOne(item, sizePx)) made++ } catch (_: Throwable) { }
            }
        }
    }

    fun stopWarming() { warmGeneration++ }

    private fun warmOne(item: StorageItem, sizePx: Int): Boolean {
        if (item.isDirectory) return false
        val provider = lookup(item.storageId) ?: return false
        val file = provider.localFile(item.itemId) ?: return false
        val bucket = ThumbDiskCache.bucket(sizePx)
        return when (FileClassifier.byName(item.name)) {
            FileType.IMAGE -> {
                if (item.name.endsWith(".svg", true) || disk.has(imageKey(item, file, bucket))) false else { localImage(item, file, sizePx); true }
            }
            FileType.VIDEO -> if (disk.has(videoKey(item, file, bucket))) false else { videoFrame(item, file, sizePx); true }
            // A song's cover is read from inside the file; one that has none leaves a one-byte note, so it is not looked into again either.
            FileType.AUDIO -> if (disk.has(artKey(item.modifiedAt, item.size, file, bucket))) false else { songArt(item, file, sizePx); true }
            else -> false
        }
    }

    private fun artKey(modifiedAt: Long, size: Long, file: File, bucket: Int) = "art|${file.path}|$modifiedAt|$size|$bucket"

    /** What is kept on disk for a song that has no picture inside it: one byte, so the file is not opened again to find that out. */
    private val NO_PICTURE = byteArrayOf(0)

    /** The cover of a song. Reading it opens the file, so it is kept on disk like a video frame. A song with no picture keeps its type icon. */
    private fun songArt(item: StorageItem, file: File, sizePx: Int): Bitmap? = coverOf(file, item.modifiedAt, item.size, sizePx)

    /** The cover of the song in [file] at about [sizePx] (the mini player at the bottom of Music). Blocking: call it off the main thread. */
    fun songCover(file: File, sizePx: Int): Bitmap? = coverOf(file, file.lastModified(), file.length(), sizePx)

    private fun coverOf(file: File, modifiedAt: Long, size: Long, sizePx: Int): Bitmap? {
        val bucket = ThumbDiskCache.bucket(sizePx)
        val diskKey = artKey(modifiedAt, size, file, bucket)
        val saved = disk.get(diskKey)
        if (saved != null && saved.size > 1) ThumbDecoder.imageBytes(saved, sizePx)?.let { return it }
        // A saved one-byte note says the file holds no picture: only the folder's own cover picture is looked for (that answer is kept per folder).
        val inside = if (saved != null) null else ThumbDecoder.audioArt(file.path, bucket)
        val art = inside ?: ThumbDecoder.folderCover(file.parentFile)?.let { ThumbDecoder.image(it.path, bucket) }
        if (art == null) { if (saved == null) disk.put(diskKey, NO_PICTURE); return null }
        disk.put(diskKey, ThumbDecoder.jpeg(art, 80))
        return ThumbDecoder.scaleDown(art, sizePx)
    }

    /** A video frame costs a decode of the video; it is kept on disk for the next time the folder is opened. */
    private fun videoFrame(item: StorageItem, file: File, sizePx: Int): Bitmap? {
        val diskKey = videoKey(item, file, ThumbDiskCache.bucket(sizePx))
        disk.get(diskKey)?.let { bytes -> ThumbDecoder.imageBytes(bytes, sizePx)?.let { return it } }
        val frame = ThumbDecoder.video(file.path, ThumbDiskCache.bucket(sizePx)) ?: return null
        disk.put(diskKey, ThumbDecoder.jpeg(frame, 72))
        return ThumbDecoder.scaleDown(frame, sizePx)
    }

    private fun decodeApk(path: String, target: Int): Thumb {
        val pm = appContext.packageManager
        val info = pm.getPackageArchiveInfo(path, 0) ?: return Thumb(null)
        val app = info.applicationInfo ?: return Thumb(null)
        app.sourceDir = path
        app.publicSourceDir = path
        val icon = try { app.loadIcon(pm) } catch (_: Exception) { null }
        val bmp = icon?.let {
            val b = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888)
            it.setBounds(0, 0, target, target); it.draw(Canvas(b)); b
        }
        return Thumb(bmp, runCatching { app.loadLabel(pm).toString() }.getOrNull(), info.versionName)
    }

    // ---- Paired phones and Drive --------------------------------------------------------------------------

    private fun decodeRemote(item: StorageItem, provider: StorageProvider, sizePx: Int): Thumb {
        val bucket = ThumbDiskCache.bucket(sizePx)
        val diskKey = "${item.storageId}|${item.itemId}|${item.modifiedAt}|${item.size}|$bucket"
        disk.get(diskKey)?.let { bytes -> ThumbDecoder.imageBytes(bytes, sizePx)?.let { return Thumb(it) } }
        val until = resting[item.storageId]
        if (until != null && System.currentTimeMillis() < until) return Thumb(null)
        val bytes = try {
            provider.thumbnail(item.itemId, bucket)
        } catch (e: StorageException) {
            // Unreachable, not sharing, or an older Personal Server that has no previews: leave that location alone for a while.
            val pause = if (e.kind == StorageException.Kind.UNSUPPORTED) 10 * 60_000L else 30_000L
            resting[item.storageId] = System.currentTimeMillis() + pause
            Diag.log("thumbs", "${provider.label}: no previews for now (${e.kind})")
            return Thumb(null)
        }
        if (bytes == null || bytes.isEmpty()) return Thumb(null)
        disk.put(diskKey, bytes)
        return Thumb(ThumbDecoder.imageBytes(bytes, sizePx))
    }
}

/** A fixed pool whose waiting jobs run newest first (a job that is already running is not interrupted). */
private fun newestFirst(threads: Int, name: String, priority: Int = Thread.MIN_PRIORITY): java.util.concurrent.ExecutorService {
    val queue = object : java.util.concurrent.LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean = offerFirst(e)
    }
    return java.util.concurrent.ThreadPoolExecutor(threads, threads, 30, java.util.concurrent.TimeUnit.SECONDS, queue, SafeThreads.factory(name, priority)).apply { allowCoreThreadTimeOut(true) }
}
