package com.personalserver.app.device

import java.net.URLDecoder
import java.net.URLEncoder

/** Where a device can be reached on the local network. */
data class Endpoint(val host: String, val port: Int) {
    override fun toString() = "$host:$port"
    companion object {
        fun parse(text: String): Endpoint? {
            val i = text.lastIndexOf(':')
            if (i <= 0) return null
            val port = text.substring(i + 1).toIntOrNull() ?: return null
            return if (port in 1..65535) Endpoint(text.substring(0, i), port) else null
        }
    }
}

/**
 * What the device that shows the QR code puts in it: who it is (the fingerprint of its key), a one-time secret, when the code stops
 * working, and where to connect. The scanning device checks the fingerprint against the key the host proves it holds, so the QR code
 * is what makes sure it pairs with the phone in front of it and not with someone else on the same Wi-Fi.
 */
class PairingLink(
    val name: String,
    /** Base32 of the start of the host's device id: 26 characters from a QR code, 16 when typed. */
    val fingerprint: String,
    val code: ByteArray,
    val expiresAt: Long,
    val endpoints: List<Endpoint>
) {
    fun matches(peer: PeerIdentity): Boolean = fingerprintOf(peer.deviceId).startsWith(fingerprint.uppercase().replace("-", ""))

    /** The text inside the QR code. */
    fun toQrText(): String = listOf(
        "UF1",
        "n=" + URLEncoder.encode(name, "UTF-8"),
        "f=$fingerprint",
        "c=" + Crypto.base32(code),
        "t=${expiresAt / 1000}",
        "e=" + endpoints.joinToString("|")
    ).joinToString(";")

    /** What to type when the camera is not an option: 16 characters of fingerprint and 26 of code, in groups. */
    fun toTypedCode(): String = group(fingerprint.take(16) + Crypto.base32(code))

    companion object {
        const val FINGERPRINT_QR = 26
        const val FINGERPRINT_TYPED = 16

        fun fingerprintOf(deviceId: String): String {
            val raw = deviceId.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            return Crypto.base32(raw)
        }

        private fun group(s: String) = s.chunked(6).joinToString("-")

        fun parseQr(text: String): PairingLink? {
            return try {
                val parts = text.trim().split(';')
                if (parts.firstOrNull() != "UF1") return null
                val m = parts.drop(1).mapNotNull { p -> p.indexOf('=').takeIf { it > 0 }?.let { p.substring(0, it) to p.substring(it + 1) } }.toMap()
                val code = Crypto.unbase32(m["c"] ?: return null)
                if (code.size < 16) return null
                PairingLink(
                    name = URLDecoder.decode(m["n"] ?: "", "UTF-8"), fingerprint = (m["f"] ?: return null).uppercase(), code = code.copyOf(16),
                    expiresAt = (m["t"]?.toLongOrNull() ?: return null) * 1000, endpoints = (m["e"] ?: "").split('|').mapNotNull { Endpoint.parse(it) }
                )
            } catch (_: Exception) { null }
        }

        /** Parses what a person typed (dashes and spaces ignored). The endpoint is not in it: the phone finds the host by its name on the network. */
        fun parseTyped(text: String, expiresAt: Long = Long.MAX_VALUE): PairingLink? {
            val clean = text.uppercase().filter { it.isLetterOrDigit() }
            if (clean.length != FINGERPRINT_TYPED + 26) return null
            return try {
                PairingLink("", clean.take(FINGERPRINT_TYPED), Crypto.unbase32(clean.substring(FINGERPRINT_TYPED)).copyOf(16), expiresAt, emptyList())
            } catch (_: Exception) { null }
        }
    }
}

/** The one pairing code a device currently offers. It works once, for at most [ttlMs], and dies after [MAX_ATTEMPTS] wrong proofs. */
class PairingOffer(val code: ByteArray, val expiresAt: Long) {
    @Volatile var attempts = 0
        private set
    @Volatile var used = false
        private set

    @Synchronized fun isOpen(now: Long): Boolean = !used && attempts < MAX_ATTEMPTS && now < expiresAt

    @Synchronized fun fail() { attempts++ }
    @Synchronized fun consume() { used = true }

    companion object { const val MAX_ATTEMPTS = 3 }
}

object Pairing {
    const val TTL_MS = 2 * 60 * 1000L

