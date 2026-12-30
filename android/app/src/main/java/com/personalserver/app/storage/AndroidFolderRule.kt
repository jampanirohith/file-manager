package com.personalserver.app.storage

/**
 * Android 11 and newer keep every app out of other apps' folders in `Android/data` and `Android/obb`, whatever permission the app
 * holds ("All files access" included). Reading them looks like an empty or unreadable folder, so the file manager says what is going on
 * instead. An app's own folder in there stays open to it.
 */
object AndroidFolderRule {

    /** True when [path] is `Android/data` or `Android/obb` of a storage volume, or inside one, on Android 11+ ([sdk] 30), except [ownPackage]'s own folder. */
    fun isRestricted(path: String, sdk: Int, ownPackage: String): Boolean {
        if (sdk < 30) return false
        val parts = path.split('/').filter { it.isNotEmpty() }
        val rootLength = volumeRootLength(parts) ?: return false
        if (parts.getOrNull(rootLength) != "Android") return false
        if (parts.getOrNull(rootLength + 1) !in setOf("data", "obb")) return false
        return parts.getOrNull(rootLength + 2) != ownPackage
    }

    /** How many leading path parts make up the volume itself: `/storage/emulated/0` is 3, `/storage/ABCD-1234` is 2, `/sdcard` is 1. */
    private fun volumeRootLength(parts: List<String>): Int? = when {
        parts.size >= 3 && parts[0] == "storage" && parts[1] == "emulated" -> 3
        parts.size >= 2 && parts[0] == "storage" -> 2
        parts.isNotEmpty() && parts[0] == "sdcard" -> 1
        else -> null
    }

    /** The system document id of the restricted folder, for opening it in the system Files app: `primary:Android/data` or `ABCD-1234:Android/obb`. */
    fun documentId(path: String): String? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        val rootLength = volumeRootLength(parts) ?: return null
        val volume = when {
            parts[0] == "sdcard" || (parts[0] == "storage" && parts[1] == "emulated") -> "primary"
            else -> parts[1]
        }
        val rest = parts.drop(rootLength).take(2)
        return volume + ":" + rest.joinToString("/")
    }
}
