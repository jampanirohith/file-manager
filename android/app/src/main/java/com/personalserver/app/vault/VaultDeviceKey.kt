package com.personalserver.app.vault

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The key that ties the vault to the phone's screen lock. It lives in the Android Keystore (secure hardware where the phone has it), cannot
 * be read out, and is only usable for a few seconds after the person unlocked with a fingerprint or their PIN, pattern or password
 * ([DeviceAuth]). The vault's master key is stored sealed by it, so reading the vault's files from the phone's storage gets nothing.
 *
 * Android destroys such a key when the screen lock is removed (and on a reset). Then [Problem.KEY_GONE] is reported and the recovery code
 * is the way back in.
 */
object VaultDeviceKey {
    private const val ALIAS = "uv_vault_device_key"
    private const val STORE = "AndroidKeyStore"

    /** How long after unlocking the key may be used. Long enough for one wrap or unwrap, short enough to mean "just now". */
    const val AUTH_SECONDS = 20

    private val AAD = "uv-vault-device".toByteArray()

    enum class Problem { NOT_AUTHENTICATED, KEY_GONE, OTHER }

    private fun keyStore(): KeyStore = KeyStore.getInstance(STORE).apply { load(null) }

    fun exists(): Boolean = try { keyStore().containsAlias(ALIAS) } catch (_: Exception) { false }

    fun delete() { try { keyStore().deleteEntry(ALIAS) } catch (_: Exception) { } }

    /** Makes a new key, replacing any old one. Fails when the phone has no secure screen lock (Android refuses such keys). */
    fun create() {
        delete()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            // Adding another fingerprint later must not destroy the vault: the key is tied to the lock screen, not to one fingerprint.
            .setInvalidatedByBiometricEnrollment(false)
        if (Build.VERSION.SDK_INT >= 30) {
            spec.setUserAuthenticationParameters(AUTH_SECONDS, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            spec.setUserAuthenticationValidityDurationSeconds(AUTH_SECONDS)
        }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply { init(spec.build()) }.generateKey()
    }

    private fun key(): SecretKey = (keyStore().getKey(ALIAS, null) as? SecretKey) ?: throw UnrecoverableKeyException("The vault key is gone")

    /** Seals [master] under the key. Needs an unlock from the last [AUTH_SECONDS] seconds. */
    fun wrap(master: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD)
        return cipher.iv + cipher.doFinal(master)
    }

    /** The master key out of [blob]. Needs an unlock from the last [AUTH_SECONDS] seconds. */
    fun unwrap(blob: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob.copyOfRange(0, VaultCrypto.IV_BYTES)))
        cipher.updateAAD(AAD)
        return cipher.doFinal(blob, VaultCrypto.IV_BYTES, blob.size - VaultCrypto.IV_BYTES)
    }

    /** What a failure of [wrap] or [unwrap] means for the person. */
    fun classify(e: Throwable): Problem {
        var t: Throwable? = e
        var guard = 0
        while (t != null && guard++ < 6) {
            when (t) {
                is UserNotAuthenticatedException -> return Problem.NOT_AUTHENTICATED
                is KeyPermanentlyInvalidatedException, is UnrecoverableKeyException -> return Problem.KEY_GONE
            }
            t = t.cause
        }
        return if (!exists()) Problem.KEY_GONE else Problem.OTHER
    }
}
