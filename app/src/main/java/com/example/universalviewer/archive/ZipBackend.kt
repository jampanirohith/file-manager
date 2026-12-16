package com.example.universalviewer.archive

import com.example.universalviewer.zip.ZipArchive
import com.example.universalviewer.zip.ZipEncryptedException
import com.example.universalviewer.zip.ZipEntryInfo
import com.example.universalviewer.zip.ZipLimitException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * The existing ZIP reader seen through [ArchiveBackend]. It changes nothing about how ZIP works: the same central-directory
 * listing, the same size-guarded inflating stream. Only the failure types are translated into [ArchiveException] so the shared
 * browser has one vocabulary. Encrypted ZIP entries stay unsupported (reported, never guessed).
 */
class ZipBackend(private val zip: ZipArchive) : ArchiveBackend {
    override val format = "ZIP"
    override val serialized = false
    override val hasPassword = false
    override val truncated: Boolean get() = zip.truncated

    override val entries: List<ArchiveEntryInfo> = zip.entries.mapIndexed { i, e ->
        ArchiveEntryInfo(e.name, e.size, e.isDirectory, e.encrypted, isSymlink = false, index = i, handle = e)
    }

    override fun usePassword(password: CharArray) {
        // ZIP encryption is not supported: nothing to remember. The caller never offers a password prompt for ZIP.
        password.fill('\u0000')
    }

    override fun openEntry(entry: ArchiveEntryInfo, maxBytes: Long, cancelled: () -> Boolean): InputStream {
        val info = entry.handle as? ZipEntryInfo ?: throw IllegalArgumentException("Not a ZIP entry")
        if (info.encrypted) throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, "This ZIP entry is encrypted")
        val inner = try { zip.open(info, maxBytes) } catch (e: ZipEncryptedException) {
            throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, e.message ?: "encrypted", e)
        } catch (e: ZipLimitException) {
            throw ArchiveException(ArchiveException.Kind.LIMIT, e.message ?: "limit", e)
        }
        return object : FilterInputStream(inner) {
            override fun read(): Int = translate { super.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = translate { super.read(b, off, len) }
            private inline fun <T> translate(block: () -> T): T = try { block() } catch (e: ZipLimitException) {
                throw ArchiveException(ArchiveException.Kind.LIMIT, e.message ?: "limit", e)
            } catch (e: ZipEncryptedException) {
                throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, e.message ?: "encrypted", e)
            } catch (e: ArchiveException) { throw e } catch (e: IOException) { throw e }
        }
    }

    override fun close() = zip.close()
}
