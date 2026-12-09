package com.example.universalviewer

import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.io.RandomAccess
import com.example.universalviewer.zip.ZipArchive
import com.example.universalviewer.zip.ZipEncryptedException
import com.example.universalviewer.zip.ZipEntryInfo
import com.example.universalviewer.zip.ZipFormatException
import com.example.universalviewer.zip.ZipLimitException

/**
 * Browse a ZIP like a folder tree and extract from it safely.
 *
 * - The entry list is read once; folder navigation and sorting then happen in memory.
 * - Extraction goes into a new, uniquely named folder in a location the user picks, never overwrites anything,
 *   skips unsafe paths (traversal, absolute, drive letters) and stops at the limits in [ArchivePolicy].
 * - Long-press selects files and folders to extract just those. Extraction shows progress and can be cancelled.
 * - Password-protected archives are reported as such; nothing is guessed.
 * - ZIP symbolic links are written as ordinary files (the content of the link text); links are never created.
 */
class ZipViewerActivity : AppCompatActivity() {

    private class Raw(val path: String, val size: Long, val isDir: Boolean, val info: ZipEntryInfo? = null)

    private class Index(
        val entries: List<Raw>,
        val skippedUnsafe: Int,
        val truncated: Boolean,
        val encrypted: Boolean,
        val error: String?
    )

    private lateinit var uri: Uri
    private lateinit var fileName: String
    private lateinit var toolbar: Toolbar
    private lateinit var body: FrameLayout
    private lateinit var listView: ListView
    private lateinit var breadcrumb: TextView
    private lateinit var selectionBar: LinearLayout
    private lateinit var selectionLabel: TextView

