package com.personalserver.app.fm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import com.personalserver.app.FileClassifier
import com.personalserver.app.FileType
import com.personalserver.app.device.ThumbMaker
import java.io.ByteArrayOutputStream

/**
 * Turns a picture, a video or a song into a small bitmap. Shared by the file lists (which show it) and by the phone that is being
 * browsed (which makes the small JPEG another phone asked for). Decoding is sampled, so a 48-megapixel photo costs a few hundred kB.
 * Every function returns null instead of throwing: a file that cannot be decoded just keeps its type icon.
 */
object ThumbDecoder {

    fun image(path: String, target: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
        else {
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, target) }
            val bmp = BitmapFactory.decodeFile(path, opts)
            bmp?.let { upright(it, orientationOf(path)) }
        }
    } catch (_: Throwable) { null }

    fun imageBytes(bytes: ByteArray, target: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
        else BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, target) })
    } catch (_: Throwable) { null }

    fun video(path: String, target: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(path)
            val frame = r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.getFrameAtTime(0)
            frame?.let { scaleDown(it, target) }
        } catch (_: Throwable) { null } finally { runCatching { r.release() } }
    }

    /** The picture embedded in a song (album art), or null. */
    fun audioArt(path: String, target: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(path)
            r.embeddedPicture?.let { imageBytes(it, target) }
        } catch (_: Throwable) { null } finally { runCatching { r.release() } }
    }

    private val coverNames = listOf("cover", "folder", "album", "albumart", "front", "artwork")
    private val coverTypes = listOf("jpg", "jpeg", "png", "webp")
    private val folderCovers = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The cover picture that sits next to a song ("cover.jpg", "folder.jpg" ...), or null. The answer is remembered per folder. */
    fun folderCover(dir: java.io.File?): java.io.File? {
        dir ?: return null
        val known = folderCovers[dir.path]
        if (known != null) return if (known.isEmpty()) null else java.io.File(known)
        var found: java.io.File? = null
        loop@ for (n in coverNames) for (t in coverTypes) for (variant in listOf("$n.$t", n.replaceFirstChar { it.uppercase() } + ".$t")) {
            val f = java.io.File(dir, variant)
            if (f.isFile) { found = f; break@loop }
        }
        folderCovers[dir.path] = found?.path.orEmpty()
        return found
    }

    /** What to show for a song: the picture inside the file, else the cover picture in its folder, else null (the type icon stays). */
    fun songArt(file: java.io.File, target: Int): Bitmap? = audioArt(file.path, target) ?: folderCover(file.parentFile)?.let { image(it.path, target) }

    fun scaleDown(b: Bitmap, target: Int): Bitmap {
        val scale = target.toFloat() / maxOf(b.width, b.height)
        return if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true) else b
    }

    /** Scales [b] down so its shorter side is [target] (a picture that fills a square cell with nothing cut off on the short side); never up. */
    fun coverScale(b: Bitmap, target: Int): Bitmap {
        val shortSide = minOf(b.width, b.height)
        if (shortSide <= target) return b
        val scale = target.toFloat() / shortSide
        return Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true)
    }

    fun jpeg(b: Bitmap, quality: Int = 78): ByteArray = ByteArrayOutputStream(24 * 1024).also { b.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    /** Largest power of two that keeps both sides at or above [target]. */
    fun sampleFor(width: Int, height: Int, target: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= target && height / (sample * 2) >= target) sample *= 2
        return sample
    }

    private fun orientationOf(path: String): Int = try { ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } catch (_: Throwable) { ExifInterface.ORIENTATION_NORMAL }

    private fun upright(b: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return b
        }
        return try { Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true) } catch (_: Throwable) { b }
    }
}

/** What this phone answers when a paired phone asks for a preview: a small JPEG of a picture, a video frame or album art. */
class ThumbEncoder : ThumbMaker {
    override fun make(file: java.io.File, maxPx: Int): ByteArray? {
        val path = file.path
        val bmp = when (FileClassifier.byName(file.name)) {
            FileType.IMAGE -> if (file.name.endsWith(".svg", true)) null else ThumbDecoder.image(path, maxPx)
            FileType.VIDEO -> ThumbDecoder.video(path, maxPx)
            FileType.AUDIO -> ThumbDecoder.songArt(file, maxPx)
            else -> null
        } ?: return null
        return ThumbDecoder.jpeg(ThumbDecoder.scaleDown(bmp, maxPx))
    }
}
