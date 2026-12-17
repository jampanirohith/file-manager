package com.filemanager.app.fm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.filemanager.app.FileClassifier
import com.filemanager.app.FileType
import com.filemanager.app.hub.Diag
import com.filemanager.app.storage.Categories
import com.filemanager.app.storage.Category
import com.filemanager.app.storage.LocationKind
import com.filemanager.app.storage.StorageException
import com.filemanager.app.storage.StorageItem
import com.filemanager.app.storage.StorageProvider
import com.filemanager.app.storage.ThumbDiskCache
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
    private val pool = Executors.newFixedThreadPool(3, SafeThreads.factory("uv-thumbs", Thread.MIN_PRIORITY))
    private val remotePool = Executors.newFixedThreadPool(2, SafeThreads.factory("uv-thumbs-remote", Thread.MIN_PRIORITY))
    private val disk = ThumbDiskCache(File(appContext.cacheDir, "fm-thumbs"))
    private val resting = ConcurrentHashMap<String, Long>()
    private val cache = object : LruCache<String, Thumb>((Runtime.getRuntime().maxMemory() / 12).toInt().coerceAtLeast(6 * 1024 * 1024)) {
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
            main.post { if (stillWanted()) onReady(thumb) }
        }
    }

    fun clear() { cache.evictAll() }

    /** Removes the saved pictures of other phones and of Drive (Settings, "Clear temporary files"). */
    fun clearDisk() { disk.clear() }

    fun diskSize(): Long = disk.size()

    // ---- This phone ---------------------------------------------------------------------------------------

    private fun decodeLocal(item: StorageItem, file: File, sizePx: Int): Thumb = when (FileClassifier.byName(item.name)) {
        FileType.IMAGE -> Thumb(ThumbDecoder.image(file.path, sizePx))
        FileType.VIDEO -> Thumb(videoFrame(item, file, sizePx))
        FileType.AUDIO -> Thumb(songArt(item, file, sizePx))
        else -> decodeApk(file.path, sizePx)
    }

    /** The cover of a song. Reading it opens the file, so it is kept on disk like a video frame. A song with no picture keeps its type icon. */
    private fun songArt(item: StorageItem, file: File, sizePx: Int): Bitmap? {
        val diskKey = "art|${file.path}|${item.modifiedAt}|${item.size}|${ThumbDiskCache.bucket(sizePx)}"
        disk.get(diskKey)?.let { bytes -> ThumbDecoder.imageBytes(bytes, sizePx)?.let { return it } }
        val art = ThumbDecoder.songArt(file, ThumbDiskCache.bucket(sizePx)) ?: return null
        disk.put(diskKey, ThumbDecoder.jpeg(art, 80))
        return ThumbDecoder.scaleDown(art, sizePx)
    }

    /** A video frame costs a decode of the video; it is kept on disk for the next time the folder is opened. */
    private fun videoFrame(item: StorageItem, file: File, sizePx: Int): Bitmap? {
        val diskKey = "local|${file.path}|${item.modifiedAt}|${item.size}|${ThumbDiskCache.bucket(sizePx)}"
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
            // Unreachable, not sharing, or an older File Manager that has no previews: leave that location alone for a while.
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
