package com.personalserver.app.device

import java.net.ServerSocket
import java.net.Socket

/** Helpers shared by the device-layer tests: real loopback sockets, so framing and timing behave like the real thing. */
object TestSupport {
    class Pair2(val client: Socket, val server: Socket) {
        fun close() { runCatching { client.close() }; runCatching { server.close() } }
    }

    fun socketPair(): Pair2 {
        ServerSocket(0).use { ss ->
            val client = Socket("127.0.0.1", ss.localPort)
            val server = ss.accept()
            client.soTimeout = 10_000; server.soTimeout = 10_000
            return Pair2(client, server)
        }
    }

    /** Runs [serverSide] on a thread and returns its result (or the exception it threw) after [clientSide] finished. */
    fun <A, B> both(clientSide: () -> A, serverSide: () -> B): Pair<Result<A>, Result<B>> {
        var server: Result<B>? = null
        val t = Thread { server = runCatching(serverSide) }.apply { isDaemon = true; start() }
        val client = runCatching(clientSide)
        t.join(15_000)
        return client to (server ?: Result.failure(IllegalStateException("server side did not finish")))
    }

    /** A relay between a client and a server socket that can change the bytes passing through, to simulate an attacker on the network. */
    class Relay(private val toServerMutator: (index: Long, byte: Int) -> Int = { _, b -> b }, private val duplicateAfter: Long = -1) {
        private val listener = ServerSocket(0)
        val port: Int get() = listener.localPort
        @Volatile var upstreamPort = 0
        private val sockets = mutableListOf<Socket>()

        fun start() {
            Thread {
                try {
                    val front = listener.accept(); val back = Socket("127.0.0.1", upstreamPort)
                    synchronized(sockets) { sockets += front; sockets += back }
                    pump(front, back, mutate = true)
                    pump(back, front, mutate = false)
                } catch (_: Exception) { }
            }.apply { isDaemon = true; start() }
        }

        private fun pump(from: Socket, to: Socket, mutate: Boolean) {
            Thread {
                try {
                    var index = 0L
                    val inp = from.getInputStream(); val out = to.getOutputStream()
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (mutate) for (i in 0 until n) buf[i] = toServerMutator(index++, buf[i].toInt() and 0xFF).toByte()
                        out.write(buf, 0, n); out.flush()
                    }
                } catch (_: Exception) { } finally { runCatching { to.shutdownOutput() } }
            }.apply { isDaemon = true; start() }
        }

        fun close() { runCatching { listener.close() }; synchronized(sockets) { sockets.forEach { runCatching { it.close() } } } }
    }
}
