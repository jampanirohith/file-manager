package com.personalserver.app.storage

import com.personalserver.app.hub.DriveAccounts
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** A copy from Google Drive or a paired phone must continue after the connection drops, not start again or stop. */
class ResumableInputTest {

    /** A remote file whose stream breaks after [breakAfter] bytes, [failures] times; every later stream is whole. */
    private class Flaky(
        val data: ByteArray,
        var failures: Int,
        val breakAfter: Int,
        val failure: () -> Exception = { IOException("connection reset") }
    ) : StorageProvider {
        override val id = "drive:test"; override val label = "Drive"; override val kind = LocationKind.DRIVE; override val rootId = "root"
        override val resumable = true
        val offsets = ArrayList<Long>()
        var revision: String? = "r1"
        var removed = false
        var sizeNow = data.size.toLong()

        private fun stream(from: Int): InputStream {
            offsets += from.toLong()
            val body = data.copyOfRange(from, data.size)
            val plain = ByteArrayInputStream(body)
            if (failures <= 0) return plain
            failures--
            val fail = failure
            return object : InputStream() {
                var read = 0
                override fun read(): Int { if (read >= breakAfter) throw fail(); read++; return plain.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (read >= breakAfter) throw fail()
                    val n = plain.read(b, off, minOf(len, breakAfter - read))
                    if (n > 0) read += n
                    return n
                }
            }
        }

        override fun getItem(itemId: String): StorageItem? = if (removed) null else StorageItem(id, itemId, "root", "movie.mp4", false, sizeNow, revision = revision)
        override fun listChildren(parentId: String) = emptyList<StorageItem>()
        override fun info(): StorageInfo? = null
        override fun openRead(itemId: String): InputStream = stream(0)
        override fun openRange(itemId: String, offset: Long, length: Long): InputStream = stream(offset.toInt())
        override fun openWrite(parentId: String, name: String, mime: String?, modifiedAt: Long): WriteSession = object : WriteSession {
            override val stream: OutputStream = java.io.ByteArrayOutputStream()
            override fun commit(): StorageItem = throw UnsupportedOperationException()
            override fun abort() {}
        }
        override fun createDirectory(parentId: String, name: String): StorageItem = throw UnsupportedOperationException()
        override fun rename(itemId: String, newName: String): StorageItem = throw UnsupportedOperationException()
        override fun delete(itemId: String) {}
        override fun pathChain(itemId: String): List<StorageItem> = emptyList()
    }

