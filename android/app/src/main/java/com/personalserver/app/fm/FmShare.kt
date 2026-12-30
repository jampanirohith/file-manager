package com.personalserver.app.fm

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import com.personalserver.app.FileClassifier
import com.personalserver.app.ViewerOpenCoordinator
import java.io.File

/** Share and Open-with of files that are on this phone. Folders are never shared. */
object FmShare {

    /** The MIME type for several files: the exact type when all agree, the whole family (all images, say) when they share one, otherwise every type. */
    fun commonMime(names: List<String>): String {
        val mimes = names.map { FileClassifier.mimeForName(it) }.distinct()
        if (mimes.size == 1) return mimes[0]
        val families = mimes.map { it.substringBefore('/') }.distinct()
        return if (families.size == 1) families[0] + "/*" else "*/*"
    }

    fun share(activity: Activity, files: List<File>) {
        if (files.isEmpty()) return
        val uris = files.map { ViewerOpenCoordinator.uriFor(activity, it) }
        val intent = if (files.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = FileClassifier.mimeForName(files[0].name)
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonMime(files.map { it.name })
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
            }
        }
        intent.clipData = ClipData.newRawUri(files[0].name, uris[0]).also { clip -> for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i])) }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(intent, null))
    }

    fun openWith(activity: Activity, file: File) {
        val uri = ViewerOpenCoordinator.uriFor(activity, file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, FileClassifier.mimeForName(file.name))
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(intent, null))
    }
}
