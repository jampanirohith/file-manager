package com.personalserver.app.fm

import android.Manifest
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import com.personalserver.app.storage.AccessMode
import com.personalserver.app.storage.AccessPolicy
import com.personalserver.app.storage.StorageInfo
import java.io.File

/** A mounted storage volume: shared internal storage ("phone") or a removable one (SD card, USB drive). */
class VolumeInfo(val id: String, val label: String, val dir: File, val primary: Boolean, val removable: Boolean)

object VolumeCatalog {

    const val PHONE_ID = "phone"

    /** Mounted volumes, shared internal storage first. Never throws: an unreadable volume is simply left out. */
    fun detect(context: Context): List<VolumeInfo> {
        val out = ArrayList<VolumeInfo>()
        try {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            for ((v, dir) in volumesWithDirs(context, sm)) {
                val state = v.state
                if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val id = if (v.isPrimary) PHONE_ID else "vol:" + (v.uuid ?: dir.name)
                val label = if (v.isPrimary) "This phone" else (v.getDescription(context)?.takeIf { it.isNotBlank() } ?: "SD card")
                out += VolumeInfo(id, label, dir, v.isPrimary, v.isRemovable)
            }
        } catch (_: Exception) { }
        if (out.none { it.primary }) {
            @Suppress("DEPRECATION") val dir = Environment.getExternalStorageDirectory()
            out.add(0, VolumeInfo(PHONE_ID, "This phone", dir, true, false))
        }
        return out.sortedByDescending { it.primary }
    }

    private fun volumesWithDirs(context: Context, sm: StorageManager): List<Pair<StorageVolume, File>> {
        if (Build.VERSION.SDK_INT >= 30) return sm.storageVolumes.mapNotNull { v -> v.directory?.let { v to it } }
        // Android 9 and 10 have no public path for a volume: the app's own folder on each volume tells where its root is.
        val found = ArrayList<Pair<StorageVolume, File>>()
        for (f in context.getExternalFilesDirs(null).filterNotNull()) {
            val v = sm.getStorageVolume(f) ?: continue
            found += v to File(f.path.substringBefore("/Android/data"))
        }
        // A USB drive has no app folder on it, so it is missing from the list above. Every removable volume mounts at /storage/<its id>.
        for (v in sm.storageVolumes) {
            if (v.isPrimary || found.any { (known, _) -> known.uuid == v.uuid }) continue
            val dir = v.uuid?.let { File("/storage/$it") } ?: continue
            if (dir.isDirectory && dir.canRead()) found += v to dir
        }
        return found
    }

    /**
     * Capacity as the phone's own storage settings show it (64 GB, not the 54 GB of the data partition) where Android can tell.
     * Only the phone's own storage can be asked of the system's statistics service (it takes the default volume); an SD card or USB drive is
     * measured from its folder. A card that was just taken out has no folder any more: that is "unknown", not a size of zero. May block
     * for a while on a failing card, so it is only called from [SpaceReader] (with a time limit), never from the main thread.
     */
    fun capacity(context: Context, volume: VolumeInfo): StorageInfo? = try {
        if (volume.primary && Build.VERSION.SDK_INT >= 26) {
            val stats = context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            StorageInfo(stats.getTotalBytes(StorageManager.UUID_DEFAULT), stats.getFreeBytes(StorageManager.UUID_DEFAULT))
        } else fromFolder(volume)
    } catch (_: Exception) {
        try { fromFolder(volume) } catch (_: Exception) { null }
    }

    private fun fromFolder(volume: VolumeInfo): StorageInfo? {
        if (!volume.dir.exists()) return null
        val stat = android.os.StatFs(volume.dir.path)
        val total = stat.totalBytes
        return if (total > 0) StorageInfo(total, stat.availableBytes.coerceIn(0, total)) else null
    }
}

/** Reads what the system currently allows (a thin Android wrapper; the decision logic is [AccessPolicy]). */
object AccessProbe {

    fun facts(context: Context): AccessPolicy.Facts {
        fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val sdk = Build.VERSION.SDK_INT
        return AccessPolicy.Facts(
            sdk = sdk,
            allFilesAccess = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else false,
            readExternal = sdk <= 32 && granted(Manifest.permission.READ_EXTERNAL_STORAGE),
            writeExternal = sdk <= 28 && granted(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            mediaImages = sdk >= 33 && granted(Manifest.permission.READ_MEDIA_IMAGES),
            mediaVideo = sdk >= 33 && granted(Manifest.permission.READ_MEDIA_VIDEO),
            mediaAudio = sdk >= 33 && granted(Manifest.permission.READ_MEDIA_AUDIO)
        )
    }

    fun mode(context: Context): AccessMode = AccessPolicy.mode(facts(context))
}
