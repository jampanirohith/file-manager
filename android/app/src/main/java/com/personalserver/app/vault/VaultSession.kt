package com.personalserver.app.vault

import com.personalserver.app.storage.StorageException
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The vault while it is open: the master key and the list of names, in memory only. Locking wipes both, so nothing readable stays in the
 * process. Every change of the list is written back (encrypted) before the call returns, so a crash never loses a file that was reported done.
 *
 * A copy or move into or out of the vault [hold]s it: a lock asked for meanwhile (the person leaves the app, presses Home, "Lock now") takes
 * effect for the screens at once, so the vault asks for the fingerprint again, but the key is wiped only when the last transfer has finished.
 * Without that a long copy would die half-way the moment the screen turned off.
 *
 * Plain JVM class: [VaultProvider] and the screens use it, the tests drive it directly.
 */
class VaultSession(val store: VaultStore, private val tempDir: File? = null) {
    private var master: ByteArray? = null
    private var index: VaultIndex? = null
    private val lockListeners = CopyOnWriteArrayList<() -> Unit>()
    private var holds = 0

    /** What the screens look at: true only between a fingerprint (or recovery code) and the next lock, even if a transfer still holds the key. */
    @Volatile var isUnlocked: Boolean = false
        private set

    fun exists(): Boolean = store.exists()

    /** Opens the vault with its master key (obtained from the phone's lock-screen-bound key or the recovery code). */
    @Synchronized fun unlock(masterKey: ByteArray) {
        lockQuietly()
        val copy = masterKey.copyOf()
        try {
            index = store.loadIndex(copy)
        } catch (e: Exception) { VaultCrypto.wipe(copy); throw e }
        master = copy
        // Leftovers of an earlier crash are removed, but never the half-written file of a copy that is running right now.
        if (holds == 0) store.cleanPartial()
        isUnlocked = true
    }

    /**
     * Locks the vault for the screens, removes the decrypted copies made for viewers and tells the screens. The key and the list are wiped at
     * once, or, while a transfer holds the vault, when the last one has finished. [force] wipes them now whatever is running (deleting the vault).
     */
    fun lock(force: Boolean = false) {
        val was: Boolean
        synchronized(this) {
            was = isUnlocked
            if (!force && holds > 0 && master != null) {
                isUnlocked = false
                removeViewerCopies()
            } else lockQuietly()
        }
        if (was) lockListeners.forEach { try { it() } catch (_: Exception) { } }
    }

    private fun lockQuietly() {
        VaultCrypto.wipe(master)
        master = null; index = null; isUnlocked = false
        removeViewerCopies()
    }

    private fun removeViewerCopies() { tempDir?.let { dir -> try { dir.deleteRecursively() } catch (_: Exception) { } } }

    /**
     * Keeps the key in memory until the returned handle is closed (closing it twice is harmless). A copy or move from or into the vault takes one
     * for as long as it is queued or running, so it can finish whatever happens to the screens.
     */
    fun hold(): AutoCloseable {
        synchronized(this) { holds++ }
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        return AutoCloseable { if (closed.compareAndSet(false, true)) release() }
    }

    private fun release() {
        synchronized(this) {
            holds = (holds - 1).coerceAtLeast(0)
            // Locked for the screens while the transfer ran: the key goes now.
            if (holds == 0 && !isUnlocked && master != null) lockQuietly()
        }
    }

    /** True while a transfer keeps the vault's key in memory. */
    @Synchronized fun isHeld(): Boolean = holds > 0

    fun onLock(listener: () -> Unit) { lockListeners += listener }

    private fun locked(): StorageException = StorageException(StorageException.Kind.DENIED, "The private vault is locked")

    /** Reads under the vault's lock. [block] gets the list and the master key and must not keep either. */
    @Synchronized fun <T> read(block: (VaultIndex, ByteArray) -> T): T {
        val i = index ?: throw locked(); val k = master ?: throw locked()
        return block(i, k)
    }

    /** Like [read], and the list is saved afterwards when [block] returns normally. */
    @Synchronized fun <T> change(block: (VaultIndex, ByteArray) -> T): T {
        val i = index ?: throw locked(); val k = master ?: throw locked()
        val result = block(i, k)
        try { store.saveIndex(k, i) } catch (e: java.io.IOException) { throw StorageException(StorageException.Kind.IO, "The vault could not be saved", e) }
        return result
    }

    /** A copy of the master key for re-wrapping (new phone key, new recovery code); the caller wipes it. */
    @Synchronized fun masterCopy(): ByteArray = (master ?: throw locked()).copyOf()
}
