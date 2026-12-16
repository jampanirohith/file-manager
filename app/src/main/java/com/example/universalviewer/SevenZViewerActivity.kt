package com.example.universalviewer

import com.example.universalviewer.archive.ArchiveBackend
import com.example.universalviewer.archive.SevenZBackend
import com.example.universalviewer.io.RandomAccess

/**
 * `.7z` in the shared archive browser: the same folders, selection, preview, extraction and safety limits as ZIP, with the
 * Commons Compress reader behind it ([SevenZBackend]). Passwords are asked for only when the archive needs one: up front when the
 * headers are encrypted, when a file is opened or extracted when only the content is. Multi-part archives (.7z.001) are not
 * supported yet and say so.
 */
class SevenZViewerActivity : ArchiveViewerActivity() {
    override val formatName = "7z"
    override val defaultFileName = "archive.7z"
    override val workerTag = "7z"
    override val supportsPasswords = true

    override fun openBackend(source: RandomAccess, password: CharArray?, cancelled: () -> Boolean): ArchiveBackend =
        SevenZBackend.open(source, fileName, password, ArchivePolicy.MAX_LISTING_ENTRIES, cancelled = cancelled)
}
