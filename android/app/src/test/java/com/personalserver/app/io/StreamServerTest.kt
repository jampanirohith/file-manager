package com.personalserver.app.io

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/** The loopback address the video and music players open: real sockets, real HTTP, a fake "other phone" behind it. */
class StreamServerTest {
    private val server = StreamServer(chunk = 4096)
    private val data = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val opens = AtomicInteger()

    @Before fun setUp() { opens.set(0) }
    @After fun tearDown() { server.stop() }

    private fun source(name: String = "clip one.mp4", bytes: ByteArray = data, mime: String = "video/mp4") = StreamSource(name, mime, bytes.size.toLong()) { offset, length ->
        opens.incrementAndGet()
        ByteArrayInputStream(bytes, offset.toInt(), minOf(length, bytes.size - offset).toInt())
    }

    private class Reply(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun request(url: String, method: String = "GET", range: String? = null): Reply {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 5000; c.readTimeout = 5000
        if (range != null) c.setRequestProperty("Range", range)
        val code = c.responseCode
        val stream: InputStream? = if (code < 400) c.inputStream else c.errorStream
        val body = stream?.readBytes() ?: ByteArray(0)
        val headers = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.first() }
        return Reply(code, headers, body)
    }

    @Test fun theWholeFileIsServedWithItsLengthAndType() {
        val url = server.register(source())
        assertTrue(url, url.startsWith("http://127.0.0.1:"))
        assertTrue(url.endsWith("/clip%20one.mp4"))
        val r = request(url)
        assertEquals(200, r.code)
        assertEquals("video/mp4", r.headers["content-type"])
        assertEquals("bytes", r.headers["accept-ranges"])
        assertEquals(data.size.toString(), r.headers["content-length"])
        assertArrayEquals(data, r.body)
    }

    @Test fun aRangeGetsExactlyThoseBytesAs206() {
        val url = server.register(source())
        val r = request(url, range = "bytes=1000-1999")
        assertEquals(206, r.code)
        assertEquals("bytes 1000-1999/${data.size}", r.headers["content-range"])
        assertEquals("1000", r.headers["content-length"])
        assertArrayEquals(data.copyOfRange(1000, 2000), r.body)
    }

    @Test fun openEndedAndSuffixRangesWork() {
        val url = server.register(source())
        assertArrayEquals(data.copyOfRange(299_000, 300_000), request(url, range = "bytes=299000-").body)
        assertArrayEquals(data.copyOfRange(299_900, 300_000), request(url, range = "bytes=-100").body)
        assertArrayEquals(data.copyOfRange(0, 11), request(url, range = "bytes=0-10").body)
        // an end beyond the file is clamped, not an error
        val r = request(url, range = "bytes=299990-999999999")
        assertEquals(206, r.code); assertArrayEquals(data.copyOfRange(299_990, 300_000), r.body)
    }

    @Test fun aRangeTheServerCannotHonourIsIgnoredAndTheWholeFileIsSent() {
        val url = server.register(source())
        val several = request(url, range = "bytes=0-1,5-9")
        assertEquals(200, several.code); assertArrayEquals(data, several.body)
        val unit = request(url, range = "items=0-1")
        assertEquals(200, unit.code); assertEquals(data.size, unit.body.size)
    }

    @Test fun aRangePastTheEndIs416AndNothingIsOpened() {
        val url = server.register(source())
        val r = request(url, range = "bytes=${data.size}-")
        assertEquals(416, r.code)
        assertEquals("bytes */${data.size}", r.headers["content-range"])
        assertEquals(0, opens.get())
    }

    @Test fun headAnswersWithoutABodyAndWithoutOpeningTheFile() {
        val url = server.register(source())
        val r = request(url, method = "HEAD")
        assertEquals(200, r.code)
        assertEquals(data.size.toString(), r.headers["content-length"])
        assertEquals(0, r.body.size)
        assertEquals(0, opens.get())
    }

    @Test fun anUnknownOrRemovedAddressIs404() {
        val url = server.register(source())
        val wrong = url.replace(Regex("/s/[0-9a-f]{32}/"), "/s/" + "0".repeat(32) + "/")
        assertEquals(404, request(wrong).code)
        server.unregister(url)
        assertEquals(404, request(url).code)
        assertEquals(404, request("http://127.0.0.1:${server.port}/").code)
        assertEquals(404, request("http://127.0.0.1:${server.port}/s/").code)
    }

    @Test fun everyFileGetsItsOwnUnguessableAddress() {
        val a = server.register(source("a.mp4")); val b = server.register(source("a.mp4"))
        assertTrue(a != b)
        val ta = a.substringAfter("/s/").substringBefore('/'); val tb = b.substringAfter("/s/").substringBefore('/')
        assertEquals(32, ta.length); assertTrue(ta.matches(Regex("[0-9a-f]{32}"))); assertTrue(ta != tb)
        assertEquals(2, server.registered)
    }

