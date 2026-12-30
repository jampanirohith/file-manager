package com.personalserver.app.device

import com.personalserver.app.storage.StorageException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A paired phone that is connected but not sharing its files must not show "Couldn't open this folder: Unknown request". These run the
 * real protocol over loopback: the host serves only what [handlers] answer, the guest is a paired device.
 */
class SharingOffTest {
    private val hostKey = SoftwareSigner.generate()
    private val guestKey = SoftwareSigner.generate()
    private val trust = MemoryTrustStore().apply { put(TrustedDevice(Crypto.deviceId(guestKey.publicKey), "Guest", guestKey.publicKey, 1)) }
    private val clients = mutableListOf<RpcClient>()
    private var host: LanHost? = null

    @After fun tearDown() { clients.forEach { it.close() }; host?.stop() }

    private val hostDevice get() = TrustedDevice(Crypto.deviceId(hostKey.publicKey), "Realme", hostKey.publicKey, 1)

    private fun remote(handlers: List<RequestHandler>): RemoteDeviceProvider {
        val h = LanHost(hostKey, trust, { "Realme" }, { handlers }, { null }, { }, { true })
        val port = h.start(0, java.net.InetAddress.getLoopbackAddress()); host = h
        val client = LanClient.connect(listOf(Endpoint("127.0.0.1", port)), guestKey, hostDevice).also { clients += it }
        return RemoteDeviceProvider(hostDevice) { client }
    }

    private fun message(block: () -> Unit): StorageException {
        try { block(); fail("expected an error") } catch (e: StorageException) { return e }
        throw AssertionError()
    }

    @Test fun aPhoneThatIsNotSharingSaysSoAndHowToTurnItOn() {
        val e = message { remote(listOf(SharingOffHandler())).listChildren("") }
        assertEquals(StorageException.Kind.DENIED, e.kind)
        val text = e.message.orEmpty()
        assertTrue(text, text.contains("Realme isn't sharing its files yet"))
        assertTrue(text, text.contains("Make this device available"))
        assertFalse("never the old meaningless text", text.contains("Unknown request"))
    }

    @Test fun everyFileRequestGetsTheSameAnswerNotSharing() {
        val r = remote(listOf(SharingOffHandler()))
        for (call in listOf<() -> Unit>({ r.getItem("a") }, { r.openRead("a").read() }, { r.search("", "x", 5, com.personalserver.app.storage.CancelToken()) })) {
            assertEquals(StorageException.Kind.DENIED, message(call).kind)
        }
        // The space request is allowed to fail quietly (the card just shows no size).
        assertEquals(null, r.info())
    }

    @Test fun theSessionStaysAliveWhileNotSharing() {
        val client = LanClient.connect(listOf(Endpoint("127.0.0.1", remote(listOf(SharingOffHandler())).let { host!!.port })), guestKey, hostDevice).also { clients += it }
        assertEquals(Rpc.PONG, client.call(Rpc.PING).type)
        assertTrue(client.isOpen)
    }

    @Test fun aPhoneWithAnOlderPersonalServerGetsTheSameKindOfAdvice() {
        val e = message { remote(emptyList()).listChildren("") }
        assertEquals(StorageException.Kind.DENIED, e.kind)
        assertTrue(e.message.orEmpty().contains("older Personal Server"))
        assertTrue(e.message.orEmpty().contains("Make this device available"))
    }

    @Test fun otherErrorsPassThroughUntouched() {
        val notFound = StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        assertTrue(RemoteErrors.explain(notFound, "Realme") === notFound)
        val offline = StorageException(StorageException.Kind.OFFLINE, "The device is not reachable")
        assertTrue(RemoteErrors.explain(offline, "Realme") === offline)
        val denied = StorageException(StorageException.Kind.DENIED, "Some other denial")
        assertTrue(RemoteErrors.explain(denied, "Realme") === denied)
    }

    @Test fun aSharingPhoneStillAnswersFileRequests() {
        // The reverse case: with sharing on, the real handler is used and nothing is explained away.
        val tmp = java.nio.file.Files.createTempDirectory("share").toFile()
        try {
            java.io.File(tmp, "a.txt").writeText("hi")
            val provider = com.personalserver.app.storage.LocalStorageProvider("phone", "Phone", com.personalserver.app.storage.LocationKind.PHONE, tmp)
            val r = remote(listOf(FileRequestHandler(ProviderHostFiles(provider))))
            assertEquals(listOf("a.txt"), r.listChildren("").map { it.name })
        } finally { tmp.deleteRecursively() }
    }
}
