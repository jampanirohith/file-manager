package com.personalserver.app.analyzer

import com.personalserver.app.R
import com.personalserver.app.storage.Category

/**
 * The colour and the icon of each kind of file in the analyzer. The dots are the ones of Android's own storage screen (red pictures,
 * purple videos, yellow audio, orange documents, green apps, blue system), mid tones that read on both the dark and the light appearance.
 */
object AnalyzerColors {
    val APPS = 0xFF5EBC5E.toInt()
    val SYSTEM = 0xFF007AFF.toInt()
    val FOLDERS = intArrayOf(0xFF3F7F6E.toInt(), 0xFF456B9A.toInt(), 0xFF7A5C99.toInt(), 0xFF8C6D3A.toInt(), 0xFF4F7F4A.toInt(), 0xFF8A4F5E.toInt())

    fun of(category: Category?): Int = when (category) {
        Category.GALLERY, Category.IMAGES -> 0xFFEA3548.toInt()
        Category.VIDEOS -> 0xFF7C57FF.toInt()
        Category.AUDIO -> 0xFFFFC519.toInt()
        Category.DOCUMENTS -> 0xFFFF7A1F.toInt()
        Category.DOWNLOADS -> 0xFF42A5F5.toInt()
        Category.ARCHIVES -> 0xFF26C6DA.toInt()
        Category.APK -> 0xFF2AD181.toInt()
        Category.OTHER, null -> 0xFF788DBC.toInt()
    }

    fun folder(index: Int): Int = FOLDERS[Math.floorMod(index, FOLDERS.size)]

    fun icon(category: Category?): Int = when (category) {
        Category.GALLERY -> R.drawable.ic_cat_gallery
        Category.IMAGES -> R.drawable.ic_cat_image
        Category.VIDEOS -> R.drawable.ic_cat_video
        Category.AUDIO -> R.drawable.ic_cat_audio
        Category.DOCUMENTS -> R.drawable.ic_cat_doc
        Category.DOWNLOADS -> R.drawable.ic_cat_download
        Category.ARCHIVES -> R.drawable.ic_cat_archive
        Category.APK -> R.drawable.ic_cat_apk
        Category.OTHER, null -> R.drawable.ic_cat_other
    }
}
