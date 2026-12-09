package com.example.universalviewer.office

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.example.universalviewer.zip.ZipArchive
import com.example.universalviewer.zip.ZipLimitException
import java.io.ByteArrayOutputStream
import java.util.Locale

/** [OfficePackage] over the app's bounded ZIP reader: only the parts a document needs are inflated, each under a size cap. */
class ZipOfficePackage(private val zip: ZipArchive) : OfficePackage {

    private val lower: Map<String, String> by lazy { HashMap<String, String>().also { m -> for (e in zip.entries) m.putIfAbsent(e.name.lowercase(Locale.ROOT), e.name) } }

    private fun entryFor(name: String) = zip.find(name) ?: lower[name.lowercase(Locale.ROOT)]?.let { zip.find(it) }

    override fun has(name: String): Boolean = entryFor(name)?.isDirectory == false

    override fun bytes(name: String, maxBytes: Long): ByteArray? {
        val e = entryFor(name) ?: return null
        if (e.isDirectory || e.encrypted) return null
        return try { zip.readBytes(e, maxBytes) } catch (_: ZipLimitException) { null } catch (_: java.io.IOException) { null }
    }

    override fun names(): Collection<String> = zip.entries.map { it.name }
}

/**
 * Encodes document images as data: URIs for the WebView. Large pictures are downscaled and re-encoded so a handful of
 * camera photos cannot exhaust memory; vector and unsupported formats (EMF, WMF, TIFF) are skipped and drawn as placeholders.
 */
class AndroidImageEncoder(private val maxDimension: Int = 2200) : ImageEncoder {

    override fun encode(partName: String, bytes: ByteArray): String? {
        val ext = partName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = when (ext) {
            "png" -> "image/png"; "jpg", "jpeg", "jpe" -> "image/jpeg"; "gif" -> "image/gif"; "webp" -> "image/webp"
            "bmp" -> "image/bmp"; "svg" -> "image/svg+xml"
            else -> return null
        }
        if (mime == "image/svg+xml" || mime == "image/gif") return if (bytes.size <= 4_000_000) data(mime, bytes) else null
        if (bytes.size <= 1_500_000) {
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
            if (b.outWidth <= 0) return null
            if (maxOf(b.outWidth, b.outHeight) <= maxDimension) return data(mime, bytes)
        }
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDimension * 2) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val scaled = if (maxOf(bmp.width, bmp.height) > maxDimension) {
                val f = maxDimension.toFloat() / maxOf(bmp.width, bmp.height)
                Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt().coerceAtLeast(1), (bmp.height * f).toInt().coerceAtLeast(1), true).also { if (it !== bmp) bmp.recycle() }
            } else bmp
            val out = ByteArrayOutputStream()
            val alpha = scaled.hasAlpha() && mime != "image/jpeg"
            scaled.compress(if (alpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 84, out)
            scaled.recycle()
            data(if (alpha) "image/png" else "image/jpeg", out.toByteArray())
        } catch (_: OutOfMemoryError) { null } catch (_: Exception) { null }
    }

    private fun data(mime: String, bytes: ByteArray) = "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
}
