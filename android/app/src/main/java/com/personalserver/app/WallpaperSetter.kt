package com.personalserver.app

import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import kotlin.math.max
import kotlin.math.min

/**
 * "Set as wallpaper" for the picture viewer. Two ways, both offered:
 *
 *  - [attachIntent] hands the picture to Android's own "Set as" (the wallpaper app of the phone), which shows a preview and lets the
 *    person crop it. That is how a gallery does it, and needs no permission.
 *  - [apply] sets the picture directly as the home screen, the lock screen or both, without leaving the viewer. The picture is
 *    decoded at no more than a little over screen size first, so a 50 MP photo cannot run the app out of memory.
 */
object WallpaperSetter {

    enum class Where(val label: String, val flags: Int) {
        HOME("Home screen", WallpaperManager.FLAG_SYSTEM),
        LOCK("Lock screen", WallpaperManager.FLAG_LOCK),
        BOTH("Home and lock screens", WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)
    }

    sealed class Result {
        object Done : Result()
        /** This phone (or the profile this app runs in) does not allow the wallpaper to be changed. */
        object NotAllowed : Result()
        class Failed(val reason: String) : Result()
    }

    /** The system's "Set as" screen for this picture. [mime] is the picture's type; the receiving app gets a read grant. */
    fun attachIntent(uri: Uri, mime: String): Intent =
        Intent(Intent.ACTION_ATTACH_DATA).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            setDataAndType(uri, mime)
            putExtra("mimeType", mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    /**
     * The size a wallpaper is decoded at: the picture's own size when it is small enough, otherwise scaled down (keeping its shape) so
     * that neither side is longer than [limit]. A wallpaper only ever needs about twice the screen's long side (it scrolls on some
     * launchers), so [limit] comes from [limitFor]. Pure.
     */
    fun targetSize(width: Int, height: Int, limit: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1 to 1
        if (width <= limit && height <= limit) return width to height
        val ratio = min(limit.toFloat() / width, limit.toFloat() / height)
        return max(1, (width * ratio).toInt()) to max(1, (height * ratio).toInt())
    }

    /** Twice the screen's long side, kept between 2048 and 4096 pixels (bigger means a bitmap the system will refuse to hold). */
    fun limitFor(screenWidthPx: Int, screenHeightPx: Int): Int = (max(screenWidthPx, screenHeightPx) * 2).coerceIn(2048, 4096)

    /** Blocking (decodes the picture): call from a worker thread. */
    fun apply(context: Context, uri: Uri, where: Where): Result {
        return try {
            val manager = WallpaperManager.getInstance(context)
            if (!manager.isWallpaperSupported || !manager.isSetWallpaperAllowed) return Result.NotAllowed
            val dm = context.resources.displayMetrics
            val limit = limitFor(dm.widthPixels, dm.heightPixels)
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = targetSize(info.size.width, info.size.height, limit)
                if (w != info.size.width || h != info.size.height) decoder.setTargetSize(w, h)
            }
            try {
                manager.setBitmap(bitmap, null, true, where.flags)
            } finally {
                bitmap.recycle()
            }
            Result.Done
        } catch (e: SecurityException) {
            Result.NotAllowed
        } catch (e: OutOfMemoryError) {
            Result.Failed("Not enough memory for a picture this large")
        } catch (e: Exception) {
            Result.Failed(e.message ?: "The picture could not be used as a wallpaper")
        }
    }
}
