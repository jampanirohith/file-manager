package com.filemanager.app.device

import java.util.concurrent.ConcurrentHashMap

/**
 * A phone or tablet this device has been paired with. [commonStorage] is whether it takes part in Common Storage sync.
 * [mayChange] is whether it may change files on THIS device (new folder, rename, move, delete, send files); the default is no,
 * and only the owner of this device turns it on, per paired device.
 */
data class TrustedDevice(
    val deviceId: String,
    val name: String,
    val publicKey: ByteArray,
    val pairedAt: Long,
    val commonStorage: Boolean = true,
    val mayChange: Boolean = false
) {
    override fun equals(other: Any?) = other is TrustedDevice && other.deviceId == deviceId && other.name == name && other.publicKey.contentEquals(publicKey) &&
        other.pairedAt == pairedAt && other.commonStorage == commonStorage && other.mayChange == mayChange
    override fun hashCode() = deviceId.hashCode()
}

/** The paired devices. Only these may open a session; removing one ends its access at once (its next connection is refused). */
interface TrustStore {
    fun all(): List<TrustedDevice>
    fun get(deviceId: String): TrustedDevice?
    fun put(device: TrustedDevice)
    fun remove(deviceId: String)
}

class MemoryTrustStore : TrustStore {
    private val map = ConcurrentHashMap<String, TrustedDevice>()
    override fun all() = map.values.sortedBy { it.pairedAt }
    override fun get(deviceId: String) = map[deviceId]
    override fun put(device: TrustedDevice) { map[device.deviceId] = device }
    override fun remove(deviceId: String) { map.remove(deviceId) }
}

/** A tab-separated text form, one device per line, so the store can live in one preference string and be unit tested without Android. */
object TrustCodec {
    fun encode(devices: List<TrustedDevice>): String = devices.joinToString("\n") {
        listOf(it.deviceId, Crypto.b64(it.name.toByteArray()), Crypto.b64(it.publicKey), it.pairedAt.toString(), if (it.commonStorage) "1" else "0", if (it.mayChange) "1" else "0").joinToString("\t")
    }

    /** Never throws: a damaged line is skipped, and a device is accepted only if its id really is the hash of its key. */
    fun decode(text: String?): List<TrustedDevice> {
        if (text.isNullOrBlank()) return emptyList()
        return text.lines().mapNotNull { line ->
            try {
                val p = line.split('\t')
                if (p.size < 5) return@mapNotNull null
                val key = Crypto.unb64(p[2])
                if (Crypto.deviceId(key) != p[0]) return@mapNotNull null
                // The sixth field (may change files) came with 3.7; a device saved by an older version has none and may not.
                TrustedDevice(p[0], String(Crypto.unb64(p[1])), key, p[3].toLong(), p[4] == "1", p.getOrNull(5) == "1")
            } catch (_: Exception) { null }
        }
    }
}

/** A trust store backed by a string preference. [load] and [save] are the preference's getter and setter. */
class StringTrustStore(private val load: () -> String?, private val save: (String) -> Unit) : TrustStore {
    private val lock = Any()
    override fun all(): List<TrustedDevice> = synchronized(lock) { TrustCodec.decode(load()).sortedBy { it.pairedAt } }
    override fun get(deviceId: String) = all().firstOrNull { it.deviceId == deviceId }
    override fun put(device: TrustedDevice) = synchronized(lock) {
        save(TrustCodec.encode(TrustCodec.decode(load()).filter { it.deviceId != device.deviceId } + device))
    }
    override fun remove(deviceId: String) = synchronized(lock) { save(TrustCodec.encode(TrustCodec.decode(load()).filter { it.deviceId != deviceId })) }
}
