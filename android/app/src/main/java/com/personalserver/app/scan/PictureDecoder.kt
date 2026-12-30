package com.personalserver.app.scan

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri

/** Reads a picture into pixels for [BarcodeScan]: scaled so that its longer side is at most [maxSide], upright, in software memory. */
object PictureDecoder {
    class Pixels(val pixels: IntArray, val width: Int, val height: Int)

    fun read(context: Context, uri: Uri, maxSide: Int = 2600): Pixels? {
        return try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width; val h = info.size.height
                val longer = maxOf(w, h)
                if (longer > maxSide) {
                    val ratio = maxSide.toFloat() / longer
                    decoder.setTargetSize((w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1))
                }
            }
            try {
                val px = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                Pixels(px, bitmap.width, bitmap.height)
            } finally { bitmap.recycle() }
        } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
    }
}
