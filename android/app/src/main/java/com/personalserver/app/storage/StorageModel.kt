package com.personalserver.app.storage

import com.personalserver.app.FileClassifier

/** What a location or one item can do. The UI shows an action only when the provider says it works. */
enum class Capability { READ, WRITE, CREATE, RENAME, DELETE, MOVE, SEARCH, STREAM, OFFLINE_PIN }

class Capabilities private constructor(private val bits: Int) {
    fun has(c: Capability): Boolean = bits and (1 shl c.ordinal) != 0
    operator fun plus(c: Capability) = Capabilities(bits or (1 shl c.ordinal))
    operator fun minus(c: Capability) = Capabilities(bits and (1 shl c.ordinal).inv())
    override fun equals(other: Any?) = other is Capabilities && other.bits == bits
    override fun hashCode() = bits
    override fun toString() = Capability.values().filter { has(it) }.toString()

    /** The set as one number, for keeping a listing on disk; [fromMask] reads it back. */
    val mask: Int get() = bits

    companion object {
        fun of(vararg c: Capability): Capabilities = Capabilities(c.fold(0) { acc, x -> acc or (1 shl x.ordinal) })
        val NONE = Capabilities(0)
        fun fromMask(mask: Int): Capabilities = Capabilities(mask and ((1 shl Capability.values().size) - 1))
        val READ_ONLY = of(Capability.READ, Capability.SEARCH, Capability.STREAM)
        val FULL = of(Capability.READ, Capability.WRITE, Capability.CREATE, Capability.RENAME, Capability.DELETE, Capability.MOVE,
            Capability.SEARCH, Capability.STREAM)
    }
}

/** Where a replicated Common Storage item stands on this device. */
enum class SyncState { NONE, PENDING, SYNCING, SYNCED, CONFLICT, PAUSED }

/** Whether the bytes of an item are on this device. */
enum class OfflineState { LOCAL, CACHED, PINNED, REMOTE_ONLY, PARTIAL }

enum class LocationKind { PHONE, REMOVABLE, COMMON, DRIVE, DEVICE, VAULT }

/** One file or folder, whichever provider it comes from. [itemId] is meaningful only to that provider. */
data class StorageItem(
    val storageId: String,
    val itemId: String,
    val parentId: String?,
    val name: String,
    val isDirectory: Boolean,
    val size: Long = -1L,
    val modifiedAt: Long = 0L,
    val mime: String? = null,
    val isHidden: Boolean = name.startsWith("."),
    val capabilities: Capabilities = Capabilities.FULL,
    val relativePath: String? = null,
    val revision: String? = null,
    val syncState: SyncState = SyncState.NONE,
    val offlineState: OfflineState = OfflineState.LOCAL,
    val sourceLabel: String? = null,
    /** True for items that are not real files on this device (a remote listing, a cloud document). */
    val isVirtual: Boolean = false,
    /** Length of a video or a song in milliseconds when the media index knows it, otherwise 0. */
    val durationMs: Long = 0L
) {
    val extension: String get() = if (isDirectory) "" else FileClassifier.extensionOf(name)
}

/** Capacity of a location as the provider reports it; [total] / [free] are -1 when unknown. */
data class StorageInfo(val total: Long, val free: Long, val label: String? = null) {
    val used: Long get() = if (total >= 0 && free >= 0) (total - free).coerceAtLeast(0) else -1L
    val usedFraction: Float get() = if (total > 0 && used >= 0) (used.toFloat() / total).coerceIn(0f, 1f) else 0f
}

class StorageException(val kind: Kind, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind { NOT_FOUND, DENIED, EXISTS, OFFLINE, UNSUPPORTED, IO, NO_SPACE, CANCELLED, INVALID }
}

/** Cooperative cancellation shared by every long operation. */
class CancelToken {
    @Volatile var cancelled = false
        private set
    fun cancel() { cancelled = true }
    fun check() { if (cancelled) throw StorageException(StorageException.Kind.CANCELLED, "Cancelled") }
}
