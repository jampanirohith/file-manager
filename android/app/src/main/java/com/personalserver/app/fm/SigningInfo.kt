package com.personalserver.app.fm

import android.content.Context
import android.content.pm.PackageManager
import java.security.MessageDigest

/**
 * The fingerprint of the key this install is signed with, printed the way Google Cloud Console and `keytool` print it. Google Drive's
 * sign-in only works for a package name and key that are registered in the developer's Google Cloud project; Settings, About,
 * Diagnostics shows both so the developer can copy them there.
 */
object SigningInfo {

    /** "AB:CD:..." for [bytes]. */
    fun colonHex(bytes: ByteArray): String = bytes.joinToString(":") { "%02X".format(it) }

    fun fingerprint(certificate: ByteArray, algorithm: String): String = colonHex(MessageDigest.getInstance(algorithm).digest(certificate))

    /** The SHA-1 of every key this install is signed with (normally one), or an empty list when Android won't say. */
    fun sha1(context: Context): List<String> = try {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }.orEmpty()
        signers.map { fingerprint(it.toByteArray(), "SHA-1") }.distinct()
    } catch (_: Exception) { emptyList() }
}
