package com.personalserver.app.storage

/** How much of the device's shared storage the app may read right now. */
enum class AccessMode {
    /** Every file and folder of shared storage and of SD / USB volumes (All files access, or the legacy permission on Android 9). */
    FULL,
    /** Only pictures, videos and music that the user allowed (Android 10+), plus folders picked with the system picker. */
    LIMITED_MEDIA,
    /** Nothing yet. */
    NONE
}

/** Pure decision logic for storage permissions, so the screens only ask the system for facts. Unit tested for every Android level. */
object AccessPolicy {

    class Facts(
        val sdk: Int,
        /** Environment.isExternalStorageManager() (Android 11+), false before. */
        val allFilesAccess: Boolean = false,
        /** READ_EXTERNAL_STORAGE granted (Android 12 and older). */
        val readExternal: Boolean = false,
        /** WRITE_EXTERNAL_STORAGE granted (Android 9 only). */
        val writeExternal: Boolean = false,
        val mediaImages: Boolean = false,
        val mediaVideo: Boolean = false,
        val mediaAudio: Boolean = false
    )

    fun mode(f: Facts): AccessMode = when {
        f.sdk >= 30 && f.allFilesAccess -> AccessMode.FULL
        f.sdk <= 28 && f.readExternal && f.writeExternal -> AccessMode.FULL
        f.sdk <= 28 && f.readExternal -> AccessMode.LIMITED_MEDIA
        f.sdk in 29..32 && f.readExternal -> AccessMode.LIMITED_MEDIA
        f.sdk >= 33 && (f.mediaImages || f.mediaVideo || f.mediaAudio) -> AccessMode.LIMITED_MEDIA
        else -> AccessMode.NONE
    }

    /** Runtime permissions to request for the limited, media-only mode at this Android level. */
    fun limitedPermissions(sdk: Int): List<String> = when {
        sdk >= 33 -> listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO")
        else -> listOf("android.permission.READ_EXTERNAL_STORAGE")
    }

    /** Runtime permissions for full access on Android 9 and older (there is no All files access page there). */
    fun legacyFullPermissions(sdk: Int): List<String> =
        if (sdk <= 28) listOf("android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE") else emptyList()

    /** True when full access can only be given on a Settings page (Android 11+). */
    fun needsAllFilesPage(sdk: Int): Boolean = sdk >= 30

    /** Whether a category can be listed at [mode]. Pictures, videos and music are media; everything else needs full access. */
    fun canList(category: Category, mode: AccessMode): Boolean = when (mode) {
        AccessMode.FULL -> true
        AccessMode.NONE -> false
        AccessMode.LIMITED_MEDIA -> category == Category.GALLERY || category == Category.IMAGES || category == Category.VIDEOS || category == Category.AUDIO
    }
}
