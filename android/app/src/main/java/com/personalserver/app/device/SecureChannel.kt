package com.personalserver.app.device

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The connection failed, was refused by the other side, or a message did not authenticate. Always means "close this connection". */
class ChannelException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Any two-way byte pipe: a TCP socket, a Nearby stream pair, or two in-memory pipes in tests. */
interface Duplex : Closeable {
    val input: InputStream
    val output: OutputStream
}

class SocketDuplex(private val socket: Socket) : Duplex {
    override val input: InputStream get() = socket.getInputStream()
    override val output: OutputStream get() = socket.getOutputStream()
    override fun close() { try { socket.close() } catch (_: IOException) { } }
}

/** Signs with the device's long-term identity key. The Android implementation keeps the key inside the Android Keystore; tests use a software key. */
interface Signer {
    /** X.509 / SubjectPublicKeyInfo encoding of the P-256 public key. */
    val publicKey: ByteArray
    fun sign(data: ByteArray): ByteArray
}

class SoftwareSigner(private val pair: KeyPair) : Signer {
    override val publicKey: ByteArray = pair.public.encoded
    override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }

    companion object {
        fun generate(): SoftwareSigner = SoftwareSigner(KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair())
    }
}

class PeerIdentity(val publicKey: ByteArray) {
    val deviceId: String = Crypto.deviceId(publicKey)
}

enum class Purpose(val code: Int) { SESSION(1), PAIR(2);
    companion object { fun of(code: Int) = values().firstOrNull { it.code == code } }
}

/**
 * An authenticated, encrypted, ordered message stream between two devices.
 *
 * Handshake (both sides are anonymous until step 3):
 *  1. Each side sends a hello with a fresh P-256 key and 32 random bytes. The hashes of both hellos are the transcript.
 *  2. ECDH of the two fresh keys, expanded with HKDF-SHA-256 (salted with the transcript) into one AES-256-GCM key per direction.
 *  3. Inside the encrypted stream the responder, then the initiator, sends its long-term public key and a signature over its role and the
 *     transcript. The initiator checks the responder first, so it reveals nothing to an unknown host. A signature proves the peer holds the
 *     key and that this is this very handshake (no replay on another connection).
 * Every message is then sealed with AES-GCM using a counter nonce; a repeated, dropped, reordered or modified message fails to decrypt.
 * Fresh keys per connection give forward secrecy. This is not TLS: it is a small purpose-built protocol over plain TCP or Nearby streams,
 * documented in docs/IMPLEMENTATION_PLAN.md, and exercised by the tests including tamper, replay and wrong-key cases.
 */
class SecureSession internal constructor(
    peer: PeerIdentity,
    val purpose: Purpose,
    val transcript: ByteArray,
    val isInitiator: Boolean,
    private val duplex: Duplex,
    private val sendKey: ByteArray, private val sendPrefix: ByteArray,
    private val recvKey: ByteArray, private val recvPrefix: ByteArray
) : Closeable {

    private val out = DataOutputStream(duplex.output.buffered(16 * 1024))
    private val inp = DataInputStream(duplex.input.buffered(16 * 1024))
    private var sendCounter = 0L
    private var recvCounter = 0L
    @Volatile private var closed = false
    private val sendLock = Any()

    val isOpen: Boolean get() = !closed

    /** Who is on the other end. Known once the handshake has authenticated them; never read before [SecureChannel] returns the session. */
    var peer: PeerIdentity = peer
        private set

    internal fun bindPeer(p: PeerIdentity) { peer = p }

    fun send(frame: Frame) {
        val plain = Wire.encode(frame)
        synchronized(sendLock) {
            if (closed) throw ChannelException("Connection closed")
            try {
                val sealed = seal(sendKey, nonce(sendPrefix, sendCounter++), plain)
                out.writeInt(sealed.size)
                out.write(sealed)
                out.flush()
            } catch (e: IOException) {
                close(); throw ChannelException("Connection lost", e)
            }
        }
    }

    /** Blocks for the next message. Throws [ChannelException] on end of stream, timeout, tampering or replay. */
    fun receive(): Frame {
        try {
            val len = inp.readInt()
            if (len < 16 || len > MAX_SEALED) throw ChannelException("Bad message size")
            val sealed = ByteArray(len).also { inp.readFully(it) }
            val plain = try { open(recvKey, nonce(recvPrefix, recvCounter), sealed) } catch (e: Exception) { throw ChannelException("Message did not authenticate", e) }
            recvCounter++
            return try { Wire.decode(plain) } catch (e: WireException) { throw ChannelException(e.message ?: "Bad message", e) }
        } catch (e: ChannelException) {
            close(); throw e
        } catch (e: IOException) {
            close(); throw ChannelException("Connection lost", e)
        }
    }

    override fun close() { closed = true; duplex.close() }

    internal companion object {
        const val MAX_SEALED = Wire.MAX_BODY + 80 * 1024
        fun nonce(prefix: ByteArray, counter: Long): ByteArray {
            val n = ByteArray(12)
            System.arraycopy(prefix, 0, n, 0, 4)
            for (i in 0 until 8) n[4 + i] = (counter ushr (56 - 8 * i)).toByte()
            return n
        }
        fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); doFinal(plain) }
        fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); doFinal(sealed) }
    }
}

