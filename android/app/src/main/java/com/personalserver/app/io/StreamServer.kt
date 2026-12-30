package com.personalserver.app.io

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One file that can be played while it is still being fetched: a video on another phone, a song in Drive. */
class StreamSource(
    val name: String,
    val mime: String,
    /** Exact length in bytes. A stream without a known length cannot be seeked, so it is not served. */
    val size: Long,
    /** Opens bytes [offset, offset + length) of the file. The server closes the stream. */
    val open: (offset: Long, length: Long) -> InputStream
)

/**
 * A tiny HTTP server on 127.0.0.1 that turns "read a range of a remote file" into an address a player can open. The video and music
 * players take an address, seek by asking for byte ranges, and know nothing about paired phones or Drive; this is the one place that
 * connects them, so a video starts playing after its first few hundred kilobytes instead of after the whole download.
 *
 * Only this phone can reach it (loopback), each file has its own unguessable address (16 random bytes) that stops working when it is
 * [unregister]ed, and only GET and HEAD with a single byte range are understood. Plain java.net: unit tested over a real socket.
 */
class StreamServer(
    private val chunk: Int = 128 * 1024,
    /** How long the other side gets to deliver the first bytes before the player is told 504, instead of waiting in silence. */
    private val firstByteTimeoutMs: Long = 20_000,
    /** One short line per notable event (a request that failed or timed out), for the diagnostics report. Not called with file contents. */
    private val log: (String) -> Unit = { }
) {
    private val sources = ConcurrentHashMap<String, StreamSource>()
    private val order = java.util.ArrayDeque<String>()
    private val random = SecureRandom()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "uv-stream").apply { isDaemon = true } }
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null

    @Volatile var port: Int = 0
        private set

    /** Starts listening if not already (on a free port); returns the port. */
    @Synchronized fun start(): Int {
        if (running.get()) return port
        val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        server = s; port = s.localPort; running.set(true)
        pool.execute { acceptLoop(s) }
        return port
    }

    @Synchronized fun stop() {
        running.set(false)
        try { server?.close() } catch (_: IOException) { }
        server = null; port = 0
        sources.clear(); synchronized(order) { order.clear() }
    }

    /** Makes [source] available and returns its address. Starts the server on first use. */
    fun register(source: StreamSource): String {
        val p = start()
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        sources[token] = source
        synchronized(order) {
            order.addLast(token)
            // A long session of browsing videos must not collect addresses forever: the oldest stop working past this many.
            while (order.size > MAX_SOURCES) sources.remove(order.removeFirst())
        }
        return "http://127.0.0.1:$p/s/$token/" + URLEncoder.encode(source.name.ifEmpty { "file" }, "UTF-8").replace("+", "%20")
    }

    fun unregisterAll() { sources.clear(); synchronized(order) { order.clear() } }

    fun unregister(url: String) {
        val token = url.substringAfter("/s/", "").substringBefore('/')
        if (token.isNotEmpty()) sources.remove(token)
    }

    val registered: Int get() = sources.size

    private fun acceptLoop(s: ServerSocket) {
        while (running.get()) {
            val client = try { s.accept() } catch (_: IOException) { return }
            pool.execute { try { serve(client) } catch (_: Exception) { } finally { try { client.close() } catch (_: IOException) { } } }
        }
    }

    private class Request(val method: String, val path: String, val range: String?)

    private fun readRequest(input: InputStream): Request? {
        fun line(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString().trimEnd('\r')
                if (sb.length > 8192) return null
                sb.append(c.toChar())
            }
        }
        val first = line() ?: return null
        val parts = first.split(' ')
        if (parts.size < 2) return null
        var range: String? = null
        var count = 0
        while (true) {
            val h = line() ?: return null
            if (h.isEmpty()) break
            if (++count > 64) return null
            if (h.startsWith("range:", ignoreCase = true)) range = h.substring(6).trim()
        }
        return Request(parts[0].uppercase(), parts[1], range)
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 30_000
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        val req = readRequest(input) ?: return respond(out, 400, "Bad Request")
        if (req.method != "GET" && req.method != "HEAD") return respond(out, 405, "Method Not Allowed", extra = "Allow: GET, HEAD\r\n")
        val token = req.path.substringAfter("/s/", "").substringBefore('/').substringBefore('?')
        val src = sources[token] ?: return respond(out, 404, "Not Found")
        val size = src.size

        // A Range this server cannot honour as written (another unit, several ranges) is ignored and the whole file is sent, as HTTP allows;
        // a single byte range that lies outside the file is the one case answered with 416.
        val ranged = req.range != null && req.range.trim().startsWith("bytes=") && ',' !in req.range
        val window = if (ranged) parseRange(req.range, size) else null
        if (window == null && ranged) return respond(out, 416, "Range Not Satisfiable", extra = "Content-Range: bytes */$size\r\n")
        val start = window?.first ?: 0L
        val end = window?.second ?: (size - 1)   // inclusive
        val length = if (size == 0L) 0L else end - start + 1

        // Get the first bytes before sending any header: if the other phone or Drive cannot be reached, or does not answer in time, the
        // player is told so with a status. A stream that stays silent used to leave the player on a black screen.
        val buf = ByteArray(chunk)
        var data: InputStream? = null
        var firstBytes = 0
        if (req.method != "HEAD" && length > 0L) {
            data = try { src.open(start, length) } catch (e: Exception) { log("${src.name}: could not be opened (${e.message?.take(80)})"); return respond(out, 502, "Bad Gateway") }
            val stream = data
            val firstRead = pool.submit<Int> { stream.read(buf, 0, minOf(buf.size.toLong(), length).toInt()) }
            firstBytes = try { firstRead.get(firstByteTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
            catch (e: java.util.concurrent.TimeoutException) {
                firstRead.cancel(true); closeQuietly(stream)
                log("${src.name}: no data after ${firstByteTimeoutMs / 1000} s from offset $start")
                return respond(out, 504, "Gateway Timeout")
            } catch (e: Exception) {
                closeQuietly(stream)
                log("${src.name}: the first read failed (${(e.cause ?: e).message?.take(80)})")
                return respond(out, 502, "Bad Gateway")
            }
            if (firstBytes <= 0) { closeQuietly(stream); log("${src.name}: ended before the first byte at offset $start"); return respond(out, 502, "Bad Gateway") }
        }

        val head = StringBuilder()
        head.append(if (window != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: ").append(src.mime.ifEmpty { "application/octet-stream" }).append("\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        head.append("Content-Length: ").append(length).append("\r\n")
        if (window != null) head.append("Content-Range: bytes $start-$end/$size\r\n")
        head.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
        try { out.write(head.toString().toByteArray(Charsets.ISO_8859_1)) } catch (e: SocketException) { data?.let { closeQuietly(it) }; return }
        if (data == null) { out.flush(); return }

        data.use { stream ->
            var left = length
            try { out.write(buf, 0, firstBytes) } catch (_: SocketException) { return }
            left -= firstBytes
            while (left > 0) {
                val n = stream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break   // the source ended early: close, the player sees a short body and asks again
                try { out.write(buf, 0, n) } catch (_: SocketException) { return }   // the player went away (a seek or a close)
                left -= n
            }
            out.flush()
        }
    }

    private fun closeQuietly(c: java.io.Closeable) { try { c.close() } catch (_: Exception) { } }

    private fun respond(out: OutputStream, code: Int, text: String, extra: String = "") {
        out.write("HTTP/1.1 $code $text\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    companion object {
        const val MAX_SOURCES = 300

        /**
         * The first and last byte (inclusive) a Range header asks for, or null when it is absent or cannot be met. `bytes=a-b`, `bytes=a-`
         * and `bytes=-n` (the last n bytes) are understood; several ranges in one request are not.
         */
        fun parseRange(header: String?, size: Long): Pair<Long, Long>? {
            if (header == null || size <= 0) return null
            val spec = header.trim().removePrefix("bytes=").takeIf { header.trim().startsWith("bytes=") } ?: return null
            if (',' in spec) return null
            val dash = spec.indexOf('-'); if (dash < 0) return null
            val a = spec.substring(0, dash).trim(); val b = spec.substring(dash + 1).trim()
            return try {
                when {
                    a.isEmpty() -> { val n = b.toLong(); if (n <= 0) null else (maxOf(0L, size - n) to size - 1) }
                    else -> {
                        val from = a.toLong()
                        if (from >= size || from < 0) null
                        else { val to = if (b.isEmpty()) size - 1 else minOf(b.toLong(), size - 1); if (to < from) null else from to to }
                    }
                }
            } catch (_: NumberFormatException) { null }
        }
    }
}
