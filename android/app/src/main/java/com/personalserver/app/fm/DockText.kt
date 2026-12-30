package com.personalserver.app.fm

import com.personalserver.app.storage.SongText

/** The two lines of the mini player at the bottom of Music: what is playing, and who plays it. Pure; unit tested. */
object DockText {
    /**
     * The title tag of the file when it has one, else the title the song was queued with (its name without the extension), else the name taken
     * from [mediaId] (the path of the file) or from the last part of its address.
     */
    fun title(tagTitle: CharSequence?, displayTitle: CharSequence?, mediaId: String?, addressName: String?): String {
        tagTitle?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        displayTitle?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        mediaId?.takeIf { it.isNotEmpty() }?.let { return SongText.title(it.substringAfterLast('/')) }
        return addressName?.takeIf { it.isNotBlank() }?.let { SongText.title(it.substringAfterLast('/')) }.orEmpty()
    }

    /** "Artist • Album" from the tags; a song without tags shows the folder or playlist it is played from. */
    fun subtitle(artist: CharSequence?, album: CharSequence?, queueName: String?, mediaId: String?): String {
        val tags = listOfNotNull(artist?.toString()?.trim(), album?.toString()?.trim()).filter { it.isNotEmpty() }
        if (tags.isNotEmpty()) return tags.joinToString(" • ")
        queueName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return mediaId?.takeIf { it.contains('/') }?.substringBeforeLast('/')?.substringAfterLast('/').orEmpty()
    }
}
