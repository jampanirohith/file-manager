package com.personalserver.app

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

    /** The "Image" block of the details dialog: label and value pairs, in the order they are shown. */
    fun rows(width: Int, height: Int, exif: Exif?): List<Pair<String, String>> {
        val lines = ArrayList<Pair<String, String>>()
        if (width > 0 && height > 0) lines.add("Dimensions" to "$width × $height px (${megapixels(width, height)})")
        if (exif == null) return lines
        val camera = listOfNotNull(exif.make?.trim()?.takeIf { it.isNotEmpty() }, exif.model?.trim()?.takeIf { it.isNotEmpty() })
            .let { parts ->
                // many phones repeat the make inside the model ("Google" + "Google Pixel 8")
                if (parts.size == 2 && parts[1].startsWith(parts[0], ignoreCase = true)) listOf(parts[1]) else parts
            }
        if (camera.isNotEmpty()) lines.add("Camera" to camera.joinToString(" "))
        exif.lens?.takeIf { it.isNotBlank() }?.let { lines.add("Lens" to it) }
        exif.dateTaken?.takeIf { it.isNotBlank() }?.let { lines.add("Taken" to date(it)) }
        val settings = ArrayList<String>()
        exif.exposureSeconds?.let { e -> exposure(e).takeIf { it.isNotEmpty() }?.let(settings::add) }
        exif.fNumber?.takeIf { it > 0 }?.let { settings.add(aperture(it)) }
        exif.iso?.takeIf { it > 0 }?.let { settings.add("ISO $it") }
        exif.focalLengthMm?.takeIf { it > 0 }?.let { settings.add(focalLength(it)) }
        if (settings.isNotEmpty()) lines.add("Exposure" to settings.joinToString(" · "))
        if (exif.orientation > 1) lines.add("Orientation" to orientationLabel(exif.orientation) + " (applied when shown)")
        if (exif.hasLocation) lines.add("Location" to "Included in this photo")
        return lines
    }

    /** The same facts as one text, each under its label. */
    fun describe(width: Int, height: Int, exif: Exif?, sizeBytes: Long?): String =
        rows(width, height, exif).joinToString("\n\n") { (label, value) -> "$label\n$value" }
}

/**
 * How big a picture is decoded for the screen. A viewer shows a small version at once (so a tap is never followed by a blank screen), then
 * one sized for the screen, and zooming reads the real pixels from the file. Pure; unit tested.
 */
object ImageDecodePlan {
    /** The longest edge of the first, quick look. */
    const val QUICK_LIMIT = 640

    /**
     * The longest edge of the version made for the screen. When the region decoder can add the detail back on zoom, the screen's own size is
     * enough (2560 at most: a 12 MP photo becomes a 10 MB bitmap, not 50). A picture it cannot cut up (a rotated one, a GIF) is made larger,
     * because that is all the detail zooming will ever have.
     */
    fun fullLimit(screenLongEdge: Int, regionAvailable: Boolean): Int =
        if (regionAvailable) screenLongEdge.coerceIn(1536, 2560) else (screenLongEdge * 3 / 2).coerceIn(2048, 3584)

    /** The size to decode a [width] x [height] picture at so that its longer edge is at most [limit]; null when it already fits. */
    fun target(width: Int, height: Int, limit: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || (width <= limit && height <= limit)) return null
        val ratio = minOf(limit.toFloat() / width, limit.toFloat() / height)
        return (width * ratio).toInt().coerceAtLeast(1) to (height * ratio).toInt().coerceAtLeast(1)
    }
}
