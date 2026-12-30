package com.personalserver.app.zip

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The password did not open the entry (or the entry is damaged: the two cannot be told apart). */
class ZipWrongPasswordException(message: String) : IOException(message)

/**
 * The WinZip AES extra field (id 0x9901) of an entry: which AES strength it uses, which compression method the data really has
 * (the entry's own method is 99), and whether it is AE-1 (the CRC is kept) or AE-2 (the CRC is zero; the HMAC alone vouches for the data).
 */
class ZipAesInfo(val version: Int, val strengthCode: Int, val actualMethod: Int) {
    val keyBytes: Int get() = when (strengthCode) { 1 -> 16; 2 -> 24; else -> 32 }
    val saltBytes: Int get() = keyBytes / 2
    val keepsCrc: Boolean get() = version == 1
}

/**
 * Decrypting the two ZIP schemes that people use, with nothing but the JDK: the original "ZipCrypto" (weak, but what most tools made
 * for decades and what Explorer and macOS use) and WinZip AES (AE-1 / AE-2, 128/192/256 bit, what 7-Zip and WinZip make).
 * Pure Kotlin, so every byte of it is tested on the JVM against files made by independent programs.
 */
object ZipDecryption {

    /** A password as the bytes the other programs use: UTF-8. */
    fun bytesOf(password: CharArray): ByteArray {
        val buf = java.nio.charset.StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(password))
        val out = ByteArray(buf.remaining())
        buf.get(out)
        if (buf.hasArray()) java.util.Arrays.fill(buf.array(), 0)
        return out
    }

    // ---- ZipCrypto ---------------------------------------------------------------------------------------

    private val CRC_TABLE = IntArray(256) { n ->
        var c = n
        repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
        c
    }

    private class Keys(password: ByteArray) {
        var k0 = 305419896
        var k1 = 591751049
        var k2 = 878082192
        init { for (b in password) update(b.toInt() and 0xFF) }
        private fun crc(c: Int, b: Int) = CRC_TABLE[(c xor b) and 0xFF] xor (c ushr 8)
        fun update(b: Int) {
            k0 = crc(k0, b)
            k1 = (k1 + (k0 and 0xFF)) * 134775813 + 1
            k2 = crc(k2, k1 ushr 24)
        }
        fun streamByte(): Int { val t = k2 or 2; return ((t * (t xor 1)) ushr 8) and 0xFF }
    }

    /**
     * Opens [raw] (the entry's stored bytes, starting with the 12-byte encryption header) as plain bytes. The last header byte must be
     * one of [checkBytes] (the CRC's top byte, or the time's, which is what writers that stream use); otherwise the password is wrong.
     * One in 128 wrong passwords gets through that test, so the caller also checks the CRC at the end (see [ZipArchive.open]).
     */
    fun traditional(raw: InputStream, password: ByteArray, checkBytes: IntArray): InputStream {
        val keys = Keys(password)
        var last = 0
        for (i in 0 until 12) {
            val c = raw.read()
            if (c < 0) throw ZipFormatException("Encrypted data is cut short")
            last = (c xor keys.streamByte()) and 0xFF
            keys.update(last)
        }
        if (last !in checkBytes) throw ZipWrongPasswordException("The password did not match")
        return object : InputStream() {
            override fun read(): Int {
                val c = raw.read()
                if (c < 0) return -1
                val p = (c xor keys.streamByte()) and 0xFF
                keys.update(p)
                return p
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = raw.read(b, off, len)
                if (n <= 0) return n
                for (i in off until off + n) {
                    val p = ((b[i].toInt() and 0xFF) xor keys.streamByte()) and 0xFF
                    keys.update(p)
                    b[i] = p.toByte()
                }
                return n
            }
            override fun close() = raw.close()
        }
    }

    // ---- WinZip AES --------------------------------------------------------------------------------------

    /** PBKDF2 with HMAC-SHA1, written out so the password bytes are exactly the ones given (the platform classes each encode them their own way). */
    fun pbkdf2Sha1(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA1")) // an empty key is not allowed by the JDK; WinZip never makes one
        val out = ByteArray(length)
        var block = 1
        var pos = 0
        while (pos < length) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n; block++
        }
        return out
    }

    /**
     * Opens [raw] (salt, 2-byte password check, encrypted data, 10-byte authentication code: [storedSize] bytes in all) as plain bytes.
     * A wrong password is caught by the 2-byte check (65535 in 65536 times), and any damaged or forged data by the authentication code,
     * which is verified when the data has been read to its end.
     */
    fun aes(raw: InputStream, info: ZipAesInfo, password: ByteArray, storedSize: Long): InputStream {
        val salt = ByteArray(info.saltBytes)
        readFully(raw, salt)
        val verifier = ByteArray(2)
        readFully(raw, verifier)
        val derived = pbkdf2Sha1(password, salt, 1000, info.keyBytes * 2 + 2)
        if (derived[info.keyBytes * 2] != verifier[0] || derived[info.keyBytes * 2 + 1] != verifier[1]) throw ZipWrongPasswordException("The password did not match")
        val dataLength = storedSize - salt.size - 2 - 10
        if (dataLength < 0) throw ZipFormatException("Encrypted data is cut short")
        val mac = Mac.getInstance("HmacSHA1").also { it.init(SecretKeySpec(derived, info.keyBytes, info.keyBytes, "HmacSHA1")) }
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").also { it.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derived, 0, info.keyBytes, "AES")) }
        return AesCtrStream(raw, dataLength, ecb, mac)
    }

    private fun readFully(input: InputStream, into: ByteArray) {
        var at = 0
        while (at < into.size) {
            val n = input.read(into, at, into.size - at)
            if (n < 0) throw ZipFormatException("Encrypted data is cut short")
            at += n
        }
    }

    /** CTR mode with the little-endian counter WinZip uses (it starts at 1), so it is not what the platform's "AES/CTR" does. */
    private class AesCtrStream(private val raw: InputStream, private var left: Long, private val ecb: Cipher, private val mac: Mac) : InputStream() {
        private val counters = ByteArray(16 * BLOCKS)
        private var keystream = ByteArray(0)
        private var used = 0
        private var counter = 1L
        private var checked = false

        private fun refill() {
            for (b in 0 until BLOCKS) {
                var c = counter + b
                val at = b * 16
                for (i in 0 until 8) { counters[at + i] = c.toByte(); c = c ushr 8 }
                for (i in 8 until 16) counters[at + i] = 0
            }
            counter += BLOCKS
            keystream = ecb.update(counters)
            used = 0
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (left <= 0) { verify(); return -1 }
            val n = raw.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw ZipFormatException("Encrypted data is cut short")
            mac.update(b, off, n)
            left -= n
            for (i in off until off + n) {
                if (used >= keystream.size) refill()
                b[i] = (b[i].toInt() xor keystream[used++].toInt()).toByte()
            }
            return n
        }

        private fun verify() {
            if (checked) return
            checked = true
            val stored = ByteArray(10)
            readFully(raw, stored)
            val expected = mac.doFinal().copyOf(10)
            if (!MessageDigest.isEqual(stored, expected)) throw ZipWrongPasswordException("The data failed its integrity check")
        }

        override fun close() = raw.close()

        private companion object { const val BLOCKS = 256 }
    }

    /** Passes the bytes through and, once they end, checks their CRC-32: a wrong password that slipped past the 1-byte test shows up here. */
    class CrcCheckStream(private val input: InputStream, private val expected: Long) : InputStream() {
        private val crc = CRC32()
        private var checked = false
        override fun read(): Int {
            val c = input.read()
            if (c < 0) { check(); return -1 }
            crc.update(c)
            return c
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = input.read(b, off, len)
            if (n < 0) { check(); return -1 }
            crc.update(b, off, n)
            return n
        }
        private fun check() {
            if (checked) return
            checked = true
            if (crc.value != expected) throw ZipWrongPasswordException("The data did not match its checksum")
        }
        override fun close() = input.close()
    }
}