    /** A name from the other phone, as safe to show: no control characters, at most 40 characters, never empty. */
    fun cleanName(raw: String?): String = raw.orEmpty().filter { !it.isISOControl() }.trim().take(40).ifEmpty { "Paired device" }

    fun newOffer(now: Long = System.currentTimeMillis(), ttlMs: Long = TTL_MS) = PairingOffer(Crypto.randomBytes(16), now + ttlMs)

    /** The proof that the scanning device knows the code: an HMAC over this very handshake and both keys. */
    fun proof(code: ByteArray, transcript: ByteArray, initiatorKey: ByteArray, responderKey: ByteArray): ByteArray =
        Crypto.hmac(code, "UF1 pair".toByteArray(), transcript, initiatorKey, responderKey)

    /**
     * The scanning side: connect over [duplex] (already open to the host), check the host is the one in [link], prove the code, and on
     * success return the host as a trusted device. Nothing is stored here; the caller stores it.
     */
    fun scan(
        duplex: Duplex, signer: Signer, link: PairingLink, myName: String, now: Long = System.currentTimeMillis(),
        /** The port this device listens on (0 = none yet). The showing phone pairs it with the address the connection came from, so it can find this device later without a network search. */
        myPort: Int = 0
    ): TrustedDevice {
        if (now >= link.expiresAt) throw ChannelException("This code has expired. Ask the other phone for a new one.")
        val session = SecureChannel.initiate(duplex, signer, Purpose.PAIR) { link.matches(it) }
        try {
            val p = proof(link.code, session.transcript, signer.publicKey, session.peer.publicKey)
            val fields = HashMap<String, String>()
            fields["name"] = myName; fields["proof"] = Crypto.b64(p)
            if (myPort in 1..65535) fields["port"] = myPort.toString()
            session.send(Frame(SecureChannel.T_PAIR, fields = fields))
            val answer = session.receive()
            if (answer.type == SecureChannel.T_ERROR) throw ChannelException(answer["msg"] ?: "The other phone refused the code")
            if (answer.type != SecureChannel.T_PAIR_OK) throw ChannelException("Unexpected answer")
            return TrustedDevice(session.peer.deviceId, cleanName(answer["name"]).takeIf { it != "Paired device" } ?: cleanName(link.name), session.peer.publicKey, now)
        } finally { session.close() }
    }

    /** The showing side, for one PAIR session that [SecureChannel.respond] has already authenticated. Returns the new device or null when refused. */
    fun accept(
        session: SecureSession, signer: Signer, offer: PairingOffer, myName: String, now: Long = System.currentTimeMillis(),
        /** Stores the new device. Called BEFORE the scanner is told it worked, so its first real connection is never refused for a race. */
        store: (TrustedDevice) -> Unit = {},
        /** The address the scanner connected from (IPv4 text), when known. With the port the scanner sent it becomes the scanner's address for [onEndpoint]. */
        peerHost: String? = null,
        onEndpoint: (TrustedDevice, Endpoint) -> Unit = { _, _ -> }
    ): TrustedDevice? {
        try {
            val f = session.receive()
            if (f.type != SecureChannel.T_PAIR) return null
            if (!offer.isOpen(now)) { session.send(Frame(SecureChannel.T_ERROR, fields = mapOf("msg" to "This code has expired or was already used"))); return null }
            val given = try { Crypto.unb64(f["proof"].orEmpty()) } catch (_: IllegalArgumentException) { ByteArray(0) }
            val expected = proof(offer.code, session.transcript, session.peer.publicKey, signer.publicKey)
            if (!Crypto.constantTimeEquals(given, expected)) {
                offer.fail()
                session.send(Frame(SecureChannel.T_ERROR, fields = mapOf("msg" to "The code is not right")))
                return null
            }
            offer.consume()
            val device = TrustedDevice(session.peer.deviceId, cleanName(f["name"]), session.peer.publicKey, now)
            store(device)
            val port = f["port"]?.toIntOrNull()
            if (peerHost != null && port != null && port in 1..65535) onEndpoint(device, Endpoint(peerHost, port))
            session.send(Frame(SecureChannel.T_PAIR_OK, fields = mapOf("name" to myName)))
            return device
        } finally { session.close() }
    }
}