    private fun bytes(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    private class Clock { var now = 0L; val sleeps = ArrayList<Long>() }

    private fun policy(c: Clock, patience: Long = 20 * 60_000L) =
        RetryPolicy(patienceMs = patience, sleeper = { c.sleeps += it; c.now += it }, clock = { c.now }, jitter = { 0L })

    private fun input(p: Flaky, c: Clock, net: NetworkWait = NetworkWait.NONE, cancel: CancelToken = CancelToken(), md5: String? = null, onWait: (Boolean) -> Unit = {}, patience: Long = 20 * 60_000L) =
        ResumableInput(p, p.getItem("f")!!, cancel, net, policy(c, patience), 0L, md5, onWait)

    private fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun aDroppedConnectionContinuesWhereTheBytesStopped() {
        val data = bytes(10_000)
        val p = Flaky(data, failures = 2, breakAfter = 3_000)
        val out = input(p, Clock()).readBytes()
        assertArrayEquals("the finished copy is the whole file, nothing missing and nothing twice", data, out)
        assertEquals("start, then two resumes at the exact byte where it stopped", listOf(0L, 3_000L, 6_000L), p.offsets)
    }

    @Test fun theWaitingNoticeIsShownWhileWaitingAndClearedWhenDataFlowsAgain() {
        val p = Flaky(bytes(5_000), failures = 1, breakAfter = 1_000)
        val events = ArrayList<Boolean>()
        input(p, Clock(), onWait = { events += it }).readBytes()
        assertEquals(listOf(true, false), events)
    }

    @Test fun theRetryPausesGrowAndThenStayAtTheLastValue() {
        val c = Clock()
        val policy = policy(c)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L, 15_000L), (1..7).map { policy.delay(it) })
    }

    @Test fun anOfflinePhoneWaitsForTheNetworkBeforeTryingAgain() {
        val p = Flaky(bytes(4_000), failures = 1, breakAfter = 500)
        var waited = 0
        val net = NetworkWait { _, _ -> waited++; true }
        input(p, Clock(), net).readBytes()
        assertEquals(1, waited)
    }

    @Test fun cancellingWhileWaitingStopsTheCopyWithoutRetrying() {
        val p = Flaky(bytes(4_000), failures = 5, breakAfter = 500)
        val cancel = CancelToken()
        val net = NetworkWait { _, token -> cancel.cancel(); false.also { assertNotNull(token) } }
        try { input(p, Clock(), net, cancel).readBytes(); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.CANCELLED, e.kind) }
        assertEquals("no second attempt after the person cancelled", 1, p.offsets.size)
    }

    @Test fun aConnectionThatNeverComesBackGivesUpWithAMessageThatSaysWhatIsKept() {
        val p = Flaky(bytes(4_000), failures = 1_000, breakAfter = 0)
        val c = Clock()
        try { input(p, c, patience = 60_000L).readBytes(); fail("must give up") } catch (e: StorageException) {
            assertEquals(StorageException.Kind.OFFLINE, e.kind)
            assertTrue(e.message!!.contains("connection was lost"))
        }
        assertTrue("it tried for the whole patience, not just once", c.sleeps.sum() >= 60_000L)
    }

    @Test fun timeSpentWaitingDoesNotCountAgainstALaterInterruption() {
        // Two separate drops, each shorter than the patience, must both be survived.
        val p = Flaky(bytes(9_000), failures = 2, breakAfter = 3_000)
        val c = Clock()
        val out = input(p, c, patience = 20_000L).readBytes()
        assertEquals(9_000, out.size)
    }

    @Test fun aFileThatIsGoneOrRefusedIsNeverRetried() {
        for (kind in listOf(StorageException.Kind.NOT_FOUND, StorageException.Kind.DENIED, StorageException.Kind.NO_SPACE)) {
            val p = Flaky(bytes(2_000), failures = 5, breakAfter = 100, failure = { StorageException(kind, "no") })
            try { input(p, Clock()).readBytes(); fail() } catch (e: StorageException) { assertEquals(kind, e.kind) }
            assertEquals("$kind must not be retried", 1, p.offsets.size)
        }
    }

    @Test fun aFileThatChangedDuringTheInterruptionStopsInsteadOfMixingTwoVersions() {
        val p = Flaky(bytes(6_000), failures = 1, breakAfter = 2_000)
        val s = input(p, Clock())
        val first = ByteArray(2_000); var got = 0
        while (got < 2_000) got += s.read(first, got, 2_000 - got)
        p.revision = "r2"
        try { s.readBytes(); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.INVALID, e.kind); assertTrue(e.message!!.contains("changed")) }
    }

    @Test fun aFileRemovedDuringTheInterruptionIsReportedAsRemoved() {
        val p = Flaky(bytes(6_000), failures = 1, breakAfter = 2_000)
        val s = input(p, Clock())
        val first = ByteArray(2_000); var got = 0
        while (got < 2_000) got += s.read(first, got, 2_000 - got)
        p.removed = true
        try { s.readBytes(); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.NOT_FOUND, e.kind) }
    }

    @Test fun aCopyThatDoesNotMatchTheListedChecksumIsDiscarded() {
        val data = bytes(3_000)
        assertArrayEquals(data, input(Flaky(data, 0, 0), Clock(), md5 = md5(data)).readBytes())
        try { input(Flaky(data, 0, 0), Clock(), md5 = md5(bytes(10))).readBytes(); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.IO, e.kind) }
    }

    @Test fun readingOneByteAtATimeAlsoResumes() {
        val data = bytes(1_200)
        val s = input(Flaky(data, failures = 1, breakAfter = 400), Clock())
        val out = ByteArray(data.size) { s.read().toByte() }
        assertArrayEquals(data, out)
        assertEquals(-1, s.read())
    }

    @Test fun theStreamNeedsTheSizeOfTheFile() {
        val p = Flaky(bytes(10), 0, 0)
        try { ResumableInput(p, p.getItem("f")!!.copy(size = -1), CancelToken()); fail() } catch (_: IllegalArgumentException) { }
    }

    // ---- Google sign-in on a bad connection ------------------------------------------------------------------------

    @Test fun googleStatusCodesForAnUnreachableNetworkAreRecognised() {
        for (code in listOf(7, 14, 15, 20, 21, 22)) assertTrue("$code", DriveAccounts.isNetworkFailure(code, ""))
        for (code in listOf(10, 12500, 12501, 16, 17)) assertFalse("$code is not a network problem", DriveAccounts.isNetworkFailure(code, "NETWORK_ERROR"))
    }

    @Test fun anIoExceptionAnywhereInTheCauseChainIsANetworkFailure() {
        assertTrue(DriveAccounts.isNetworkFailure(null, "", RuntimeException("x", RuntimeException("y", java.net.UnknownHostException("host")))))
        assertTrue(DriveAccounts.isNetworkFailure(null, "7: NETWORK_ERROR"))
        assertTrue(DriveAccounts.isNetworkFailure(null, "Unable to resolve host \"www.googleapis.com\""))
        assertFalse(DriveAccounts.isNetworkFailure(null, "the account has no access"))
    }
}
