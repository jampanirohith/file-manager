package com.personalserver.app

import com.personalserver.app.archive.ArchiveBackend
import com.personalserver.app.archive.ArchiveException
import com.personalserver.app.archive.ZipBackend
import com.personalserver.app.io.RandomAccess
import com.personalserver.app.zip.ZipArchive
import com.personalserver.app.zip.ZipEncryptedException
import com.personalserver.app.zip.ZipFormatException
import com.personalserver.app.zip.ZipLimitException

/**
 * ZIP in the shared archive browser. Everything the person sees and every safety rule lives in [ArchiveViewerActivity]; this
 * class only opens the central directory with the existing, tested [ZipArchive] reader and translates its failures into the
 * browser's vocabulary with the same wording as before. Password-protected ZIP files (ZipCrypto and AES) ask for the password.
 */
class ZipViewerActivity : ArchiveViewerActivity() {
    override val formatName = "ZIP"
    override val defaultFileName = "archive.zip"
    override val workerTag = "zip"

    override val supportsPasswords: Boolean = true

    /**
     * A ZIP whose every file is password-protected cannot show anything useful before the password is known, so it asks first; the password
     * is checked against the first protected file as soon as it is given (a wrong one is told at once, not when a file is opened).
     */
    private fun openChecked(zip: ZipArchive, password: CharArray?): ZipBackend {
        val backend = ZipBackend(zip, password)
        try {
            val files = backend.entries.filter { !it.isDirectory }
            if (files.isNotEmpty() && files.all { it.encrypted } && !backend.hasPassword) throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, "This ZIP needs a password.")
            if (backend.hasPassword) backend.verifyPassword()
        } catch (e: Throwable) { backend.close(); throw e }
        return backend
    }

    override fun openBackend(source: RandomAccess, password: CharArray?, cancelled: () -> Boolean): ArchiveBackend = try {
        openChecked(ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_LISTING_ENTRIES, truncate = true, cancelled = cancelled), password)
    } catch (e: ZipLimitException) {
        throw ArchiveException(ArchiveException.Kind.LIMIT, e.message ?: "This archive is too large to open safely.", e)
    } catch (e: ZipEncryptedException) {
        throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, e.message ?: "encrypted", e)
    } catch (e: ZipFormatException) {
        throw ArchiveException(ArchiveException.Kind.CORRUPT, "This doesn't look like a valid ZIP archive (${Redact.text(e.message).ifBlank { "unreadable" }}).", e)
    }
}