object SecureChannel {
    private val MAGIC = byteArrayOf('U'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())
    const val T_AUTH = 1
    const val T_READY = 2
    const val T_PAIR = 3
    const val T_PAIR_OK = 4
    const val T_ERROR = 127

    private class Hello(val raw: ByteArray, val purpose: Purpose, val ephemeral: ByteArray)

    /** The side that connects. [verifyPeer] decides, before this side reveals itself, whether the host is the one it expected. */
    fun initiate(duplex: Duplex, signer: Signer, purpose: Purpose, verifyPeer: (PeerIdentity) -> Boolean): SecureSession {
        try {
            val eph = newEphemeral()
            val mine = buildHello(purpose, eph.public.encoded)
            writeRaw(duplex.output, mine.raw)
            val theirs = parseHello(readRaw(duplex.input))
            if (theirs.purpose != purpose) throw ChannelException("Host answered with another purpose")
            val keys = derive(eph, theirs.ephemeral, mine.raw, theirs.raw)
            val session = SecureSession(PeerIdentity(ByteArray(0)), purpose, keys.transcript, true, duplex, keys.i2r, keys.pi, keys.r2i, keys.pr)
            // The responder introduces itself first, so this side reveals nothing to a host it does not expect.
            val auth = readAuth(session, Role.RESPONDER)
            if (!verifyPeer(auth)) { duplex.close(); throw ChannelException("This is not the device that was expected") }
            session.bindPeer(auth)
            sendAuth(session, signer, Role.INITIATOR)
            val real = session
            val ready = real.receive()
            if (ready.type == T_ERROR) throw ChannelException(ready["msg"] ?: "The other device refused the connection")
            if (ready.type != T_READY) throw ChannelException("Unexpected message")
            return real
        } catch (e: ChannelException) { duplex.close(); throw e }
        catch (e: IOException) { duplex.close(); throw ChannelException("Couldn't connect", e) }
        catch (e: Exception) { duplex.close(); throw ChannelException("Handshake failed", e) }
    }

    /** The side that listens. [accept] sees who is calling and why; returning false refuses (the caller is told, then disconnected). */
    fun respond(duplex: Duplex, signer: Signer, accept: (Purpose, PeerIdentity) -> Boolean): SecureSession {
        try {
            val theirs = parseHello(readRaw(duplex.input))
            val eph = newEphemeral()
            val mine = buildHello(theirs.purpose, eph.public.encoded)
            writeRaw(duplex.output, mine.raw)
            val keys = derive(eph, theirs.ephemeral, theirs.raw, mine.raw)
            val session = SecureSession(PeerIdentity(ByteArray(0)), theirs.purpose, keys.transcript, false, duplex, keys.r2i, keys.pr, keys.i2r, keys.pi)
            sendAuth(session, signer, Role.RESPONDER)
            val auth = readAuth(session, Role.INITIATOR)
            session.bindPeer(auth)
            if (!accept(theirs.purpose, auth)) {
                runCatching { session.send(Frame(T_ERROR, fields = mapOf("msg" to "This device is not allowed to connect"))) }
                duplex.close()
                throw ChannelException("Refused ${auth.deviceId}")
            }
            session.send(Frame(T_READY))
            return session
        } catch (e: ChannelException) { duplex.close(); throw e }
        catch (e: IOException) { duplex.close(); throw ChannelException("Couldn't connect", e) }
        catch (e: Exception) { duplex.close(); throw ChannelException("Handshake failed", e) }
    }

