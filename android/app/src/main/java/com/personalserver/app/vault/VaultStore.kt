package com.personalserver.app.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/**
 * The files of one vault on disk (`vault.cfg`, `index.bin` and `blobs/`) and the two ways to get the master key back:
 *
 * 1. The device blob: the master key wrapped by a key of the Android Keystore that only works right after the person unlocked with the
 *    phone's screen lock (fingerprint, PIN, pattern or password). That is the everyday way; there is no separate vault password.
 * 2. The recovery code: shown once when the vault is made. It is only needed when Android has destroyed the Keystore key, which it does
 *    when the screen lock is removed or the phone is reset.
 *
 * The Keystore part is passed in as functions ([VaultDeviceKey] on the phone, a stand-in in unit tests), so this class is plain files and
 * runs on the JVM. [iterations] is the PBKDF2 cost of the recovery code; it is stored with the vault.
 */
class VaultStore(val dir: File, private val iterations: Int = VaultCrypto.Recovery.ITERATIONS) {
    private val config = File(dir, "vault.cfg")
    private val indexFile = File(dir, "index.bin")
    private val blobs = File(dir, "blobs")

    private class Config(val iterations: Int, val salt: ByteArray, val recovery: ByteArray, val device: ByteArray)

    class Created(val master: ByteArray, val recoveryCode: String)

    fun exists(): Boolean = config.isFile

    private fun readConfig(): Config {
        DataInputStream(ByteArrayInputStream(config.readBytes())).use { input ->
            if (input.readInt() != CONFIG_MAGIC) throw IOException("Not a vault")
            val rounds = input.readInt()
            val salt = ByteArray(input.readInt()).also { input.readFully(it) }
            val recovery = ByteArray(input.readInt()).also { input.readFully(it) }
            val device = ByteArray(input.readInt()).also { input.readFully(it) }
            return Config(rounds, salt, recovery, device)
        }
    }

    private fun writeConfig(c: Config) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(CONFIG_MAGIC); out.writeInt(c.iterations)
            out.writeInt(c.salt.size); out.write(c.salt)
            out.writeInt(c.recovery.size); out.write(c.recovery)
            out.writeInt(c.device.size); out.write(c.device)
        }
        atomicWrite(config, bytes.toByteArray())
    }

    /** Writes through a temporary file, so a crash never leaves half of a file where the vault's keys or index were. */
    private fun atomicWrite(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!temp.renameTo(target)) { target.delete(); if (!temp.renameTo(target)) throw IOException("Could not save the vault") }
    }

    private fun recoveryKey(code: String, salt: ByteArray, rounds: Int): ByteArray? {
        val normal = VaultCrypto.Recovery.normalize(code) ?: return null
        return VaultCrypto.deriveKey(normal.toCharArray(), salt, rounds)
    }

    /**
     * Makes a new vault. [wrapForDevice] seals the master key under the phone's lock-screen-bound key (the person has just unlocked, so
     * it works); if it throws, nothing is left behind. Returns the master key and the recovery code to show once.
     */
    fun create(wrapForDevice: (ByteArray) -> ByteArray): Created {
        if (exists()) throw IOException("A vault exists already")
        val master = VaultCrypto.randomBytes(VaultCrypto.KEY_BYTES)
        try {
            val device = wrapForDevice(master)
            dir.mkdirs(); blobs.mkdirs()
            val code = VaultCrypto.Recovery.generate()
            val salt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES)
            val derived = recoveryKey(code, salt, iterations)!!
            try { writeConfig(Config(iterations, salt, VaultCrypto.seal(derived, master, WRAP_AAD), device)) } finally { VaultCrypto.wipe(derived) }
            saveIndex(master, VaultIndex())
            return Created(master, code)
        } catch (e: Exception) {
            VaultCrypto.wipe(master)
            if (!config.isFile || !indexFile.isFile) destroy()
            throw e
        }
    }

    /** The sealed master key to hand to the phone's key for opening. */
    fun deviceBlob(): ByteArray = readConfig().device

    /** The master key when the recovery code is right, otherwise null. Off the main thread: it runs the PBKDF2 rounds. */
    fun unlockWithRecovery(code: String): ByteArray? {
        if (!exists()) return null
        val c = readConfig()
        val derived = recoveryKey(code, c.salt, c.iterations) ?: return null
        return try { VaultCrypto.open(derived, c.recovery, WRAP_AAD) } finally { VaultCrypto.wipe(derived) }
    }

    /** After the recovery code was used (or the phone's key was replaced): the master key sealed under a new phone key. */
    fun replaceDeviceBlob(blob: ByteArray) {
        val c = readConfig()
        writeConfig(Config(c.iterations, c.salt, c.recovery, blob))
    }

    /** A new recovery code for the same vault (the old one stops working). Needs the unlocked master key. */
    fun newRecoveryCode(master: ByteArray): String {
        val c = readConfig()
        val code = VaultCrypto.Recovery.generate()
        val salt = VaultCrypto.randomBytes(VaultCrypto.SALT_BYTES)
        val derived = recoveryKey(code, salt, c.iterations)!!
        try { writeConfig(Config(c.iterations, salt, VaultCrypto.seal(derived, master, WRAP_AAD), c.device)) } finally { VaultCrypto.wipe(derived) }
        return code
    }

    fun loadIndex(master: ByteArray): VaultIndex {
        if (!indexFile.isFile) return VaultIndex()
        val plain = VaultCrypto.open(VaultCrypto.indexKey(master), indexFile.readBytes(), INDEX_AAD) ?: throw IOException("The vault's list could not be read")
        return try { VaultIndex.parse(plain) } finally { VaultCrypto.wipe(plain) }
    }

    fun saveIndex(master: ByteArray, index: VaultIndex) {
        val plain = index.serialize()
        try { atomicWrite(indexFile, VaultCrypto.seal(VaultCrypto.indexKey(master), plain, INDEX_AAD)) } finally { VaultCrypto.wipe(plain) }
    }

    fun blobFile(id: String): File = File(blobs, "$id.bin")
    fun pendingBlob(id: String): File = File(blobs, "$id.part")

    /** Removes the encrypted data of the given files. */
    fun deleteBlobs(ids: Collection<String>) { for (id in ids) { blobFile(id).delete(); pendingBlob(id).delete() } }

    /** Removes unfinished writes left behind by a crash. */
    fun cleanPartial() { blobs.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() } }

    /** Size on disk of everything in the vault (what it costs the phone), for Settings. */
    fun bytesOnDisk(): Long = blobs.listFiles()?.sumOf { it.length() } ?: 0L

    /** Deletes the whole vault: keys, names and data. There is no way back. */
    fun destroy() { dir.deleteRecursively() }

    private companion object {
        const val CONFIG_MAGIC = 0x55564332 // "UVC2"
        val WRAP_AAD = "uv-vault-master".toByteArray()
        val INDEX_AAD = "uv-vault-index".toByteArray()
    }
}
