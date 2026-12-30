package com.personalserver.app.archive

import com.personalserver.app.zip.ZipArchive
import com.personalserver.app.zip.ZipEncryptedException
import com.personalserver.app.zip.ZipEntryInfo
import com.personalserver.app.zip.ZipLimitException
import com.personalserver.app.zip.ZipWrongPasswordException
import com.personalserver.app.zip.ZipFormatException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * The existing ZIP reader seen through [ArchiveBackend]. It changes nothing about how ZIP works: the same central-directory
 * listing, the same size-guarded inflating stream. Only the failure types are translated into [ArchiveException] so the shared
 * browser has one vocabulary. Password-protected entries (ZipCrypto and WinZip AES) open once a password is given: it is kept only as a
 * private char array, wiped on [close] and on replacement, and never logged. Without one an encrypted entry reports PASSWORD_REQUIRED;
 * a password that does not open it reports WRONG_PASSWORD (a damaged entry looks the same, and the message says so).
 */
class ZipBackend(private val zip: ZipArchive, initialPassword: CharArray? = null) : ArchiveBackend {
    override val format = "ZIP"
    override val serialized = false
    private var password: CharArray? = initialPassword?.takeIf { it.isNotEmpty() }?.copyOf()
    override val hasPassword: Boolean get() = password != null
    override val truncated: Boolean get() = zip.truncated

    override val entries: List<ArchiveEntryInfo> = zip.entries.mapIndexed { i, e ->
        ArchiveEntryInfo(e.name, e.size, e.isDirectory, e.encrypted, isSymlink = false, index = i, handle = e)
    }

    override fun usePassword(password: CharArray) {
        synchronized(this) {
            this.password?.fill('\u0000')
            this.password = password.takeIf { it.isNotEmpty() }?.copyOf()
        }
        password.fill('\u0000')
    }

    /**
     * Checks the current password against the first password-protected file that has content (the check is made when the file is opened,
     * so nothing is read). Throws WRONG_PASSWORD when it does not open it, PASSWORD_REQUIRED when there is none.
     */
    fun verifyPassword() {
        val first = entries.firstOrNull { it.encrypted && !it.isDirectory && it.size != 0L } ?: return
        openEntry(first, 1L).use { it.read() }
    }

    override fun openEntry(entry: ArchiveEntryInfo, maxBytes: Long, cancelled: () -> Boolean): InputStream {
        val info = entry.handle as? ZipEntryInfo ?: throw IllegalArgumentException("Not a ZIP entry")
        val pw = synchronized(this) { password?.copyOf() }
        if (info.encrypted && pw == null) throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, "This ZIP entry is encrypted")
        val inner = try { zip.open(info, maxBytes, pw) } catch (e: ZipEncryptedException) {
            throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, e.message ?: "encrypted", e)
        } catch (e: ZipWrongPasswordException) {
            throw wrong(e)
        } catch (e: ZipLimitException) {
            throw ArchiveException(ArchiveException.Kind.LIMIT, e.message ?: "limit", e)
        } catch (e: ZipFormatException) {
            if (info.encrypted && e.message.orEmpty().contains("encryption method")) throw ArchiveException(ArchiveException.Kind.UNSUPPORTED, e.message ?: "unsupported", e)
            throw e
        } finally { pw?.fill('\u0000') }
        return object : FilterInputStream(inner) {
            override fun read(): Int = translate { super.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = translate { super.read(b, off, len) }
            private inline fun <T> translate(block: () -> T): T = try { block() } catch (e: ZipLimitException) {
                throw ArchiveException(ArchiveException.Kind.LIMIT, e.message ?: "limit", e)
            } catch (e: ZipWrongPasswordException) {
                throw wrong(e)
            } catch (e: ZipFormatException) {
                // Inflating garbage is what a wrong password that passed the quick check looks like.
                if (info.encrypted) throw wrong(e) else throw e
            } catch (e: ZipEncryptedException) {
                throw ArchiveException(ArchiveException.Kind.PASSWORD_REQUIRED, e.message ?: "encrypted", e)
            } catch (e: ArchiveException) { throw e } catch (e: IOException) { throw e }
        }
    }

    /** Data that does not decode: with a password most likely the wrong one (a damaged file looks the same). */
    private fun wrong(cause: Throwable) = ArchiveException(ArchiveException.Kind.WRONG_PASSWORD, "The password may be wrong, or the file is damaged.", cause)

    override fun close() {
        synchronized(this) { password?.fill('\u0000'); password = null }
        zip.close()
    }
}
