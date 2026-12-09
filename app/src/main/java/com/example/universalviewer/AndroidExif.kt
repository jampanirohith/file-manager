package com.example.universalviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor

/** Reads EXIF through the platform's own reader. Never throws; a file with no metadata just yields nothing. */
object AndroidExif {

    fun read(context: Context, uri: Uri): ImageFacts.Exif? = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val e = ExifInterface(input)
            val latLong = FloatArray(2)
            @Suppress("DEPRECATION")
            val located = e.getLatLong(latLong)
            ImageFacts.Exif(
                make = e.getAttribute(ExifInterface.TAG_MAKE),
                model = e.getAttribute(ExifInterface.TAG_MODEL),
                lens = e.getAttribute("LensModel"),
                dateTaken = e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: e.getAttribute(ExifInterface.TAG_DATETIME),
                exposureSeconds = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0.0 },
                fNumber = e.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0.0 },
                iso = (e.getAttributeInt("PhotographicSensitivity", 0).takeIf { it > 0 } ?: e.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0).takeIf { it > 0 }),
                focalLengthMm = e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0).takeIf { it > 0.0 },
                orientation = e.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL),
                hasLocation = located
            )
        }
    } catch (_: Throwable) {
        null
    }
}

/**
 * Full-resolution access to a very large JPEG / PNG / WebP so zooming in can show real detail. Opens the file once, through a
 * seekable descriptor when the provider offers one, otherwise through a bounded in-memory copy. Pictures whose EXIF orientation
 * isn't "normal" are not offered, because region coordinates are in stored (unrotated) pixels.
 */
class AndroidRegionSource private constructor(
    private val decoder: BitmapRegionDecoder,
    private val pfd: ParcelFileDescriptor?
) : ZoomImageView.DetailSource {

    override val sourceWidth: Int get() = decoder.width
    override val sourceHeight: Int get() = decoder.height

    override fun decode(region: Rect, sampleSize: Int): Bitmap? {
        if (decoder.isRecycled) return null
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize.coerceAtLeast(1) }
        return decoder.decodeRegion(region, options)
    }

    fun close() {
        runCatching { decoder.recycle() }
        runCatching { pfd?.close() }
    }

    companion object {
        private const val MAX_COPY_BYTES = 96L * 1024 * 1024
        private val FORMATS = setOf("jpg", "jpeg", "jpe", "jfif", "png", "webp")

        fun supports(fileName: String): Boolean = FileTypeDetector.extensionOf(fileName) in FORMATS

        fun open(context: Context, uri: Uri): AndroidRegionSource? {
            try {
                val fd = context.contentResolver.openFileDescriptor(uri, "r")
                if (fd != null) {
                    // A pipe can't be re-read, so only plain seekable files take this path.
                    val seekable = try { android.system.Os.lseek(fd.fileDescriptor, 0L, android.system.OsConstants.SEEK_CUR); true } catch (_: Throwable) { false }
                    if (seekable) {
                        @Suppress("DEPRECATION")
                        val decoder = BitmapRegionDecoder.newInstance(fd.fileDescriptor, false)
                        if (decoder != null) return AndroidRegionSource(decoder, fd)
                    }
                    fd.close()
                }
            } catch (_: Throwable) {
            }
            return try {
                val size = FileTypeDetector.getSize(context, uri)
                if (size != null && size > MAX_COPY_BYTES) return null
                val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream(((size ?: (1L shl 20)).coerceAtMost(MAX_COPY_BYTES)).toInt())
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_COPY_BYTES) return null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: return null
                @Suppress("DEPRECATION")
                val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) ?: return null
                AndroidRegionSource(decoder, null)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
