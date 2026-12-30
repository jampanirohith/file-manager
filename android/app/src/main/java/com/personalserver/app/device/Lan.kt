package com.personalserver.app.device

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Accepts connections from paired devices on the local network. Each connection goes through [SecureChannel.respond]: a session is
 * served only for a device in the [trust] store (and only while [sharing] is on); a pairing connection is served only while an offer is
 * open. Everything else is closed before a single file name is revealed.
 */
class LanHost(
    private val signer: Signer,
    private val trust: TrustStore,
    private val deviceName: () -> String,
    /**
     * Asked on every request, so a session that is already open sees a change at once (sharing turned on). The list may differ from one
     * call to the next, but a handler that remembers something between requests (an upload in progress) must be the same object each time.
     */
    private val handlers: () -> List<RequestHandler>,
    private val currentOffer: () -> PairingOffer?,
    private val onPaired: (TrustedDevice) -> Unit,
    private val sharing: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    /** A device that was just paired told us where it listens: its address as seen from here plus the port it sent. */
    private val onPeerEndpoint: (TrustedDevice, Endpoint) -> Unit = { _, _ -> }
) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool(Daemons.factory("uv-lan-conn"))
    private val live = CopyOnWriteArrayList<SecureSession>()

    val port: Int get() = server?.localPort ?: -1
    val isRunning: Boolean get() = server?.isClosed == false

    /** Starts listening on [port] (0 = any free one) and returns the port actually used. */
    fun start(port: Int = 0, bind: InetAddress? = null): Int {
        stop()
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(bind, port))
        server = s
        Daemons.thread("uv-lan-accept") {
            while (!s.isClosed) {
                val socket = try { s.accept() } catch (_: IOException) { break }
                try { pool.execute { serve(socket) } } catch (_: java.util.concurrent.RejectedExecutionException) { runCatching { socket.close() } }
            }
        }.start()
        return s.localPort
    }

    fun stop() {
        server?.let { runCatching { it.close() } }
        server = null
        live.forEach { it.close() }
        live.clear()
    }

    /** Ends every open session (sharing was turned off). */
    fun disconnectAll() { live.forEach { it.close() }; live.clear() }

    /** Ends the sessions of one device (it was just removed from the trust store). */
    fun disconnect(deviceId: String) { live.filter { it.peer.deviceId == deviceId }.forEach { it.close() } }

    private fun serve(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val session = SecureChannel.respond(SocketDuplex(socket), signer) { purpose, peer ->
                when (purpose) {
                    Purpose.SESSION -> sharing() && trust.get(peer.deviceId)?.publicKey?.contentEquals(peer.publicKey) == true
                    Purpose.PAIR -> currentOffer()?.isOpen(clock()) == true
                }
            }
            if (session.purpose == Purpose.PAIR) {
                val offer = currentOffer() ?: return
                val ip = (socket.inetAddress as? java.net.Inet4Address)?.hostAddress
                Pairing.accept(session, signer, offer, deviceName(), clock(), store = { trust.put(it) }, peerHost = ip, onEndpoint = onPeerEndpoint)?.let { onPaired(it) }
                return
            }
            socket.soTimeout = IDLE_TIMEOUT_MS
            live += session
            // The handlers are asked for again on every request, so turning "available" on takes effect in a session that is already open.
            try { HostLoop.serve(session) { handlers() } } finally { live -= session }
        } catch (_: ChannelException) {
        } catch (_: SocketTimeoutException) {
        } catch (_: IOException) {
        } finally { runCatching { socket.close() } }
    }

    companion object {
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val IDLE_TIMEOUT_MS = 70_000
    }
}

object LanClient {
    private const val CONNECT_TIMEOUT_MS = 4_000

    /** "192.168.1.5:40000 (timed out)" for the failure message: which address was tried and the short reason. */
    internal fun tried(endpoint: Endpoint, e: Exception): String {
        val reason = when (e) {
            is SocketTimeoutException -> "timed out"
            else -> (e.message ?: e.javaClass.simpleName).lineSequence().first().take(90)
        }
        return "${endpoint.host}:${endpoint.port} ($reason)"
    }

    private fun open(endpoint: Endpoint): Socket {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = LanHost.IDLE_TIMEOUT_MS
            return socket
        } catch (e: IOException) { runCatching { socket.close() }; throw e }
    }

    /** Opens a session to an already paired device and checks it is that device. Tries each address in turn. */
    fun connect(endpoints: List<Endpoint>, signer: Signer, expected: TrustedDevice): RpcClient {
        var last: Exception = IOException("No address")
        val tried = ArrayList<String>()
        for (endpoint in endpoints) {
            try {
                val session = SecureChannel.initiate(SocketDuplex(open(endpoint)), signer, Purpose.SESSION) { it.publicKey.contentEquals(expected.publicKey) }
                return RpcClient(session)
            } catch (e: Exception) { last = e; tried += tried(endpoint, e) }
        }
        throw if (last is ChannelException) last else ChannelException("Couldn't reach ${expected.name}" + if (tried.isEmpty()) "" else ". Tried " + tried.joinToString(", "), last)
    }

    /** Runs the pairing exchange against the address in [link] (or the first of [fallbackEndpoints] when a typed code has none). */
    fun pair(link: PairingLink, endpoints: List<Endpoint>, signer: Signer, myName: String, now: Long = System.currentTimeMillis(), myPort: Int = 0): TrustedDevice {
        var last: Exception = IOException("No address")
        val tried = ArrayList<String>()
        for (endpoint in endpoints.ifEmpty { link.endpoints }) {
            try { return Pairing.scan(SocketDuplex(open(endpoint)), signer, link, myName, now, myPort) } catch (e: Exception) { last = e; tried += tried(endpoint, e) }
        }
        throw if (last is ChannelException) last else ChannelException(
            "Couldn't reach the other phone" + (if (tried.isEmpty()) "" else " (tried " + tried.joinToString(", ") + ")") +
                ". Both phones need to be on the same Wi-Fi. Guest networks and some routers stop devices from talking to each other; a phone's hotspot always works.", last
        )
    }
}
