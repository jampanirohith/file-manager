package com.example.universalviewer

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.example.universalviewer.html.AssetBudget
import com.example.universalviewer.html.HtmlAssets
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Read-only view of a folder the user granted through the system folder picker. It answers "give me this relative
 * file" for the HTML viewer and can never leave the folder: lookups walk one validated name at a time through the
 * provider (a name can't contain a separator), and every file passes the [AssetBudget] before it is opened.
 */
class HtmlAssetFolder(private val context: Context, val treeUri: Uri) {

    class Opened(val stream: InputStream, val mime: String, val length: Long)

    sealed interface Lookup {
        class Found(val opened: Opened) : Lookup
        object Missing : Lookup
        class Refused(val reason: String) : Lookup
    }

    private val root: DocumentFile? = try { DocumentFile.fromTreeUri(context, treeUri) } catch (_: Exception) { null }
    val budget = AssetBudget()

    private val listings = HashMap<String, Map<String, DocumentFile>>()

    val displayName: String get() = root?.name ?: "the chosen folder"

    fun isReadable(): Boolean = try { root != null && root.exists() && root.canRead() } catch (_: Exception) { false }

    fun lookup(segments: List<String>): Lookup {
        val top = root ?: return Lookup.Missing
        var dir: DocumentFile = top
        var key = ""
        for ((i, name) in segments.withIndex()) {
            val children = childrenOf(key, dir) ?: return Lookup.Refused("the folder is too large to list")
            val child = children[name] ?: caseInsensitive(children, name) ?: return Lookup.Missing
            val last = i == segments.size - 1
            if (last) {
                if (child.isDirectory) return Lookup.Missing
                return openFile(child, segments.joinToString("/"))
            }
            if (!child.isDirectory) return Lookup.Missing
            dir = child
            key = if (key.isEmpty()) name else "$key/$name"
        }
        return Lookup.Missing
    }

    /** True when a file with this exact name sits directly in the folder root (used to locate the opened page). */
    fun hasRootFile(name: String): Boolean {
        val top = root ?: return false
        val children = childrenOf("", top) ?: return false
        return children[name]?.isFile == true
    }

    private fun openFile(file: DocumentFile, path: String): Lookup {
        val declared = try { file.length() } catch (_: Exception) { -1L }
        val refusal = budget.admit(path, declared.coerceAtLeast(0))
        if (refusal != null) return Lookup.Refused(refusal)
        val stream = try { context.contentResolver.openInputStream(file.uri) } catch (_: Exception) { null }
            ?: return Lookup.Missing
        val mime = HtmlAssets.mimeFor(file.name ?: path)
        // The declared length can lie; never hand out more than the per-file limit.
        return Lookup.Found(Opened(LimitedStream(stream, budget.maxFileBytes), mime, declared))
    }

    private fun childrenOf(key: String, dir: DocumentFile): Map<String, DocumentFile>? = synchronized(listings) {
        listings[key] ?: run {
            val map = LinkedHashMap<String, DocumentFile>()
            var n = 0
            val files = try { dir.listFiles() } catch (_: Exception) { emptyArray() }
            for (f in files) {
                val name = f.name ?: continue
                if (++n > MAX_DIR_ENTRIES) return null
                map[name] = f
            }
            listings[key] = map
            map
        }
    }

    /** Web authors often mismatch case; accept it only when exactly one entry matches. */
    private fun caseInsensitive(children: Map<String, DocumentFile>, name: String): DocumentFile? {
        var found: DocumentFile? = null
        for ((k, v) in children) {
            if (k.equals(name, ignoreCase = true)) {
                if (found != null) return null
                found = v
            }
        }
        return found
    }

    private class LimitedStream(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (remaining <= 0) throw IOException("file exceeds the size limit")
            val b = super.read()
            if (b >= 0) remaining--
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) throw IOException("file exceeds the size limit")
            val n = super.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
    }

    private companion object {
        const val MAX_DIR_ENTRIES = 20000
    }
}
