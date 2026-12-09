package com.example.universalviewer

import java.util.Locale
import kotlin.math.roundToInt

/** Formatting for the facts shown in an image's details. Android-free so it can be unit tested. */
object ImageFacts {

    /** What the EXIF reader found. Every field is optional; a file without metadata simply shows less. */
    class Exif(
        val make: String? = null,
        val model: String? = null,
        val lens: String? = null,
        val dateTaken: String? = null,
        val exposureSeconds: Double? = null,
        val fNumber: Double? = null,
        val iso: Int? = null,
        val focalLengthMm: Double? = null,
        val orientation: Int = 0,
        val hasLocation: Boolean = false
    )

    fun orientationLabel(tag: Int): String = when (tag) {
        0, 1 -> "Normal"
        2 -> "Mirrored"
        3 -> "Rotated 180°"
        4 -> "Flipped vertically"
        5 -> "Mirrored, rotated 90° anticlockwise"
        6 -> "Rotated 90° clockwise"
        7 -> "Mirrored, rotated 90° clockwise"
        8 -> "Rotated 90° anticlockwise"
        else -> "Unknown ($tag)"
    }

    /** True when the stored pixels are not shown upright as they are, so raw region decoding would not line up. */
    fun needsOrientation(tag: Int): Boolean = tag > 1

    fun exposure(seconds: Double): String {
        if (seconds <= 0.0) return ""
        if (seconds >= 1.0) return String.format(Locale.ROOT, "%.1f s", seconds)
        val denominator = (1.0 / seconds).roundToInt().coerceAtLeast(2)
        return "1/$denominator s"
    }

    fun aperture(f: Double): String = "f/" + String.format(Locale.ROOT, "%.1f", f).removeSuffix(".0")

    fun focalLength(mm: Double): String = String.format(Locale.ROOT, "%.0f mm", mm)

    fun megapixels(width: Int, height: Int): String {
        val mp = width.toLong() * height / 1_000_000.0
        return if (mp < 0.1) "under 0.1 MP" else String.format(Locale.ROOT, "%.1f MP", mp)
    }

    /** "2024:05:17 14:03:22" is how EXIF writes dates; show it as "2024-05-17 14:03". Anything else is shown as found. */
    fun date(raw: String): String {
        val m = Regex("""^(\d{4}):(\d{2}):(\d{2}) (\d{2}):(\d{2})""").find(raw.trim()) ?: return raw.trim()
        val (y, mo, d, h, mi) = m.destructured
        return "$y-$mo-$d $h:$mi"
    }

    /** The "Image" block of the details dialog. */
    fun describe(width: Int, height: Int, exif: Exif?, sizeBytes: Long?): String {
        val lines = ArrayList<String>()
        if (width > 0 && height > 0) lines.add("Dimensions\n$width × $height px (${megapixels(width, height)})")
        if (exif == null) return lines.joinToString("\n\n")
        val camera = listOfNotNull(exif.make?.trim()?.takeIf { it.isNotEmpty() }, exif.model?.trim()?.takeIf { it.isNotEmpty() })
            .let { parts ->
                // many phones repeat the make inside the model ("Google" + "Google Pixel 8")
                if (parts.size == 2 && parts[1].startsWith(parts[0], ignoreCase = true)) listOf(parts[1]) else parts
            }
        if (camera.isNotEmpty()) lines.add("Camera\n" + camera.joinToString(" "))
        exif.lens?.takeIf { it.isNotBlank() }?.let { lines.add("Lens\n$it") }
        exif.dateTaken?.takeIf { it.isNotBlank() }?.let { lines.add("Taken\n" + date(it)) }
        val settings = ArrayList<String>()
        exif.exposureSeconds?.let { e -> exposure(e).takeIf { it.isNotEmpty() }?.let(settings::add) }
        exif.fNumber?.takeIf { it > 0 }?.let { settings.add(aperture(it)) }
        exif.iso?.takeIf { it > 0 }?.let { settings.add("ISO $it") }
        exif.focalLengthMm?.takeIf { it > 0 }?.let { settings.add(focalLength(it)) }
        if (settings.isNotEmpty()) lines.add("Exposure\n" + settings.joinToString(" · "))
        if (exif.orientation > 1) lines.add("Orientation\n" + orientationLabel(exif.orientation) + " (applied when shown)")
        if (exif.hasLocation) lines.add("Location\nThis photo contains location data. File Viewer doesn't display or share it separately.")
        return lines.joinToString("\n\n")
    }
}
