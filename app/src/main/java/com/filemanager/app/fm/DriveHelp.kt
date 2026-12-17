package com.filemanager.app.fm

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import java.security.MessageDigest

/**
 * What Google needs to know before this app may use Drive, shown with this install's real values. Google Drive's `drive` scope belongs
 * to a Google Cloud project that only the person building the app can create: it must list this app's package name and the SHA-1 of the
 * key the app was signed with. A build signed with a different key (another computer's debug key, a release key) needs its own entry.
 */
object DriveHelp {

    /** "AB:CD:…" for [bytes], the way Google Cloud Console and `keytool` print a fingerprint. */
    fun colonHex(bytes: ByteArray): String = bytes.joinToString(":") { "%02X".format(it) }

    fun fingerprint(certificate: ByteArray, algorithm: String): String = colonHex(MessageDigest.getInstance(algorithm).digest(certificate))

    /** The SHA-1 of every key this install is signed with (normally one), or an empty list when Android won't say. */
    fun sha1(context: Context): List<String> = try {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }.orEmpty()
        signers.map { fingerprint(it.toByteArray(), "SHA-1") }.distinct()
    } catch (_: Exception) { emptyList() }

    fun text(packageName: String, sha1: List<String>): String = buildString {
        append("Google lets an app use Drive only after it is registered once, by you, in Google Cloud Console. Nothing in the app can do this for you. ")
        append("The Google messages \"DEVELOPER_ERROR\" (code 10) and \"UNREGISTERED_ON_API_CONSOLE\" (code 8) both mean exactly this.\n\n")
        append("1. Open console.cloud.google.com, create a project and enable the \"Google Drive API\".\n")
        append("2. Under APIs & Services, OAuth consent screen: choose External and add your Google account as a Test user.\n")
        append("3. Under Credentials, Create credentials, OAuth client ID, type Android, with exactly:\n\n")
        append("Package name\n").append(packageName).append("\n\n")
        append(if (sha1.size > 1) "SHA-1 certificate fingerprints (this install has more than one key; register each)\n" else "SHA-1 certificate fingerprint\n")
        append(if (sha1.isEmpty()) "(Android would not say; run ./gradlew :app:signingReport on the computer you build with)" else sha1.joinToString("\n")).append("\n\n")
        append("4. Come back, open Add storage, Google Drive. Google can take a few minutes to notice a new client.\n\n")
        append("The SHA-1 must be the one of the key that signed THIS install. A debug build from another computer, or a release build, has a different key and needs its own client.")
    }

    fun show(activity: Activity, onClose: () -> Unit = {}) {
        FmDialogs.report(activity, "Drive sign-in help", text(activity.packageName, sha1(activity)), onClose)
    }
}
