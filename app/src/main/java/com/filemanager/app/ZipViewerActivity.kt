package com.filemanager.app

import com.filemanager.app.archive.ArchiveBackend
import com.filemanager.app.archive.ArchiveException
import com.filemanager.app.archive.ZipBackend
import com.filemanager.app.io.RandomAccess
import com.filemanager.app.zip.ZipArchive
import com.filemanager.app.zip.ZipEncryptedException
import com.filemanager.app.zip.ZipFormatException
import com.filemanager.app.zip.ZipLimitException

/**
 * ZIP in the shared archive browser. Everything the person sees and every safety rule lives in [ArchiveViewerActivity]; this
 * class only opens the central directory with the existing, tested [ZipArchive] reader and translates its failures into the
 * browser's vocabulary with the same wording as before. Encrypted ZIP files are reported, never guessed.
 */
class ZipViewerActivity : ArchiveViewerActivity() {
    override val formatName = "ZIP"
    override val defaultFileName = "archive.zip"
    override val workerTag = "zip"

    override fun openBackend(source: RandomAccess, password: CharArray?, cancelled: () -> Boolean): ArchiveBackend = try {
        ZipBackend(ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_LISTING_ENTRIES, truncate = true, cancelled = cancelled))
    } catch (e: ZipLimitException) {
        throw ArchiveException(ArchiveException.Kind.LIMIT, e.message ?: "This archive is too large to open safely.", e)
    } catch (e: ZipEncryptedException) {
        throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, e.message ?: "encrypted", e)
    } catch (e: ZipFormatException) {
        throw ArchiveException(ArchiveException.Kind.CORRUPT, "This doesn't look like a valid ZIP archive (${Redact.text(e.message).ifBlank { "unreadable" }}).", e)
    }
}
