package com.personalserver.app.hub

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.personalserver.app.device.Signer
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * This device's long-term identity: an ECDSA P-256 key that never leaves the Android Keystore (the private part cannot be exported,
 * not even by this app). If a device's Keystore misbehaves, an equivalent key kept in the app's private files is used instead, so
 * pairing still works; [hardwareBacked] says which one it is. Clearing the app's data or uninstalling deletes the key and the
 * device then has a new identity: it has to be paired again.
 */
class KeystoreSigner private constructor(
    private val key: PrivateKey,
    override val publicKey: ByteArray,
    val hardwareBacked: Boolean
) : Signer {

    override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(key); update(data); sign() }

    companion object {
        private const val ALIAS = "personalserver.identity.v1"

        fun load(context: Context): Signer = try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(ALIAS)) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(
                        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256).build()
                    )
                }.generateKeyPair()
            }
            val entry = ks.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry
            val signer = KeystoreSigner(entry.privateKey, entry.certificate.publicKey.encoded, true)
            signer.sign(ByteArray(1))   // fail now, not in the middle of a handshake, if this key cannot sign
            signer
        } catch (_: Exception) { softwareFallback(context) }

        private fun softwareFallback(context: Context): Signer {
            val dir = File(context.filesDir, "identity").apply { mkdirs() }
            val priv = File(dir, "key.pk8"); val pub = File(dir, "key.x509")
            if (priv.isFile && pub.isFile) {
                try {
                    val kf = KeyFactory.getInstance("EC")
                    return KeystoreSigner(kf.generatePrivate(PKCS8EncodedKeySpec(priv.readBytes())), kf.generatePublic(X509EncodedKeySpec(pub.readBytes())).encoded, false)
                } catch (_: Exception) { }
            }
            val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            priv.writeBytes(pair.private.encoded); pub.writeBytes(pair.public.encoded)
            return KeystoreSigner(pair.private, pair.public.encoded, false)
        }
    }
}
