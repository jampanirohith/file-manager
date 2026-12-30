package com.personalserver.app.analyzer

import com.personalserver.app.storage.Category

/** One line of the overview: [category] is null for Apps and for the part that is neither a file of the person's nor an app. */
class Slice(val id: String, val label: String, val bytes: Long, val category: Category?)

/** How used space is divided for the overview. Pure; unit tested. */
object Breakdown {
    const val APPS = "apps"
    const val SYSTEM = "system"

    /**
     * @param used bytes in use on the volume as Android reports it, or -1 when unknown.
     * @param appsBytes what installed apps take (app and data), or -1 when Android was not asked (usage access is off).
     * The result is biggest first; kinds with nothing in them are left out. What is left of [used] after the files found and the apps
     * is "System and other" (Android itself, files this app may not read, the app data of other apps).
     */
    fun build(used: Long, byCategory: Map<Category, Long>, appsBytes: Long): List<Slice> {
        val out = ArrayList<Slice>()
        val kinds = listOf(Category.IMAGES, Category.VIDEOS, Category.AUDIO, Category.DOCUMENTS, Category.ARCHIVES, Category.APK, Category.OTHER)
        for (k in kinds) {
            val bytes = byCategory[k] ?: 0L
            if (bytes > 0) out += Slice(k.id, if (k == Category.OTHER) "Other" else k.label, bytes, k)
        }
        if (appsBytes > 0) out += Slice(APPS, "Apps", appsBytes, null)
        if (used >= 0) {
            val known = out.sumOf { it.bytes }
            val rest = used - known
            if (rest > 0) out += Slice(SYSTEM, if (appsBytes >= 0) "System and other" else "Apps, system and other", rest, null)
        }
        return out.sortedByDescending { it.bytes }
    }

    /** The order the overview lists its kinds in, the same on every phone (like Android's own storage screen), not by size. */
    val DISPLAY_ORDER: List<String> = listOf(
        Category.IMAGES.id, Category.VIDEOS.id, Category.AUDIO.id, Category.DOCUMENTS.id, Category.ARCHIVES.id, Category.APK.id, APPS, Category.OTHER.id, SYSTEM
    )

    /** [slices] in [DISPLAY_ORDER]. A slice with an id that is not listed goes last. */
    fun inDisplayOrder(slices: List<Slice>): List<Slice> =
        slices.sortedBy { s -> DISPLAY_ORDER.indexOf(s.id).let { if (it < 0) DISPLAY_ORDER.size else it } }
}
