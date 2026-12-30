package com.personalserver.app.vault

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The cryptography of the private vault, in plain Java crypto so it runs the same in unit tests and on the phone.
 *
 * - The password is never used directly: PBKDF2-HMAC-SHA256 turns it (with a random salt and a few hundred thousand rounds) into a key
 *   that only unwraps the vault's random 256-bit master key. Changing the password re-wraps the master key; no file is re-encrypted.
 * - Everything stored is AES-256-GCM, which both hides and authenticates: a wrong password, a damaged file or a changed byte is detected
 *   instead of producing garbage.
 * - Each file gets its own key derived from the master key and the file's random id, and is encrypted in 64 KiB chunks, so a video can
 *   be read from any position without decrypting what is before it, and a truncated file is detected (the last chunk is marked).
 */
object VaultCrypto {
    const val KEY_BYTES = 32
    const val SALT_BYTES = 16
    const val IV_BYTES = 12
    private const val TAG_BITS = 128
    const val DEFAULT_ITERATIONS = 400_000

    private val random = SecureRandom()
    private val EMPTY = ByteArray(0)

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BYTES * 8)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** [plain] encrypted and authenticated under [key]; the result is the random nonce followed by the ciphertext and tag. */
    fun seal(key: ByteArray, plain: ByteArray, aad: ByteArray = EMPTY): ByteArray {
        val iv = randomBytes(IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return iv + cipher.doFinal(plain)
    }

    /** The reverse of [seal]; null when the key is wrong or anything was changed. */
    fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray = EMPTY): ByteArray? {
        if (sealed.size < IV_BYTES + TAG_BITS / 8) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, sealed.copyOfRange(0, IV_BYTES)))
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        } catch (_: GeneralSecurityException) { null }
    }

    private fun hmac(key: ByteArray, label: String): ByteArray =
        Mac.getInstance("HmacSHA256").also { it.init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(label.toByteArray(Charsets.UTF_8))

    /** The key one file is encrypted with: different for every file id, derived from the master key. */
    fun fileKey(master: ByteArray, fileId: String): ByteArray = hmac(master, "uv-vault-file:$fileId")

    /** The key the list of names and folders is encrypted with. */
    fun indexKey(master: ByteArray): ByteArray = hmac(master, "uv-vault-index")

    /**
     * The recovery code: 20 characters from an alphabet without look-alikes (no 0/O, 1/I), shown as five groups of four. It is 100 bits of
     * randomness, so the PBKDF2 step only has to be a formality. It is the way back into the vault if Android destroys the key that is
     * tied to the phone's screen lock (which happens when the screen lock is removed).
     */
    object Recovery {
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        const val LENGTH = 20
        const val ITERATIONS = 100_000

        fun generate(): String {
            val raw = StringBuilder()
            val bytes = randomBytes(LENGTH)
            for (b in bytes) raw.append(ALPHABET[(b.toInt() and 0xFF) % ALPHABET.length])
            return format(raw.toString())
        }

        fun format(code: String): String = code.chunked(4).joinToString("-")

        /** What was typed, ignoring case, spaces and dashes; null when it cannot be a code (wrong length or a character the codes never use). */
        fun normalize(typed: String): String? {
            val cleaned = typed.uppercase().filter { it != '-' && !it.isWhitespace() }
            if (cleaned.length != LENGTH || cleaned.any { it !in ALPHABET }) return null
            return cleaned
        }
    }

    /** Constant-time comparison, for the few places that compare secrets. */
    fun same(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun wipe(bytes: ByteArray?) { bytes?.fill(0) }
}

/**
 * One encrypted file. Layout: a 16-byte header (magic, chunk size, random nonce prefix, reserved), then chunks of up to 64 KiB of
 * plaintext, each followed by its 16-byte GCM tag. A chunk's nonce is the prefix plus its number, and its authenticated data is the header,
 * its number and whether it is the last one, so chunks cannot be reordered, dropped from the end or moved to another file.
 */
object VaultBlob {
    const val MAGIC = 0x55565631 // "UVV1"
    const val HEADER = 16
    const val CHUNK = 64 * 1024
    const val TAG = 16

    /** The size of the file inside, from the size on disk; -1 when the length cannot belong to a vault file. */
    fun plainSize(encryptedLength: Long): Long {
        val body = encryptedLength - HEADER
        if (body < TAG) return -1
        val chunks = (body + CHUNK + TAG - 1) / (CHUNK + TAG)
        val plain = body - chunks * TAG
        return if (plain < 0) -1 else plain
    }

    private fun nonce(prefix: ByteArray, index: Long): ByteArray = ByteBuffer.allocate(VaultCrypto.IV_BYTES).put(prefix).putLong(index).array()

    private fun aad(header: ByteArray, index: Long, last: Boolean): ByteArray =
        ByteBuffer.allocate(HEADER + 9).put(header).putLong(index).put(if (last) 1 else 0).array()

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").also {
            it.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            it.updateAAD(aad)
        }

    /** Writes plaintext in, encrypted chunks out to [file]. [close] seals the last chunk; without it the file is incomplete and unreadable. */
    class Writer(private val file: File, private val key: ByteArray) : OutputStream() {
        private val header: ByteArray = ByteBuffer.allocate(HEADER).putInt(MAGIC).putInt(CHUNK).put(VaultCrypto.randomBytes(4)).putInt(0).array()
        private val prefix = header.copyOfRange(8, 12)
        private val out = file.outputStream().buffered(128 * 1024)
        private val buffer = ByteArray(CHUNK)
        private var filled = 0
        private var index = 0L
        private var closed = false
        var written = 0L
            private set

        init { out.write(header) }

        override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IOException("closed")
            var at = off
            var left = len
            while (left > 0) {
                // A full chunk is only sealed when more data follows, because the last chunk has to be marked as the last.
                if (filled == CHUNK) emit(last = false)
                val n = minOf(left, CHUNK - filled)
                System.arraycopy(b, at, buffer, filled, n)
                filled += n; at += n; left -= n; written += n
            }
        }

        private fun emit(last: Boolean) {
            val c = cipher(Cipher.ENCRYPT_MODE, key, nonce(prefix, index), aad(header, index, last))
            out.write(c.doFinal(buffer, 0, filled))
            filled = 0
            index++
        }

        override fun flush() { out.flush() }

        override fun close() {
            if (closed) return
            closed = true
            try { emit(last = true); out.flush() } finally { out.close(); buffer.fill(0) }
        }

        /** Gives up: closes and removes the partial file. */
        fun abort() {
            if (!closed) { closed = true; try { out.close() } catch (_: Exception) { } }
            buffer.fill(0)
            file.delete()
        }
    }

    /** The bytes [offset, offset+length) of the plaintext of [file], decrypted as they are read. */
    fun reader(file: File, key: ByteArray, offset: Long = 0L, length: Long = Long.MAX_VALUE): InputStream {
        val raf = RandomAccessFile(file, "r")
        try {
            if (raf.length() < HEADER) throw IOException("Not a vault file")
            val header = ByteArray(HEADER)
            raf.readFully(header)
            val buf = ByteBuffer.wrap(header)
            if (buf.getInt() != MAGIC || buf.getInt() != CHUNK) throw IOException("Not a vault file")
            val total = plainSize(raf.length())
            if (total < 0) throw IOException("The vault file is incomplete")
            return Reader(raf, header, key, total, offset, length)
        } catch (e: Exception) { raf.close(); throw e }
    }

    private class Reader(
        private val raf: RandomAccessFile, private val header: ByteArray, private val key: ByteArray,
        private val plainTotal: Long, offset: Long, length: Long
    ) : InputStream() {
        private val prefix = header.copyOfRange(8, 12)
        private val chunks = (raf.length() - HEADER + CHUNK + TAG - 1) / (CHUNK + TAG)
        private val start = offset.coerceIn(0L, plainTotal)
        private var next = start / CHUNK
        private var skip = (start % CHUNK).toInt()
        private var remaining = minOf(length, plainTotal - start).coerceAtLeast(0L)
        private var current = ByteArray(0)
        private var at = 0

        private fun fill(): Boolean {
            if (remaining <= 0 || next >= chunks) return false
            val stride = (CHUNK + TAG).toLong()
            val position = HEADER + next * stride
            val size = minOf(stride, raf.length() - position).toInt()
            val encrypted = ByteArray(size)
            raf.seek(position)
            try { raf.readFully(encrypted) } catch (_: EOFException) { throw IOException("The vault file is incomplete") }
            val last = next == chunks - 1
            current = try {
                cipher(Cipher.DECRYPT_MODE, key, nonce(prefix, next), aad(header, next, last)).doFinal(encrypted)
            } catch (e: GeneralSecurityException) { throw IOException("The vault file is damaged or its key is wrong", e) }
            next++
            at = skip; skip = 0
            return at < current.size
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            while (at >= current.size) { if (!fill()) return -1 }
            val n = minOf(len.toLong(), (current.size - at).toLong(), remaining).toInt()
            System.arraycopy(current, at, b, off, n)
            at += n; remaining -= n
            return n
        }

        override fun available(): Int = minOf(remaining, (current.size - at).coerceAtLeast(0).toLong()).toInt()

        override fun close() { current.fill(0); raf.close() }
    }
}