    // ---- Steps -------------------------------------------------------------------------------------------

    private enum class Role(val label: String) { INITIATOR("UF1 auth initiator"), RESPONDER("UF1 auth responder") }

    private fun sendAuth(s: SecureSession, signer: Signer, role: Role) {
        val sig = signer.sign(role.label.toByteArray() + s.transcript)
        s.send(Frame(T_AUTH, fields = mapOf("pk" to Crypto.b64(signer.publicKey), "sig" to Crypto.b64(sig))))
    }

    private fun readAuth(s: SecureSession, role: Role): PeerIdentity {
        val f = s.receive()
        if (f.type != T_AUTH) throw ChannelException("Expected identity")
        val pk = try { Crypto.unb64(f["pk"] ?: throw ChannelException("No key")) } catch (e: IllegalArgumentException) { throw ChannelException("Bad key") }
        val sig = try { Crypto.unb64(f["sig"] ?: throw ChannelException("No signature")) } catch (e: IllegalArgumentException) { throw ChannelException("Bad signature") }
        val key = publicKeyOf(pk)
        val ok = try { Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(role.label.toByteArray() + s.transcript); verify(sig) } } catch (e: Exception) { false }
        if (!ok) throw ChannelException("The other device could not prove who it is")
        return PeerIdentity(pk)
    }

    private fun newEphemeral(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun publicKeyOf(encoded: ByteArray): PublicKey {
        val key = try { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)) } catch (e: Exception) { throw ChannelException("Bad public key", e) }
        if (key !is ECPublicKey || key.params.curve.field.fieldSize != 256) throw ChannelException("Unsupported key type")
        return key
    }

    private class Keys(val transcript: ByteArray, val i2r: ByteArray, val r2i: ByteArray, val pi: ByteArray, val pr: ByteArray)

    private fun derive(mine: KeyPair, theirPublic: ByteArray, helloInitiator: ByteArray, helloResponder: ByteArray): Keys {
        val secret = KeyAgreement.getInstance("ECDH").run { init(mine.private); doPhase(publicKeyOf(theirPublic), true); generateSecret() }
        val transcript = Crypto.sha256(helloInitiator, helloResponder)
        val okm = Crypto.hkdf(transcript, secret, "UF1 keys".toByteArray(), 72)
        return Keys(transcript, okm.copyOfRange(0, 32), okm.copyOfRange(32, 64), okm.copyOfRange(64, 68), okm.copyOfRange(68, 72))
    }

    private fun buildHello(purpose: Purpose, ephemeral: ByteArray): Hello {
        val raw = MAGIC + byteArrayOf(purpose.code.toByte()) + ephemeral + Crypto.randomBytes(32)
        return Hello(raw, purpose, ephemeral)
    }

    private fun parseHello(raw: ByteArray): Hello {
        if (raw.size < 4 + 32 + 60 || !raw.copyOfRange(0, 3).contentEquals(MAGIC)) throw ChannelException("This is not a Personal Server device")
        val purpose = Purpose.of(raw[3].toInt()) ?: throw ChannelException("Unknown purpose")
        return Hello(raw, purpose, raw.copyOfRange(4, raw.size - 32))
    }

    private fun writeRaw(out: OutputStream, bytes: ByteArray) {
        DataOutputStream(out).apply { writeShort(bytes.size); write(bytes); flush() }
    }

    private fun readRaw(input: InputStream): ByteArray {
        val d = DataInputStream(input)
        val n = d.readUnsignedShort()
        if (n > 512) throw ChannelException("Bad hello")
        return ByteArray(n).also { d.readFully(it) }
    }
}
