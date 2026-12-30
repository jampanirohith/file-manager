package com.personalserver.app

import android.app.Activity
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.widget.Toast
import com.personalserver.app.fm.AppServices
import com.personalserver.app.fm.FmDialogs
import com.personalserver.app.hub.Diag
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.PathUtil
import com.personalserver.app.storage.StorageException
import java.io.File
import java.util.concurrent.Executors

/**
 * What the picture and video viewers can do to the file on screen: move it to another folder, rename it, delete it (into Recently deleted),
 * and show its details. Only for a file that really lives on this phone's storage or on an SD card or USB drive; a copy kept in the app's
 * own folders (a file of another device, saved offline, a cache) is never changed from here, because that would not change the original.
 */
object MediaActions {
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "ps-media-actions").apply { isDaemon = true } }

    /**
     * The files this process made addresses for (see [ViewerOpenCoordinator.uriFor]), newest last. A viewer asks it first for the file behind an
     * address: that is exact and instant. An address that arrived from another app is never in it, so another app can never name a file for
     * the viewer to delete.
     */
    private val known = object : LinkedHashMap<String, File>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, File>?): Boolean = size > KNOWN_MAX
    }
    private const val KNOWN_MAX = 600

    fun remember(uri: Uri, file: File) { synchronized(known) { known[uri.toString()] = file } }

    /** The file behind [uri] on shared storage or a removable drive, or null (a private copy, a file of another app, another device). Worker thread. */
    fun fileOf(context: Context, uri: Uri): File? {
        val file = synchronized(known) { known[uri.toString()] } ?: SiblingFiles.resolvePath(context, uri) ?: return null
        val owner = AppServices.get(context).registry.localOwnerOf(file.path) ?: return null
        // Only the volumes of the phone (internal storage, SD card, USB): the folders of this app are not "the picture".
        return file.takeIf { owner.kind != com.personalserver.app.storage.LocationKind.VAULT && file.isFile }
    }

    private fun scan(context: Context, vararg paths: String) {
        try { MediaScannerConnection.scanFile(context.applicationContext, paths, null, null) } catch (e: Exception) { Diag.log("media", "the media index was not told about a change", e) }
    }

    private fun changed(context: Context, vararg paths: String) {
        scan(context, *paths)
        AppServices.get(context).noteMediaChanged()
    }

    /** Asks, then moves [file] to Recently deleted. [onDone] runs on the main thread when it is gone. */
    fun delete(activity: Activity, file: File, onDone: () -> Unit) {
        FmDialogs.confirm(activity, "Delete \"${file.name}\"?", "It moves to Recently deleted for 30 days.", "Delete") {
            val services = AppServices.get(activity)
            pool.execute {
                try {
                    val bin = services.trashFor(file.path) ?: throw StorageException(StorageException.Kind.INVALID, "Not on a known storage")
                    bin.trash(file)
                    activity.runOnUiThread { changed(activity, file.path); if (!activity.isFinishing) onDone() }
                } catch (e: Exception) {
                    activity.runOnUiThread { toast(activity, "Couldn't delete: ${e.message ?: "something went wrong"}") }
                }
            }
        }
    }

    /** Asks for a new name (the extension is kept selectable apart from the name), then renames [file]. [onDone] gets the renamed file. */
    fun rename(activity: Activity, file: File, onDone: (File) -> Unit) {
        val services = AppServices.get(activity)
        val siblings = try { file.parentFile?.list()?.toList().orEmpty() } catch (_: Exception) { emptyList() }
        FmDialogs.prompt(activity, "Rename", file.name, "Name", "Rename", true, { PathUtil.nameProblem(it, siblings, file.name) }) { typed ->
            val name = typed.trim()
            if (name == file.name) return@prompt
            pool.execute {
                try {
                    val owner = services.registry.localOwnerOf(file.path) ?: throw StorageException(StorageException.Kind.INVALID, "Not on a known storage")
                    val item = owner.rename(file.path, name)
                    val renamed = File(item.itemId)
                    activity.runOnUiThread { changed(activity, file.path, renamed.path); if (!activity.isFinishing) onDone(renamed) }
                } catch (e: Exception) {
                    activity.runOnUiThread { toast(activity, "Couldn't rename: ${e.message ?: "something went wrong"}") }
                }
            }
        }
    }

    /** Asks for a folder on the same storage, then moves [file] there. [onDone] gets the moved file. */
    fun move(activity: Activity, file: File, onDone: (File) -> Unit) {
        val services = AppServices.get(activity)
        val owner = services.registry.localOwnerOf(file.path)
        if (owner == null) { toast(activity, "This picture can't be moved from here"); return }
        pickFolder(activity, File(owner.rootId), file.parentFile, "Move to") { folder ->
            if (folder.path == file.parent) { toast(activity, "It is already in this folder"); return@pickFolder }
            pool.execute {
                try {
                    val item = owner.move(file.path, folder.path)
                    val moved = File(item.itemId)
                    activity.runOnUiThread { changed(activity, file.path, moved.path); if (!activity.isFinishing) onDone(moved) }
                } catch (e: Exception) {
                    activity.runOnUiThread { toast(activity, "Couldn't move: ${e.message ?: "something went wrong"}") }
                }
            }
        }
    }

    /**
     * A folder picker that works on paths inside [root]: the folders inside the one it is in, "Move here" on top, "New folder" and "Up".
     * Never leaves [root]; hidden folders are not listed.
     */
    fun pickFolder(activity: Activity, root: File, start: File?, title: String, onPicked: (File) -> Unit) {
        val dir = (start ?: root).takeIf { it.isDirectory && it.path.startsWith(root.path) } ?: root
        val subs = (try { dir.listFiles() } catch (_: SecurityException) { null } ?: emptyArray<File>())
            .filter { it.isDirectory && !it.name.startsWith(".") }.sortedBy { it.name.lowercase() }
        val here = dir.path.removePrefix(root.path).ifEmpty { "/" }
        val options = ArrayList<ViewerUi.ChoiceOption>()
        options += ViewerUi.ChoiceOption("$title this folder", R.drawable.ic_check, here)
        options += ViewerUi.ChoiceOption("New folder", R.drawable.ic_new_folder)
        val up = dir.parentFile?.takeIf { dir.path != root.path && dir.path.startsWith(root.path) }
        if (up != null) options += ViewerUi.ChoiceOption("Up", R.drawable.ic_back, up.name.ifBlank { "Storage" })
        subs.forEach { options += ViewerUi.ChoiceOption(it.name, R.drawable.ic_folder) }
        ViewerUi.showChoiceDialog(activity, title, options, -1) { i ->
            val offset = if (up != null) 3 else 2
            when {
                i == 0 -> onPicked(dir)
                i == 1 -> FmDialogs.prompt(activity, "New folder", "", "Folder name", "Create", false, { PathUtil.nameProblem(it, subs.map { s -> s.name }) }) { typed ->
                    val created = File(dir, typed.trim())
                    if (created.mkdir() || created.isDirectory) pickFolder(activity, root, created, title, onPicked) else toast(activity, "Couldn't create the folder")
                }
                up != null && i == 2 -> pickFolder(activity, root, up, title, onPicked)
                else -> pickFolder(activity, root, subs[i - offset], title, onPicked)
            }
        }
    }

    private fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}
