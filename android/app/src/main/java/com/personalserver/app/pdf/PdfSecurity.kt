package com.personalserver.app.pdf

import com.personalserver.app.PName
import com.personalserver.app.PString
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The PDF "Standard" security handler (ISO 32000-1 revisions 2 to 4, ISO 32000-2 revisions 5 and 6): RC4 with 40 to 128 bit keys and
 * AES-128 / AES-256, checked against the user password and the owner password. Pure Kotlin on the JDK only, so it is tested on the JVM
 * against files made by qpdf.
 *
 * It does not interpret anything: it works out the file key and then turns the bytes of one string or stream into the plain bytes.
 */
internal class PdfSecurity private constructor(
    private val fileKey: ByteArray,
    private val stringMethod: Method,
    private val streamMethod: Method,
    private val crypt: Map<String, Method>,
    val encryptMetadata: Boolean,
    /** Which of the two passwords opened the file. */
    val openedAs: Opened
) {
    enum class Method { NONE, RC4, AESV2, AESV3 }
    enum class Opened { USER, OWNER }

    class WrongPassword : Exception("The password did not open this PDF")
    class Unsupported(message: String) : Exception(message)

    /** The method for a stream with an explicit /Crypt filter of that name; null when the name is not defined (the stream is then left as it is). */
    fun methodNamed(name: String?): Method? = if (name == null || name == "Identity") Method.NONE else crypt[name]

    val defaultStreamMethod: Method get() = streamMethod

    fun decryptString(data: ByteArray, number: Int, generation: Int): ByteArray = apply(stringMethod, data, number, generation)

    fun decryptStream(data: ByteArray, number: Int, generation: Int, method: Method = streamMethod): ByteArray = apply(method, data, number, generation)

    private fun apply(method: Method, data: ByteArray, number: Int, generation: Int): ByteArray = when (method) {
        Method.NONE -> data
        Method.RC4 -> rc4(objectKey(number, generation, aes = false), data)
        Method.AESV2 -> aesCbc(objectKey(number, generation, aes = true), data)
        Method.AESV3 -> aesCbc(fileKey, data)
    }

    private fun objectKey(number: Int, generation: Int, aes: Boolean): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        md.update(fileKey)
        md.update(byteArrayOf(number.toByte(), (number shr 8).toByte(), (number shr 16).toByte(), generation.toByte(), (generation shr 8).toByte()))
        if (aes) md.update(byteArrayOf(0x73, 0x41, 0x6C, 0x54)) // "sAlT"
        return md.digest().copyOf(minOf(fileKey.size + 5, 16))
    }

    companion object {
        private val PAD = intArrayOf(
            0x28, 0xBF, 0x4E, 0x5E, 0x4E, 0x75, 0x8A, 0x41, 0x64, 0x00, 0x4E, 0x56, 0xFF, 0xFA, 0x01, 0x08,
            0x2E, 0x2E, 0x00, 0xB6, 0xD0, 0x68, 0x3E, 0x80, 0x2F, 0x0C, 0xA9, 0xFE, 0x64, 0x53, 0x69, 0x7A
        ).map { it.toByte() }.toByteArray()

        /**
         * Works out the file key. [passwords] are tried in order, each as the user password and then as the owner password; an empty list
         * means "the empty password", which is how a PDF that is protected only against copying or printing opens without asking.
         * Throws [WrongPassword] or [Unsupported].
         */
        fun open(encrypt: Map<String, Any?>, resolve: (Any?) -> Any?, firstId: ByteArray, passwords: List<String>): PdfSecurity {
            val filter = (resolve(encrypt["Filter"]) as? PName)?.value
            if (filter != "Standard") throw Unsupported("This PDF is locked with a certificate or a custom security handler, which can't be opened here.")
            val v = (resolve(encrypt["V"]) as? Number)?.toInt() ?: 0
            val r = (resolve(encrypt["R"]) as? Number)?.toInt() ?: 0
            if (v !in 1..5 || v == 3 || r !in 2..6) throw Unsupported("This PDF uses a protection scheme (version $v, revision $r) that isn't supported.")
            val o = bytesOf(resolve(encrypt["O"]))
            val u = bytesOf(resolve(encrypt["U"]))
            val p = ((resolve(encrypt["P"]) as? Number)?.toLong() ?: 0L).toInt()
            val encryptMetadata = (resolve(encrypt["EncryptMetadata"]) as? Boolean) ?: true

            // Which method protects strings and streams.
            val crypt = HashMap<String, Method>()
            var stringMethod = Method.RC4
            var streamMethod = Method.RC4
            var keyBytes = ((resolve(encrypt["Length"]) as? Number)?.toInt() ?: 40).let { if (it in 40..128 && it % 8 == 0) it / 8 else 5 }
            if (v == 1) keyBytes = 5
            if (v >= 4) {
                val cf = resolve(encrypt["CF"]) as? Map<*, *>
                for ((k, value) in cf.orEmpty()) {
                    val dict = resolve(value) as? Map<*, *> ?: continue
                    val cfm = (resolve(dict["CFM"]) as? PName)?.value
                    crypt[k.toString()] = when (cfm) {
                        "V2" -> Method.RC4
                        "AESV2" -> Method.AESV2
                        "AESV3" -> Method.AESV3
                        "None" -> Method.NONE
                        else -> throw Unsupported("This PDF uses an encryption method ($cfm) that isn't supported.")
                    }
                }
                fun named(key: String): Method {
                    val n = (resolve(encrypt[key]) as? PName)?.value ?: "Identity"
                    return if (n == "Identity") Method.NONE else crypt[n] ?: throw Unsupported("This PDF names an encryption filter ($n) that it does not define.")
                }
                stringMethod = named("StrF"); streamMethod = named("StmF")
                keyBytes = if (v == 5) 32 else 16
            }

            val tries = if (passwords.isEmpty()) listOf("") else passwords
            if (r >= 5) {
                if (u.size < 48 || o.size < 48) throw Unsupported("This PDF's password data is damaged.")
                val ue = bytesOf(resolve(encrypt["UE"])); val oe = bytesOf(resolve(encrypt["OE"]))
                if (ue.size < 32 || oe.size < 32) throw Unsupported("This PDF's password data is damaged.")
                for (candidate in tries) {
                    var pw = candidate.toByteArray(Charsets.UTF_8)
                    if (pw.size > 127) pw = pw.copyOf(127)
                    val user = hash(r, pw, u.copyOfRange(32, 40), ByteArray(0))
                    if (user.contentEquals(u.copyOf(32))) {
                        val key = aesNoPad(hash(r, pw, u.copyOfRange(40, 48), ByteArray(0)), ue.copyOf(32))
                        return PdfSecurity(key, stringMethod, streamMethod, crypt, encryptMetadata, Opened.USER)
                    }
                    val owner = hash(r, pw, o.copyOfRange(32, 40), u.copyOf(48))
                    if (owner.contentEquals(o.copyOf(32))) {
                        val key = aesNoPad(hash(r, pw, o.copyOfRange(40, 48), u.copyOf(48)), oe.copyOf(32))
                        return PdfSecurity(key, stringMethod, streamMethod, crypt, encryptMetadata, Opened.OWNER)
                    }
                }
                throw WrongPassword()
            }

            if (u.size < 32 || o.size < 32) throw Unsupported("This PDF's password data is damaged.")
            for (candidate in tries) {
                for (pw in encodings(candidate)) {
                    userKey(pw, o, p, firstId, r, keyBytes, encryptMetadata, u)?.let { return PdfSecurity(it, stringMethod, streamMethod, crypt, encryptMetadata, Opened.USER) }
                    // As the owner password: it unlocks the user password that is stored (scrambled) in /O.
                    val recovered = userPasswordFromOwner(pw, o, r, keyBytes)
                    userKey(recovered, o, p, firstId, r, keyBytes, encryptMetadata, u)?.let { return PdfSecurity(it, stringMethod, streamMethod, crypt, encryptMetadata, Opened.OWNER) }
                }
            }
            throw WrongPassword()
        }

        /** Latin-1 (what the older revisions mean by the characters of a password), and UTF-8 where the two differ. */
        private fun encodings(password: String): List<ByteArray> {
            val utf8 = password.toByteArray(Charsets.UTF_8)
            if (password.all { it.code < 128 }) return listOf(utf8)
            val latin = if (password.all { it.code < 256 }) password.toByteArray(Charsets.ISO_8859_1) else null
            return listOfNotNull(latin, utf8)
        }

        private fun padded(pw: ByteArray): ByteArray = ByteArray(32).also {
            val n = minOf(pw.size, 32)
            System.arraycopy(pw, 0, it, 0, n)
            System.arraycopy(PAD, 0, it, n, 32 - n)
        }

        /** Algorithm 2 and the checks of algorithms 4 and 5: the file key when [pw] is the user password, else null. */
        private fun userKey(pw: ByteArray, o: ByteArray, p: Int, id: ByteArray, r: Int, keyBytes: Int, encryptMetadata: Boolean, u: ByteArray): ByteArray? {
            val md = MessageDigest.getInstance("MD5")
            md.update(padded(pw))
            md.update(o.copyOf(32))
            md.update(byteArrayOf(p.toByte(), (p shr 8).toByte(), (p shr 16).toByte(), (p shr 24).toByte()))
            md.update(id)
            if (r >= 4 && !encryptMetadata) md.update(byteArrayOf(-1, -1, -1, -1))
            var digest = md.digest()
            val n = if (r == 2) 5 else keyBytes
            if (r >= 3) repeat(50) { digest = MessageDigest.getInstance("MD5").digest(digest.copyOf(n)) }
            val key = digest.copyOf(n)
            if (r == 2) return if (rc4(key, PAD).contentEquals(u.copyOf(32))) key else null
            val check = MessageDigest.getInstance("MD5").also { it.update(PAD); it.update(id) }.digest()
            var x = rc4(key, check)
            for (i in 1..19) x = rc4(ByteArray(key.size) { (key[it].toInt() xor i).toByte() }, x)
            return if (x.contentEquals(u.copyOfRange(0, 16))) key else null
        }

        /** Algorithm 7: what /O hides, i.e. the (padded) user password, given the owner password. */
        private fun userPasswordFromOwner(ownerPw: ByteArray, o: ByteArray, r: Int, keyBytes: Int): ByteArray {
            var digest = MessageDigest.getInstance("MD5").digest(padded(ownerPw))
            if (r >= 3) repeat(50) { digest = MessageDigest.getInstance("MD5").digest(digest) }
            val key = digest.copyOf(if (r == 2) 5 else keyBytes)
            if (r == 2) return rc4(key, o.copyOf(32))
            var x = o.copyOf(32)
            for (i in 19 downTo 0) x = rc4(ByteArray(key.size) { (key[it].toInt() xor i).toByte() }, x)
            return x
        }

        /** Revision 5 is a plain SHA-256; revision 6 is the iterated hash of ISO 32000-2 algorithm 2.B. */
        private fun hash(r: Int, password: ByteArray, salt: ByteArray, udata: ByteArray): ByteArray {
            var k = MessageDigest.getInstance("SHA-256").digest(password + salt + udata)
            if (r == 5) return k
            var i = 0
            while (true) {
                val unit = password + k + udata
                val k1 = ByteArray(unit.size * 64).also { for (j in 0 until 64) System.arraycopy(unit, 0, it, j * unit.size, unit.size) }
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k.copyOfRange(0, 16), "AES"), IvParameterSpec(k.copyOfRange(16, 32)))
                val e = cipher.doFinal(k1)
                var sum = 0
                for (j in 0 until 16) sum += e[j].toInt() and 0xFF
                k = MessageDigest.getInstance(when (sum % 3) { 0 -> "SHA-256"; 1 -> "SHA-384"; else -> "SHA-512" }).digest(e)
                i++
                if (i >= 64 && (e[e.size - 1].toInt() and 0xFF) <= i - 32) break
            }
            return k.copyOf(32)
        }

        private fun aesNoPad(key: ByteArray, data: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
            return cipher.doFinal(data)
        }

        private fun bytesOf(value: Any?): ByteArray = (value as? PString)?.bytes ?: ByteArray(0)

        /** AES-CBC as PDF uses it: the first 16 bytes are the IV and the padding is stripped. Damaged or short data is returned as far as it goes. */
        fun aesCbc(key: ByteArray, data: ByteArray): ByteArray {
            if (data.size < 32) return ByteArray(0) // an IV alone is an empty string; anything between is damaged
            val body = (data.size - 16) / 16 * 16
            return try {
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(data.copyOf(16)))
                val plain = cipher.doFinal(data, 16, body)
                val pad = plain.last().toInt() and 0xFF
                if (pad in 1..16 && pad <= plain.size && (plain.size - pad until plain.size).all { (plain[it].toInt() and 0xFF) == pad }) plain.copyOf(plain.size - pad) else plain
            } catch (_: Exception) { data }
        }

        fun rc4(key: ByteArray, data: ByteArray): ByteArray {
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0 until 256) {
                j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
                val t = s[i]; s[i] = s[j]; s[j] = t
            }
            val out = ByteArray(data.size)
            var a = 0; var b = 0
            for (n in data.indices) {
                a = (a + 1) and 0xFF
                b = (b + s[a]) and 0xFF
                val t = s[a]; s[a] = s[b]; s[b] = t
                out[n] = (data[n].toInt() xor s[(s[a] + s[b]) and 0xFF]).toByte()
            }
            return out
        }
    }
}