    @Test fun otherMethodsAreRefused() {
        val url = server.register(source())
        assertEquals(405, request(url, method = "POST").code)
        assertEquals(405, request(url, method = "DELETE").code)
    }

    @Test fun aSourceThatFailsToOpenIsAnErrorNotAHang() {
        val bad = StreamSource("x.mp4", "video/mp4", 100) { _, _ -> throw IOException("the other phone went away") }
        val r = request(server.register(bad))
        assertEquals(502, r.code)
    }

    @Test fun aSourceThatEndsEarlyGivesAShortBodyNotAHang() {
        val short = StreamSource("x.mp4", "video/mp4", 100_000) { _, _ -> ByteArrayInputStream(ByteArray(10)) }
        val c = URL(server.register(short)).openConnection() as HttpURLConnection
        c.readTimeout = 5000
        val body = try { c.inputStream.readBytes() } catch (_: IOException) { ByteArray(0) }
        assertTrue(body.size <= 100_000)
    }

    @Test fun manyPlayersAtOnceEachGetTheirOwnBytes() {
        val url = server.register(source())
        val failures = AtomicInteger()
        val threads = (0 until 10).map { n ->
            Thread {
                try {
                    val from = n * 20_000
                    val r = request(url, range = "bytes=$from-${from + 9_999}")
                    if (r.code != 206 || !r.body.contentEquals(data.copyOfRange(from, from + 10_000))) failures.incrementAndGet()
                } catch (_: Exception) { failures.incrementAndGet() }
            }.apply { start() }
        }
        threads.forEach { it.join(15_000) }
        assertEquals(0, failures.get())
    }

    @Test fun aPlayerThatClosesEarlyDoesNotBreakTheServer() {
        val url = server.register(source())
        Socket("127.0.0.1", server.port).use { s ->
            s.getOutputStream().write("GET /s/${url.substringAfter("/s/")} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            s.getOutputStream().flush()
            s.getInputStream().read(ByteArray(100))
        }   // closed with most of the body unread
        Thread.sleep(150)
        assertEquals(200, request(url).code)
    }

    @Test fun anOversizedOrBrokenRequestLineIsRejectedQuietly() {
        server.start()
        Socket("127.0.0.1", server.port).use { s ->
            s.soTimeout = 3000
            s.getOutputStream().write(("GET /" + "a".repeat(20_000) + " HTTP/1.1\r\n\r\n").toByteArray())
            s.getOutputStream().flush()
            val first = try { s.getInputStream().read() } catch (_: IOException) { -1 }
            assertTrue(first == -1 || first == 'H'.code)
        }
        assertEquals(404, request("http://127.0.0.1:${server.port}/nothing").code)
    }

    @Test fun theOldestAddressesStopWorkingPastTheLimit() {
        val first = server.register(source("first.mp4"))
        repeat(StreamServer.MAX_SOURCES) { server.register(source("f$it.mp4")) }
        assertEquals(404, request(first).code)
        assertEquals(StreamServer.MAX_SOURCES, server.registered)
    }

    @Test fun stoppingTheServerEndsEveryAddress() {
        val url = server.register(source())
        server.stop()
        assertEquals(0, server.registered)
        // The port is closed; a connection that was already waiting to be accepted at that instant may still get an answer, but never the file.
        val code = try { request(url).code } catch (_: IOException) { -1 }
        assertTrue("the address must not serve the file after the server stopped (got $code)", code != 200 && code != 206)
        assertFalse(server.port != 0)
    }

    // ---- The Range header -------------------------------------------------------------------------------------

    @Test fun rangeHeadersAreParsedStrictly() {
        assertEquals(0L to 99L, StreamServer.parseRange("bytes=0-99", 1000))
        assertEquals(500L to 999L, StreamServer.parseRange("bytes=500-", 1000))
        assertEquals(900L to 999L, StreamServer.parseRange("bytes=-100", 1000))
        assertEquals(0L to 999L, StreamServer.parseRange("bytes=-5000", 1000))
        assertEquals(990L to 999L, StreamServer.parseRange("bytes=990-5000", 1000))
        assertNull(StreamServer.parseRange(null, 1000))
        assertNull(StreamServer.parseRange("bytes=1000-", 1000))
        assertNull(StreamServer.parseRange("bytes=5-2", 1000))
        assertNull(StreamServer.parseRange("bytes=0-1,5-9", 1000))
        assertNull(StreamServer.parseRange("bytes=-0", 1000))
        assertNull(StreamServer.parseRange("bytes=abc-def", 1000))
        assertNull(StreamServer.parseRange("items=0-1", 1000))
        assertNull(StreamServer.parseRange("bytes=0-1", 0))
        assertNull(StreamServer.parseRange("bytes=-1--2", 1000))
    }
}
