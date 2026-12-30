package com.personalserver.app.hub

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.personalserver.app.device.Endpoint
import com.personalserver.app.device.PairingLink
import com.personalserver.app.storage.KeyValueStore
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds paired phones on the local network with mDNS / DNS-SD (Android's NsdManager) and announces this phone while it can be reached.
 * What it learns is remembered, so a phone seen once can still be tried when discovery is off. Nothing here carries file data or
 * secrets: an announcement is a service name and the device id, and every connection is authenticated by the secure channel anyway.
 */
class NsdDirectory(
    context: Context,
    private val prefs: KeyValueStore,
    private val selfId: String
) : EndpointDirectory {

    private class Seen(val deviceId: String, val endpoints: List<Endpoint>)

    /** Called with a device's id when it shows up on the network (found the first time, or again after it was gone). Must only queue work. */
    @Volatile var onPeerAppeared: ((deviceId: String) -> Unit)? = null

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val seen = ConcurrentHashMap<String, Seen>()
    private val lock = Any()
    private var discovery: NsdManager.DiscoveryListener? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var holders = 0
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    // ---- Discovery ----------------------------------------------------------------------------------------

    /** Starts looking for phones; every call must be matched by one [release]. Discovery runs while at least one holder wants it. */
    fun acquire() { synchronized(lock) { holders++; if (holders == 1) startDiscovery() } }

    fun release() { synchronized(lock) { if (holders > 0) holders--; if (holders == 0) stopDiscovery() } }

    private val wanted get() = synchronized(lock) { holders > 0 }

    private fun startDiscovery() {
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceName.startsWith(NAME_PREFIX + selfId.take(12))) return
                synchronized(lock) { queue.addLast(info) }
                pump()
            }
            override fun onServiceLost(info: NsdServiceInfo) { seen.remove(info.serviceName) }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Diag.log("mdns", "discovery could not start (error $errorCode)"); synchronized(lock) { discovery = null } }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        try { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l); discovery = l } catch (e: Exception) { Diag.log("mdns", "discovery refused", e); discovery = null }
    }

    private fun stopDiscovery() {
        discovery?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) { } }
        discovery = null; seen.clear(); queue.clear()
    }

    /** NSD resolves one service at a time; asking for two at once fails, so they are queued. */
    @Suppress("DEPRECATION")
    private fun pump() {
        val next = synchronized(lock) { if (resolving) return; queue.removeFirstOrNull()?.also { resolving = true } } ?: return
        val done = { synchronized(lock) { resolving = false }; pump() }
        try {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { Diag.log("mdns", "could not resolve a phone (error $errorCode)"); done() }
                override fun onServiceResolved(info: NsdServiceInfo) { try { learn(info) } finally { done() } }
            })
        } catch (_: Exception) { done() }
    }

    @Suppress("DEPRECATION")
    private fun learn(info: NsdServiceInfo) {
        val id = info.attributes["id"]?.let { String(it) }?.lowercase() ?: return
        if (!ID_PATTERN.matches(id) || id == selfId) return
        val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
        val endpoints = addresses.filterIsInstance<Inet4Address>().mapNotNull { a -> a.hostAddress?.let { Endpoint(it, info.port) } }
        if (endpoints.isEmpty()) return
        val appeared = seen.put(info.serviceName, Seen(id, endpoints)) == null
        remember(id, endpoints)
        if (appeared) try { onPeerAppeared?.invoke(id) } catch (_: Exception) { }
    }

    private fun found(deviceId: String): List<Endpoint> = seen.values.filter { it.deviceId == deviceId }.flatMap { it.endpoints }.distinct()

    // ---- EndpointDirectory --------------------------------------------------------------------------------

    override fun lookup(deviceId: String): List<Endpoint> {
        val deadline = System.currentTimeMillis() + if (wanted) WAIT_MS else 0L
        while (true) {
            val now = found(deviceId)
            if (now.isNotEmpty()) return (now + remembered(deviceId)).distinct()
            if (System.currentTimeMillis() >= deadline) return remembered(deviceId)
            try { Thread.sleep(150) } catch (_: InterruptedException) { return remembered(deviceId) }
        }
    }

    override fun remember(deviceId: String, endpoints: List<Endpoint>) {
        if (endpoints.isNotEmpty()) prefs.putString(KEY + deviceId, endpoints.joinToString("|"))
    }

    override fun forget(deviceId: String) { prefs.putString(KEY + deviceId, null); seen.entries.removeAll { it.value.deviceId == deviceId } }

    private fun remembered(deviceId: String): List<Endpoint> = prefs.getString(KEY + deviceId, null).orEmpty().split('|').mapNotNull { Endpoint.parse(it) }

    override fun findByFingerprint(fingerprint: String, waitMs: Long): List<Endpoint> {
        val wanted = fingerprint.uppercase().replace("-", "")
        acquire()
        try {
            val deadline = System.currentTimeMillis() + waitMs
            while (true) {
                val hits = seen.values.filter { PairingLink.fingerprintOf(it.deviceId).startsWith(wanted) }.flatMap { it.endpoints }.distinct()
                if (hits.isNotEmpty() || System.currentTimeMillis() >= deadline) return hits
                try { Thread.sleep(200) } catch (_: InterruptedException) { return hits }
            }
        } finally { release() }
    }

    override fun advertise(deviceId: String, port: Int) {
        stopAdvertising()
        val info = NsdServiceInfo().apply {
            serviceName = NAME_PREFIX + deviceId.take(12); serviceType = TYPE; this.port = port
            setAttribute("id", deviceId)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { Diag.log("mdns", "could not announce this phone (error $errorCode)") }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); registration = l } catch (e: Exception) { Diag.log("mdns", "announcing refused", e); registration = null }
    }

    override fun stopAdvertising() {
        registration?.let { try { nsd.unregisterService(it) } catch (_: Exception) { } }
        registration = null
    }

    override fun localEndpoints(port: Int): List<Endpoint> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().filter { isLanAddress(it) }
            .mapNotNull { a -> a.hostAddress?.let { Endpoint(it, port) } }.distinct()
    } catch (_: Exception) { emptyList() }

    companion object {
        /** A private address a phone on the same Wi-Fi could reach: 10/8, 172.16/12, 192.168/16, and 100.64/10 (carrier-grade NAT, used by some hotspots and routers). */
        fun isLanAddress(a: Inet4Address): Boolean {
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress) return false
            if (a.isSiteLocalAddress) return true
            val b = a.address
            return (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 0x40
        }

        const val TYPE = "_universalfiles._tcp."
        private const val NAME_PREFIX = "UF-"
        private const val KEY = "nsd.last."
        private const val WAIT_MS = 3_000L
        private val ID_PATTERN = Regex("[0-9a-f]{32}")
    }
}
