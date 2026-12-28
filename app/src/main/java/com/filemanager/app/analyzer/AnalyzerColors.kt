package com.filemanager.app.analyzer

import com.filemanager.app.R
import com.filemanager.app.storage.Category

/** The colour and the icon of each kind of file in the analyzer. Mid tones that read on both the dark and the light appearance. */
object AnalyzerColors {
    val APPS = 0xFFAB47BC.toInt()
    val SYSTEM = 0xFF607D8B.toInt()
    val FOLDERS = intArrayOf(0xFF3F7F6E.toInt(), 0xFF456B9A.toInt(), 0xFF7A5C99.toInt(), 0xFF8C6D3A.toInt(), 0xFF4F7F4A.toInt(), 0xFF8A4F5E.toInt())

    fun of(category: Category?): Int = when (category) {
        Category.IMAGES -> 0xFF26A69A.toInt()
        Category.VIDEOS -> 0xFF5C6BC0.toInt()
        Category.AUDIO -> 0xFFEC407A.toInt()
        Category.DOCUMENTS -> 0xFFF2A33A.toInt()
        Category.DOWNLOADS -> 0xFF42A5F5.toInt()
        Category.ARCHIVES -> 0xFF8D6E63.toInt()
        Category.APK -> 0xFF8BC34A.toInt()
        Category.OTHER, null -> 0xFF78909C.toInt()
    }

    fun folder(index: Int): Int = FOLDERS[Math.floorMod(index, FOLDERS.size)]

    fun icon(category: Category?): Int = when (category) {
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
