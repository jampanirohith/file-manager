package com.filemanager.app.vault

import com.filemanager.app.storage.StorageException
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The vault while it is open: the master key and the list of names, in memory only. Locking wipes both, so nothing readable stays in the
 * process. Every change of the list is written back (encrypted) before the call returns, so a crash never loses a file that was reported done.
 *
 * Plain JVM class: [VaultProvider] and the screens use it, the tests drive it directly.
 */
class VaultSession(val store: VaultStore, private val tempDir: File? = null) {
    private var master: ByteArray? = null
    private var index: VaultIndex? = null
    private val lockListeners = CopyOnWriteArrayList<() -> Unit>()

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
        store.cleanPartial()
        isUnlocked = true
    }

    /** Wipes the key and the list, removes the decrypted copies made for viewers and tells the screens. */
    fun lock() {
        val was = isUnlocked
        synchronized(this) { lockQuietly() }
        if (was) lockListeners.forEach { try { it() } catch (_: Exception) { } }
    }

    private fun lockQuietly() {
        VaultCrypto.wipe(master)
        master = null; index = null; isUnlocked = false
        tempDir?.let { dir -> try { dir.deleteRecursively() } catch (_: Exception) { } }
    }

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
