package com.filemanager.app.io

import com.filemanager.app.storage.StorageException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 3.5: a video that never starts. The tablet's log showed a black player that waited about eleven seconds for bytes that never came and
 * never said why. The address the player opens now answers with an error when the other device delivers nothing, and a probe reads the
 * first bytes before any player is started.
 */
class StreamStall35Test {
    private val servers = ArrayList<StreamServer>()
    private fun server(timeoutMs: Long): StreamServer = StreamServer(chunk = 4096, firstByteTimeoutMs = timeoutMs).also { servers += it }
    @After fun tearDown() { servers.forEach { it.stop() } }

    private fun codeOf(url: String): Int {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 8000
        return try { c.responseCode } finally { c.disconnect() }
    }

    private class Silent : InputStream() {
        override fun read(): Int { Thread.sleep(5_000); return -1 }
        override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(5_000); return -1 }
    }

    @Test fun aSourceThatDeliversNothingAnswers504InsteadOfHanging() {
        val s = server(300)
        val url = s.register(StreamSource("slow.mp4", "video/mp4", 10_000L) { _, _ -> Silent() })
        val started = System.currentTimeMillis()
        assertEquals(504, codeOf(url))
        assertTrue("answered long before the source did", System.currentTimeMillis() - started < 4_000)
    }

    @Test fun aSourceThatCannotBeOpenedAnswers502() {
        val s = server(2_000)
        val url = s.register(StreamSource("gone.mp4", "video/mp4", 10_000L) { _, _ -> throw IOException("the other phone said no") })
        assertEquals(502, codeOf(url))
    }

    @Test fun aSourceThatSendsNothingAnswers502() {
        val s = server(2_000)
        val url = s.register(StreamSource("empty.mp4", "video/mp4", 10_000L) { _, _ -> ByteArrayInputStream(ByteArray(0)) })
        assertEquals(502, codeOf(url))
    }

    @Test fun aWorkingSourceStillAnswers200() {
        val s = server(2_000)
        val bytes = ByteArray(20_000) { it.toByte() }
        val url = s.register(StreamSource("ok.mp4", "video/mp4", bytes.size.toLong()) { off, len -> ByteArrayInputStream(bytes, off.toInt(), minOf(len, bytes.size - off).toInt()) })
        assertEquals(200, codeOf(url))
    }

    @Test fun theProbeAcceptsAFileThatDeliversBytes() {
        assertNull(StreamProbe.check("Tablet", 2_000) { ByteArrayInputStream(ByteArray(100) { 1 }) })
    }

    @Test fun theProbeSaysWhenTheOtherDeviceDidNotAnswer() {
        val message = StreamProbe.check("Tablet", 300) { Silent() }
        assertTrue(message.orEmpty(), message.orEmpty().contains("Tablet didn't answer in time"))
    }

    @Test fun theProbePassesOnTheOtherDevicesOwnReason() {
        val message = StreamProbe.check("Tablet", 2_000) { throw StorageException(StorageException.Kind.DENIED, "Tablet isn't sharing its files yet.") }
        assertEquals("Tablet isn't sharing its files yet.", message)
    }

    @Test fun theProbeReportsAnEmptyFileAndAnUnreadableOne() {
        assertEquals("Tablet sent nothing for this file", StreamProbe.check("Tablet", 2_000) { ByteArrayInputStream(ByteArray(0)) })
        assertEquals("Couldn't read this file from Tablet", StreamProbe.check("Tablet", 2_000) { throw IOException("boom") })
    }
}