    private var index: Index? = null
    /** Central-directory reader; kept open for the viewer's lifetime so preview/extract never rescan the archive. */
    @Volatile private var archive: ZipArchive? = null
    private val entryByPath = HashMap<String, ZipEntryInfo>()
    private val indexCancel = AtomicBoolean(false)
    private var currentPrefix = ""
    private var shown: List<ArchivePolicy.Item> = emptyList()
    private var sortMode = ArchivePolicy.SortMode.NAME
    private val selected = LinkedHashSet<String>()
    private var selecting = false
    /** What the folder picker was opened for: null = extract everything. */
    private var pendingSelection: Set<String>? = null

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) startExtraction(tree, pendingSelection)
    }

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "archive.zip"
        currentPrefix = ViewerStateStore.zipPath(this, uri)
        sortMode = ArchivePolicy.SortMode.values().getOrElse(ViewerStateStore.zipSortMode(this)) { ArchivePolicy.SortMode.NAME }

        ViewerUi.edgeToEdge(this)
        val root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { goBack() },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, archiveSummary()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            menu = listOf(
                MenuAction("select", "Select items", R.drawable.ic_check) { beginSelection(null) },
                MenuAction("extract_all", "Extract all", R.drawable.ic_extract, subtitle = "Choose a folder") { askForFolder(null) }
            ),
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName),
            actions = listOf(ToolbarAction("Sort", R.drawable.ic_sort) { chooseSort() })
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))

        breadcrumb = TextView(this).apply {
            textSize = 13f
            setTextColor(ViewerUtils.SECONDARY)
            background = ViewerUi.pillBackground(this@ZipViewerActivity, false)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setPadding(dp(14), dp(7), dp(14), dp(7))
            compoundDrawablePadding = dp(8)
            ViewerUi.icon(this@ZipViewerActivity, R.drawable.ic_folder, ViewerUtils.SECONDARY)?.let { folder ->
                folder.setBounds(0, 0, dp(16), dp(16))
                setCompoundDrawables(folder, null, null, null)
            }
            visibility = View.GONE
        }
        root.addView(breadcrumb, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(16), dp(10), dp(16), dp(6)) })

        listView = ListView(this).apply {
            setBackgroundColor(ViewerUtils.BACKGROUND)
            divider = InsetDrawable(ColorDrawable(ViewerUtils.HAIRLINE), dp(72), 0, 0, 0)
            dividerHeight = 1
            selector = ViewerUi.ripple(this@ZipViewerActivity, null, 0)
            onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ -> onItemTapped(position) }
            onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, position, _ ->
                shown.getOrNull(position)?.let { beginSelection(it.fullName) }
                true
            }
        }
        body = FrameLayout(this)
        body.addView(ViewerUi.loadingScreen(this, "Reading archive…"), ViewGroup.LayoutParams(-1, -1))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        selectionLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(ViewerUtils.FOREGROUND)
        }
        selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@ZipViewerActivity, 20, raised = true)
            setPadding(dp(18), dp(8), dp(10), dp(8))
            visibility = View.GONE
            addView(selectionLabel, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ViewerUi.pillButton(this@ZipViewerActivity, "Cancel", primary = false) { endSelection() },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(ViewerUi.pillButton(this@ZipViewerActivity, "Extract", primary = true) {
                if (selected.isEmpty()) Toast.makeText(this@ZipViewerActivity, "Select at least one item", Toast.LENGTH_SHORT).show()
                else askForFolder(selected.toSet())
            })
        }
        root.addView(selectionBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(6), dp(12), dp(10)) })

        setContentView(root)
        loadIndex()
    }

    // ---- reading ------------------------------------------------------------------------------------------

    private fun loadIndex() {
        Thread({
            val result = readIndex()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                index = result
                showIndex(result)
            }
        }, "uv-zip-index").start()
    }

    private fun readIndex(): Index {
        val raws = ArrayList<Raw>()
        var skipped = 0
        try {
            val source: RandomAccess = AndroidSources.open(this, uri, cancelled = { indexCancel.get() }, spillTag = "zip")
            val opened = try {
                ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_LISTING_ENTRIES, truncate = true, cancelled = { indexCancel.get() })
            } catch (e: Throwable) { source.close(); throw e }
            archive = opened
            for (info in opened.entries) {
                val path = ArchivePolicy.safeRelativePath(info.name)
                if (path == null) { skipped++; continue }
                if (!info.isDirectory && !entryByPath.containsKey(path)) entryByPath[path] = info
                raws.add(Raw(path, info.size, info.isDirectory, info))
            }
            val files = raws.filter { !it.isDir }
            val allEncrypted = files.isNotEmpty() && files.all { it.info?.encrypted == true }
            if (allEncrypted) return Index(emptyList(), 0, false, true, null)
            return Index(raws, skipped, opened.truncated, false, null)
        } catch (e: java.util.concurrent.CancellationException) {
            return Index(emptyList(), 0, false, false, "Reading was cancelled.")
        } catch (e: ZipLimitException) {
            return Index(emptyList(), 0, false, false, e.message ?: "This archive is too large to open safely.")
        } catch (e: ZipEncryptedException) {
            return Index(emptyList(), 0, false, true, null)
        } catch (e: ZipFormatException) {
            return Index(raws, skipped, false, false, "This doesn't look like a valid ZIP archive (${e.message.orEmpty().ifBlank { "unreadable" }}).")
        } catch (e: AndroidSources.TooLargeException) {
            return Index(emptyList(), 0, false, false, e.message)
        } catch (e: java.io.IOException) {
            return Index(raws, skipped, false, false, "The archive could not be read (${e.message ?: e.javaClass.simpleName}).")
        } catch (e: SecurityException) {
            return Index(emptyList(), 0, false, false, "Access to this file was revoked.")
        } catch (e: Exception) {
            return Index(raws, skipped, false, false, "The archive could not be read (${e.javaClass.simpleName}).")
        }
    }

    override fun onDestroy() {
        indexCancel.set(true)
        runCatching { archive?.close() }
        archive = null
        super.onDestroy()
    }

    private fun showIndex(result: Index) {
        body.removeAllViews()
        when {
            result.encrypted -> body.addView(
                ViewerUi.errorScreen(this, "This archive is password-protected. This viewer can't open encrypted ZIP files.") { openWith() },
                ViewGroup.LayoutParams(-1, -1)
            )
            result.error != null && result.entries.isEmpty() -> body.addView(
                ViewerUi.errorScreen(this, result.error) { openWith() }, ViewGroup.LayoutParams(-1, -1)
            )
            result.entries.isEmpty() -> body.addView(
                ViewerUi.errorScreen(this, "This archive is empty."), ViewGroup.LayoutParams(-1, -1)
            )
            else -> {
                body.addView(listView, ViewGroup.LayoutParams(-1, -1))
                refreshList()
                val notes = mutableListOf<String>()
                if (result.truncated) notes += "Only the first ${"%,d".format(ArchivePolicy.MAX_LISTING_ENTRIES)} entries are listed."
                if (result.skippedUnsafe > 0) notes += "${result.skippedUnsafe} entries with unsafe paths are hidden."
                if (result.error != null) notes += result.error
                if (notes.isNotEmpty()) Toast.makeText(this, notes.joinToString(" "), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openWith() = ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName))

    private fun archiveSummary(): String? {
        val idx = index ?: return null
        val files = idx.entries.count { !it.isDir }
        val folders = idx.entries.count { it.isDir }
        val total = idx.entries.filter { !it.isDir && it.size >= 0 }.sumOf { it.size }
        return "Files: $files\nFolders: $folders\nUncompressed size: ${ViewerUtils.formatSize(total)}"
    }

    // ---- listing ------------------------------------------------------------------------------------------

    private fun itemsFor(prefix: String): List<ArchivePolicy.Item> {
        val idx = index ?: return emptyList()
        val folderCounts = LinkedHashMap<String, Int>()
        val files = ArrayList<ArchivePolicy.Item>()
        for (r in idx.entries) {
            if (!r.path.startsWith(prefix)) continue
            val rel = r.path.substring(prefix.length)
            if (rel.isEmpty()) continue
            val slash = rel.indexOf('/')
            when {
                slash >= 0 -> folderCounts[rel.substring(0, slash)] = (folderCounts[rel.substring(0, slash)] ?: 0) + 1
                r.isDir -> folderCounts.putIfAbsent(rel, 0)
                else -> files.add(ArchivePolicy.Item(r.path, rel, false, r.size))
            }
        }
        val folders = folderCounts.map { (name, count) -> ArchivePolicy.Item("$prefix$name/", name, true, count.toLong()) }
        return ArchivePolicy.sort(folders + files, sortMode)
    }

    private fun refreshList() {
        var items = itemsFor(currentPrefix)
        if (items.isEmpty() && currentPrefix.isNotEmpty()) {
            // A saved folder that no longer exists in this archive: start from the top.
            currentPrefix = ""
            ViewerStateStore.saveZipPath(this, uri, "")
            items = itemsFor("")
        }
        shown = items
        breadcrumb.visibility = if (currentPrefix.isBlank()) View.GONE else View.VISIBLE
        breadcrumb.text = "/${currentPrefix.trimEnd('/')}/"
        val first = listView.firstVisiblePosition
        listView.adapter = EntryAdapter()
        if (first in shown.indices) listView.setSelection(first)
    }

    private fun chooseSort() {
        val labels = arrayOf("Name", "Size (largest first)", "Type")
        AlertDialog.Builder(this)
            .setTitle("Sort files by")
            .setSingleChoiceItems(labels, sortMode.ordinal) { dialog, which ->
                dialog.dismiss()
                sortMode = ArchivePolicy.SortMode.values()[which]
                ViewerStateStore.saveZipSortMode(this, which)
                if (index?.entries?.isNotEmpty() == true) refreshList()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- navigation / selection ---------------------------------------------------------------------------

    private fun goBack() {
        when {
            selecting -> endSelection()
            currentPrefix.isNotEmpty() -> {
                currentPrefix = currentPrefix.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                ViewerStateStore.saveZipPath(this, uri, currentPrefix)
                refreshList()
            }
            else -> finish()
        }
    }

    private fun onItemTapped(position: Int) {
        val item = shown.getOrNull(position) ?: return
        if (selecting) {
            if (!selected.remove(item.fullName)) selected.add(item.fullName)
            updateSelectionUi()
            return
        }
        if (item.isDirectory) {
            currentPrefix = item.fullName
            ViewerStateStore.saveZipPath(this, uri, currentPrefix)
            refreshList()
        } else {
            previewEntry(item)
        }
    }

    private fun beginSelection(first: String?) {
        selecting = true
        if (first != null) selected.add(first)
        updateSelectionUi()
    }

    private fun endSelection() {
        selecting = false
        selected.clear()
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        selectionLabel.text = if (selected.isEmpty()) "Tap items to select" else "${selected.size} selected"
        (listView.adapter as? BaseAdapter)?.notifyDataSetChanged()
    }

    // ---- preview ------------------------------------------------------------------------------------------

    private fun previewEntry(item: ArchivePolicy.Item) {
        if (item.size > ArchivePolicy.MAX_PREVIEW_BYTES) {
            Toast.makeText(this, "This file is too large to preview (limit ${ArchivePolicy.MAX_PREVIEW_BYTES / (1024 * 1024)} MB). Extract it instead.", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Opening…", Toast.LENGTH_SHORT).show()
        Thread({
            try {
                val name = item.displayName.substringAfterLast('/')
                val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifBlank { "entry" }
                val output = File(cacheDir, "uv_${System.currentTimeMillis()}_$safeName")
                val written = copyEntryTo(item.fullName, output)
                if (written == null) {
                    runOnUiThread { Toast.makeText(this, "That file wasn't found in the archive", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                if (written >= ArchivePolicy.MAX_PREVIEW_BYTES) {
                    output.delete()
                    runOnUiThread { Toast.makeText(this, "This file is too large to preview. Extract it instead.", Toast.LENGTH_LONG).show() }
                    return@Thread
                }
                val contentUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", output)
                val open = Intent(this, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    setDataAndType(contentUri, FileTypeDetector.mimeForName(name))
                    clipData = ClipData.newRawUri(name, contentUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runOnUiThread { startActivity(open) }
            } catch (_: ZipEncryptedException) {
                runOnUiThread { Toast.makeText(this, "This file is password-protected and can't be opened here", Toast.LENGTH_LONG).show() }
            } catch (_: ZipLimitException) {
                runOnUiThread { Toast.makeText(this, "This file expands beyond the preview limit. Extract it instead.", Toast.LENGTH_LONG).show() }
            } catch (_: Exception) {
                runOnUiThread { Toast.makeText(this, "Couldn't open this file", Toast.LENGTH_SHORT).show() }
            }
        }, "uv-zip-preview").start()
    }

    /** Streams the named entry into [output]. Returns bytes written, or null when the entry isn't in the archive. */
    private fun copyEntryTo(path: String, output: File): Long? {
        val zip = archive ?: throw IllegalStateException("The archive is closed")
        val entry = entryByPath[path] ?: return null
        if (entry.encrypted) throw ZipEncryptedException("encrypted entry")
        // The stream itself refuses to inflate past the preview limit, however the entry's headers lie.
        zip.open(entry, ArchivePolicy.MAX_PREVIEW_BYTES).use { input ->
            return output.outputStream().use { out -> TempFileManager.writeDocument(input, out, ArchivePolicy.MAX_PREVIEW_BYTES) }
        }
    }

    // ---- extraction ---------------------------------------------------------------------------------------

    private fun askForFolder(selection: Set<String>?) {
        pendingSelection = selection
        try {
            pickFolder.launch(null)
        } catch (_: Exception) {
            Toast.makeText(this, "No folder picker is available on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun included(path: String, selection: Set<String>?): Boolean {
        if (selection == null) return true
        return selection.any { s ->
            if (s.endsWith("/")) path == s.trimEnd('/') || path.startsWith(s) else path == s
        }
    }

    private class Progress(var files: Int = 0, var bytes: Long = 0, var skipped: Int = 0, var encrypted: Int = 0)

    private fun startExtraction(treeUri: Uri, selection: Set<String>?) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val cancel = AtomicBoolean(false)
        val progress = Progress()
        val label = TextView(this).apply {
            text = "Starting…"
            textSize = 14f
            setTextColor(ViewerUtils.FOREGROUND)
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Extracting")
            .setView(label)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> cancel.set(true) }
            .create()
        dialog.show()
        endSelection()

        Thread({
            var folderName = ""
            var outcome: String
            try {
                val tree = DocumentFile.fromTreeUri(this, treeUri) ?: throw IllegalStateException("That folder can't be accessed.")
                val base = fileName.substringBeforeLast('.', fileName).ifBlank { "archive" }
                    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                folderName = ShareNaming.uniqueName(base) { tree.findFile(it) != null }
                val destination = tree.createDirectory(folderName) ?: throw IllegalStateException("Couldn't create a folder there.")
                val guard = ArchivePolicy.Guard(FileTypeDetector.getSize(this, uri) ?: 0L)
                val directories = HashMap<String, DocumentFile>()
                directories[""] = destination
                var lastUi = 0L

                fun directoryFor(parts: List<String>): DocumentFile {
                    var key = ""
                    var current = destination
                    for (part in parts) {
                        key = if (key.isEmpty()) part else "$key/$part"
                        current = directories.getOrPut(key) {
                            current.findFile(part)?.takeIf { it.isDirectory }
                                ?: current.createDirectory(part)
                                ?: throw IllegalStateException("Couldn't create the folder \"$part\".")
                        }
                    }
                    return current
                }

                val zip = archive ?: throw IllegalStateException("The archive is no longer open.")
                val buffer = ByteArray(64 * 1024)
                // Only entries that are selected, safe and plain files/folders are ever read: skipped entries cost nothing.
                for (entry in zip.entries) {
                    if (cancel.get()) break
                    val path = ArchivePolicy.safeRelativePath(entry.name)
                    if (path == null) { progress.skipped++; continue }
                    if (!included(path, selection)) continue
                    guard.startEntry(if (entry.isDirectory) -1L else entry.size)
                    val parts = path.split('/')
                    if (entry.isDirectory) {
                        directoryFor(parts)
                        continue
                    }
                    if (entry.encrypted) { progress.encrypted++; continue }
                    val parent = directoryFor(parts.dropLast(1))
                    val name = ShareNaming.uniqueName(parts.last()) { parent.findFile(it) != null }
                    val target = parent.createFile(FileTypeDetector.mimeForName(name), name)
                        ?: throw IllegalStateException("Couldn't create \"$name\".")
                    var complete = false
                    try {
                        val out = contentResolver.openOutputStream(target.uri) ?: throw IllegalStateException("Couldn't write \"$name\".")
                        out.use { sink ->
                            // The stream refuses to inflate past what the guard still allows, whatever the headers claim.
                            zip.open(entry, guard.remainingForEntry() + 1).use { input ->
                                while (true) {
                                    if (cancel.get()) break
                                    val n = input.read(buffer)
                                    if (n < 0) { complete = true; break }
                                    guard.addBytes(n.toLong())
                                    sink.write(buffer, 0, n)
                                    progress.bytes += n
                                    val now = System.currentTimeMillis()
                                    if (now - lastUi > 200) {
                                        lastUi = now
                                        val text = "${progress.files} files · ${ViewerUtils.formatSize(progress.bytes)}\n$name"
                                        runOnUiThread { label.text = text }
                                    }
                                }
                            }
                        }
                    } finally {
                        if (!complete) runCatching { target.delete() } // never leave a half-written file behind
                    }
                    if (complete) progress.files++
                }
                outcome = if (cancel.get()) "Cancelled. ${progress.files} files were already extracted."
                else "Extracted ${progress.files} files (${ViewerUtils.formatSize(progress.bytes)})."
                if (progress.skipped > 0) outcome += "\nSkipped ${progress.skipped} entries with unsafe paths."
                if (progress.encrypted > 0) outcome += "\nSkipped ${progress.encrypted} password-protected files."
                if (folderName.isNotEmpty()) outcome += "\nFolder: $folderName"
            } catch (e: ArchivePolicy.LimitException) {
                outcome = "Stopped: ${e.reason}\n${progress.files} files were extracted before that."
            } catch (e: ZipLimitException) {
                outcome = "Stopped: a file in the archive expands beyond the allowed size (possible archive bomb).\n${progress.files} files were extracted before that."
            } catch (e: Exception) {
                outcome = "Extraction failed: ${e.message ?: e.javaClass.simpleName}\n${progress.files} files were extracted before that."
            }
            runOnUiThread {
                runCatching { dialog.dismiss() }
                if (!isDestroyed) {
                    AlertDialog.Builder(this).setTitle("Extraction").setMessage(outcome).setPositiveButton("OK", null).show()
                }
            }
        }, "uv-zip-extract").start()
    }

    // ---- rows ---------------------------------------------------------------------------------------------

    private fun iconFor(item: ArchivePolicy.Item): Int {
        if (item.isDirectory) return R.drawable.ic_folder
        return when (FileTypeDetector.extensionOf(item.displayName)) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "svg" -> R.drawable.ic_image
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus", "amr" -> R.drawable.ic_music
            "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp" -> R.drawable.ic_video
            "pdf", "md", "txt", "log", "csv", "tex", "docx", "xlsx", "pptx", "odt", "rtf" -> R.drawable.ic_doc
            "zip", "cbz", "7z", "rar", "tar", "gz" -> R.drawable.ic_archive
            "py", "kt", "kts", "java", "c", "cpp", "h", "hpp", "js", "rs", "go", "swift", "dart", "php", "rb", "lua", "sh", "bash", "html", "xml", "css", "json", "yaml", "yml" -> R.drawable.ic_code
            else -> R.drawable.ic_file
        }
    }

    private class RowHolder(val icon: ImageView, val name: TextView, val meta: TextView)

    private inner class EntryAdapter : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: buildRow()
            val holder = row.tag as RowHolder
            val item = shown[position]
            val isSelected = selecting && item.fullName in selected
            holder.icon.setImageDrawable(
                ViewerUi.icon(
                    this@ZipViewerActivity,
                    if (isSelected) R.drawable.ic_keep else iconFor(item),
                    if (item.isDirectory || isSelected) ViewerUtils.FOREGROUND else ViewerUtils.SECONDARY
                )
            )
            row.setBackgroundColor(if (isSelected) UvPalette.from(this@ZipViewerActivity).pillFill else 0)
            holder.name.text = item.displayName
            holder.meta.text = when {
                item.isDirectory -> if (item.size > 0) "Folder · ${item.size} items" else "Folder"
                item.size >= 0 -> "${ViewerUtils.kindLabel(item.displayName)} · ${ViewerUtils.formatSize(item.size)}"
                else -> ViewerUtils.kindLabel(item.displayName)
            }
            return row
        }

        private fun buildRow(): View {
            val ctx = this@ZipViewerActivity
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                minimumHeight = dp(64)
            }
            val icon = ImageView(ctx).apply {
                background = ViewerUi.glassBackground(ctx, 12)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(9)
                setPadding(pad, pad, pad, pad)
            }
            row.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(16) })
            val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val name = TextView(ctx).apply {
                textSize = 16f
                setTextColor(ViewerUtils.FOREGROUND)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val meta = TextView(ctx).apply {
                textSize = 12f
                setTextColor(ViewerUtils.SECONDARY)
                maxLines = 1
            }
            texts.addView(name, LinearLayout.LayoutParams(-1, -2))
            texts.addView(meta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            row.tag = RowHolder(icon, name, meta)
            return row
        }
    }
}
