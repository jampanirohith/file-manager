package com.filemanager.app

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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import com.filemanager.app.io.AndroidSources
import com.filemanager.app.io.RandomAccess
import com.filemanager.app.archive.ArchiveBackend
import com.filemanager.app.archive.ArchiveEntryInfo
import com.filemanager.app.archive.ArchiveExtractor
import com.filemanager.app.archive.ArchiveException
import com.filemanager.app.archive.ArchiveException.Kind

/**
 * The shared archive browser: folders, breadcrumbs, sorting, selection, preview and extraction for every archive format.
 * A format supplies an [ArchiveBackend] ([ZipViewerActivity], [SevenZViewerActivity]); everything the person sees and every safety
 * rule lives here once.
 *
 * - The entry list is read once; folder navigation and sorting then happen in memory.
 * - Extraction goes into a new, uniquely named folder in a location the user picks, never overwrites anything,
 *   skips unsafe paths (traversal, absolute, drive letters, NUL) and stops at the limits in [ArchivePolicy], counting the bytes
 *   actually decompressed, not the sizes the archive declares.
 * - Long-press selects files and folders to extract just those. Extraction shows progress and can be cancelled; a half-written file
 *   is deleted.
 * - Archive links (symbolic links) are written as ordinary files holding the link text; links are never created, and nested
 *   archives are never extracted automatically.
 * - Password-protected archives: formats that can open them ([supportsPasswords]) ask for the password, only when it is needed,
 *   keep it only in memory and wipe it; the others say plainly that they can't.
 * - A reader that cannot serve two requests at once ([ArchiveBackend.serialized]) runs one preview or extraction at a time and
 *   shows a cancellable progress dialog for a preview instead of freezing silently.
 */
abstract class ArchiveViewerActivity : AppCompatActivity() {

    /** Short format name for messages: "ZIP", "7z". */
    protected abstract val formatName: String
    protected abstract val defaultFileName: String
    protected abstract val workerTag: String
    protected open val supportsPasswords: Boolean = false

    /**
     * Opens the format's reader over [source]. Runs on a worker thread; throws [ArchiveException] for anything the person should be
     * told about, or [java.util.concurrent.CancellationException] when [cancelled] fires. [password] is only passed after the person
     * typed one. The source belongs to the caller until this returns normally: on a throw the caller closes it.
     */
    protected abstract fun openBackend(source: RandomAccess, password: CharArray?, cancelled: () -> Boolean): ArchiveBackend

    /** What to say when an archive cannot be opened without a password and this viewer has none to offer. */
    protected open fun passwordUnsupportedMessage(): String = "This archive is password-protected. This viewer can't open encrypted $formatName files."

    private class Raw(val path: String, val size: Long, val isDir: Boolean, val info: ArchiveEntryInfo? = null)

    private class Index(
        val entries: List<Raw>,
        val skippedUnsafe: Int,
        val truncated: Boolean,
        val encrypted: Boolean,
        val error: String?,
        /** The headers are encrypted: nothing can be listed until a password is given (formats that support passwords only). */
        val needsPassword: Boolean = false,
        /** A password was given and did not work. */
        val wrongPassword: Boolean = false
    )

    private lateinit var uri: Uri
    protected lateinit var fileName: String
    private set
    private lateinit var toolbar: Toolbar
    private lateinit var body: FrameLayout
    private lateinit var listView: ListView
    private lateinit var breadcrumb: TextView
    private lateinit var selectionBar: LinearLayout
    private lateinit var selectionLabel: TextView

    private var index: Index? = null
    /** The format's reader; kept open for the viewer's lifetime so preview/extract never rescan the archive. */
    @Volatile private var backend: ArchiveBackend? = null
    private val entryByPath = HashMap<String, ArchiveEntryInfo>()
    private val indexCancel = AtomicBoolean(false)
    /** True while a preview or extraction owns a reader that cannot be shared (see [ArchiveBackend.serialized]). */
    private val operationBusy = AtomicBoolean(false)
    /** Cancel flag of the running preview; extraction has its own. */
    private val operationCancel = AtomicBoolean(false)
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
        fileName = FileTypeDetector.getFileName(this, uri) ?: defaultFileName
        currentPrefix = ViewerStateStore.zipPath(this, uri)
        sortMode = ArchivePolicy.SortMode.values().getOrElse(ViewerStateStore.zipSortMode(this)) { ArchivePolicy.SortMode.NAME }

        ViewerUi.edgeToEdge(this)
        val root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        BackPolicy.install(this,
            BackLayer("selection", { selecting }, { endSelection() }),
            BackLayer("folder", { currentPrefix.isNotEmpty() }, { goUpOneFolder() }))

        toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { BackPolicy.up(this) },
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
            background = ViewerUi.pillBackground(this@ArchiveViewerActivity, false)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setPadding(dp(14), dp(7), dp(14), dp(7))
            compoundDrawablePadding = dp(8)
            ViewerUi.icon(this@ArchiveViewerActivity, R.drawable.ic_folder, ViewerUtils.SECONDARY)?.let { folder ->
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
            selector = ViewerUi.ripple(this@ArchiveViewerActivity, null, 0)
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
            background = ViewerUi.glassBackground(this@ArchiveViewerActivity, 20, raised = true)
            setPadding(dp(18), dp(8), dp(10), dp(8))
            visibility = View.GONE
            addView(selectionLabel, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ViewerUi.pillButton(this@ArchiveViewerActivity, "Cancel", primary = false) { endSelection() },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(ViewerUi.pillButton(this@ArchiveViewerActivity, "Extract", primary = true) {
                if (selected.isEmpty()) Toast.makeText(this@ArchiveViewerActivity, "Select at least one item", Toast.LENGTH_SHORT).show()
                else askForFolder(selected.toSet())
            })
        }
        root.addView(selectionBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(6), dp(12), dp(10)) })

        setContentView(root)
        loadIndex(null)
    }

    // ---- reading ------------------------------------------------------------------------------------------

    private fun loadIndex(password: CharArray?) {
        Thread({
            val result = readIndex(password)
            password?.fill('\u0000')
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                index = result
                showIndex(result)
            }
        }, "uv-$workerTag-index").start()
    }

    private fun readIndex(password: CharArray?): Index {
        val raws = ArrayList<Raw>()
        var skipped = 0
        try {
            val source: RandomAccess = AndroidSources.open(this, uri, cancelled = { indexCancel.get() }, spillTag = workerTag)
            val opened = try {
                openBackend(source, password, { indexCancel.get() })
            } catch (e: Throwable) { source.close(); throw e }
            backend = opened
            for (info in opened.entries) {
                val path = ArchivePolicy.safeRelativePath(info.name)
                if (path == null) { skipped++; continue }
                if (!info.isDirectory && !entryByPath.containsKey(path)) entryByPath[path] = info
                raws.add(Raw(path, info.size, info.isDirectory, info))
            }
            val files = raws.filter { !it.isDir }
            val allEncrypted = files.isNotEmpty() && files.all { it.info?.encrypted == true }
            // A format that can ask for a password lists everything and asks when a file is opened; the others can only explain.
            if (allEncrypted && !supportsPasswords) return Index(emptyList(), 0, false, true, null)
            return Index(raws, skipped, opened.truncated, false, null)
        } catch (e: java.util.concurrent.CancellationException) {
            return Index(emptyList(), 0, false, false, "Reading was cancelled.")
        } catch (e: ArchiveException) {
            return when (e.kind) {
                Kind.PASSWORD_REQUIRED -> if (supportsPasswords) Index(emptyList(), 0, false, false, null, needsPassword = true)
                    else Index(emptyList(), 0, false, true, null)
                Kind.WRONG_PASSWORD -> Index(emptyList(), 0, false, false, null, needsPassword = true, wrongPassword = true)
                Kind.CANCELLED -> Index(emptyList(), 0, false, false, "Reading was cancelled.")
                Kind.LIMIT -> Index(emptyList(), 0, false, false, e.message ?: "This archive is too large to open safely.")
                else -> Index(emptyList(), 0, false, false, e.message ?: "The archive could not be read.")
            }
        } catch (e: AndroidSources.TooLargeException) {
            return Index(emptyList(), 0, false, false, e.message)
        } catch (e: java.io.IOException) {
            return Index(raws, skipped, false, false, "The archive could not be read (${Redact.error(e)}).")
        } catch (e: SecurityException) {
            return Index(emptyList(), 0, false, false, "Access to this file was revoked.")
        } catch (e: Exception) {
            return Index(raws, skipped, false, false, "The archive could not be read (${e.javaClass.simpleName}).")
        }
    }

    override fun onDestroy() {
        indexCancel.set(true)
        operationCancel.set(true)
        destroyed.set(true)
        passwordDialog?.dismiss()
        val b = backend
        backend = null
        // Closing waits for a read still in flight, so it never happens on the main thread.
        if (b != null) Thread({ runCatching { b.close() } }, "uv-$workerTag-close").start()
        super.onDestroy()
    }

    private val destroyed = AtomicBoolean(false)

    private fun showIndex(result: Index) {
        body.removeAllViews()
        when {
            result.needsPassword -> {
                body.addView(ViewerUi.errorScreen(this, "This $formatName archive is password-protected.") { openWith() }, ViewGroup.LayoutParams(-1, -1))
                askPassword(wrong = result.wrongPassword, onSubmit = { chars ->
                    body.removeAllViews()
                    body.addView(ViewerUi.loadingScreen(this, "Opening…"), ViewGroup.LayoutParams(-1, -1))
                    loadIndex(chars)
                }, onCancel = { })
            }
            result.encrypted -> body.addView(
                ViewerUi.errorScreen(this, passwordUnsupportedMessage()) { openWith() },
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
        return "Format: $formatName\nFiles: $files\nFolders: $folders\nUncompressed size: ${ViewerUtils.formatSize(total)}"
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

    private fun goUpOneFolder() {
        currentPrefix = currentPrefix.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        ViewerStateStore.saveZipPath(this, uri, currentPrefix)
        refreshList()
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
        val reader = backend ?: return
        val entry = entryByPath[item.fullName]
        // A solid archive must decode everything stored before the file first. Past the archive limits that is not a preview any more.
        if (reader.serialized && entry != null && entry.skipCost >= 0 && entry.skipCost + maxOf(entry.size, 0) > ArchivePolicy.MAX_TOTAL_BYTES) {
            Toast.makeText(this, "This file is too deep inside a large archive to preview. Extract it instead.", Toast.LENGTH_LONG).show()
            return
        }
        if (!beginOperation(reader)) return
        operationCancel.set(false)
        // One reader, one job: a progress dialog with Cancel keeps a slow solid archive from looking frozen. Where reads can overlap
        // (ZIP) the quick toast is enough, as before.
        val dialog = if (reader.serialized) showPreparingDialog(item.displayName.substringAfterLast('/')) else {
            Toast.makeText(this, "Opening…", Toast.LENGTH_SHORT).show(); null
        }
        Thread({
            var output: File? = null
            try {
                val name = item.displayName.substringAfterLast('/')
                val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifBlank { "entry" }
                output = File(cacheDir, "uv_${System.currentTimeMillis()}_$safeName")
                val written = copyEntryTo(item.fullName, output)
                if (written == null) {
                    output.delete()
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
                runOnUiThread { if (!destroyed.get() && !operationCancel.get()) startActivity(open) else output.delete() }
            } catch (e: ArchiveException) {
                output?.delete()
                when (e.kind) {
                    Kind.CANCELLED -> Unit
                    Kind.PASSWORD_REQUIRED, Kind.WRONG_PASSWORD -> runOnUiThread {
                        if (supportsPasswords) askPasswordForBackend(wrong = e.kind == Kind.WRONG_PASSWORD) { previewEntry(item) }
                        else Toast.makeText(this, "This file is password-protected and can't be opened here", Toast.LENGTH_LONG).show()
                    }
                    Kind.LIMIT -> runOnUiThread { Toast.makeText(this, "This file expands beyond the preview limit. Extract it instead.", Toast.LENGTH_LONG).show() }
                    else -> runOnUiThread { Toast.makeText(this, e.message ?: "Couldn't open this file", Toast.LENGTH_LONG).show() }
                }
            } catch (_: Exception) {
                output?.delete()
                runOnUiThread { Toast.makeText(this, "Couldn't open this file", Toast.LENGTH_SHORT).show() }
            } finally {
                endOperation(reader)
                runOnUiThread { runCatching { dialog?.dismiss() } }
            }
        }, "uv-$workerTag-preview").start()
    }

    /** Claims the single reader of a serialized archive; says so, instead of queueing silently, when something else already has it. */
    private fun beginOperation(reader: ArchiveBackend): Boolean {
        if (!reader.serialized) return true
        if (operationBusy.compareAndSet(false, true)) return true
        Toast.makeText(this, "Another file is still being prepared. Wait for it, or cancel it first.", Toast.LENGTH_SHORT).show()
        return false
    }

    private fun endOperation(reader: ArchiveBackend) { if (reader.serialized) operationBusy.set(false) }

    private fun showPreparingDialog(name: String): AlertDialog {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(4))
            addView(android.widget.ProgressBar(this@ArchiveViewerActivity).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(36), dp(36)))
            addView(TextView(this@ArchiveViewerActivity).apply {
                text = "Preparing “$name”…\nFiles inside a large solid archive can take a while."
                textSize = 14f
                setTextColor(ViewerUtils.FOREGROUND)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        }
        return AlertDialog.Builder(this)
            .setView(row)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> operationCancel.set(true) }
            .show()
    }

    /** Streams the named entry into [output]. Returns bytes written, or null when the entry isn't in the archive. */
    private fun copyEntryTo(path: String, output: File): Long? {
        val reader = backend ?: throw IllegalStateException("The archive is closed")
        val entry = entryByPath[path] ?: return null
        if (entry.encrypted && !reader.hasPassword) throw ArchiveException(Kind.PASSWORD_REQUIRED, "encrypted entry")
        // The stream itself refuses to decompress past the preview limit, however the entry's headers lie.
        reader.openEntry(entry, ArchivePolicy.MAX_PREVIEW_BYTES) { operationCancel.get() || destroyed.get() }.use { input ->
            return output.outputStream().use { out -> TempFileManager.writeDocument(input, out, ArchivePolicy.MAX_PREVIEW_BYTES) }
        }
    }

    // ---- passwords ----------------------------------------------------------------------------------------

    private var passwordDialog: AlertDialog? = null

    /**
     * Asks for the archive password. The text goes straight into a char array that is handed on and wiped by whoever receives it;
     * the field is cleared, never logged, excluded from autofill and suggestions. Cancel leaves the archive as it was.
     */
    private fun askPassword(wrong: Boolean, onSubmit: (CharArray) -> Unit, onCancel: () -> Unit) {
        if (destroyed.get() || isFinishing) return
        passwordDialog?.dismiss()
        val field = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            hint = "Password"
            setSingleLine()
            setTextColor(ViewerUtils.FOREGROUND)
            setHintTextColor(ViewerUtils.SECONDARY)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            if (wrong) addView(TextView(this@ArchiveViewerActivity).apply {
                text = "That password didn't work, or the archive is damaged. Try again."
                textSize = 13f
                setTextColor(resources.getColor(R.color.uv_error, theme))
                setPadding(0, 0, 0, dp(8))
            })
            addView(field, LinearLayout.LayoutParams(-1, -2))
        }
        var submitted = false
        passwordDialog = AlertDialog.Builder(this)
            .setTitle("Password required")
            .setView(box)
            .setPositiveButton("Open") { _, _ ->
                submitted = true
                val text = field.text
                val chars = CharArray(text.length) { text[it] }
                text.clear()
                onSubmit(chars)
            }
            .setNegativeButton("Cancel") { _, _ -> field.text.clear() }
            .setOnDismissListener { field.text.clear(); if (!submitted) onCancel() }
            .show()
    }

    /** The archive is open but a file inside needs a password: give it to the reader (off the main thread), then [retry]. */
    private fun askPasswordForBackend(wrong: Boolean, retry: () -> Unit) {
        askPassword(wrong, onSubmit = { chars ->
            val reader = backend ?: return@askPassword
            Thread({
                try {
                    reader.usePassword(chars)
                    runOnUiThread { if (!destroyed.get()) retry() }
                } catch (e: ArchiveException) {
                    runOnUiThread { if (!destroyed.get()) askPasswordForBackend(wrong = true, retry = retry) }
                } finally { chars.fill('\u0000') }
            }, "uv-$workerTag-password").start()
        }, onCancel = { })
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

    private fun included(path: String, selection: Set<String>?): Boolean = ArchiveExtractor.included(path, selection)

    private class Progress(var files: Int = 0, var bytes: Long = 0, var skipped: Int = 0, var encrypted: Int = 0)

    private fun startExtraction(treeUri: Uri, selection: Set<String>?) {
        val reader = backend ?: return
        // A reader with encrypted content (7z) only finds out on the first read. Find out *before* the folder is created, so a
        // missing password is asked for up front instead of failing half-way through.
        if (supportsPasswords && !reader.hasPassword) {
            Thread({
                val needs = probeNeedsPassword(reader, selection)
                runOnUiThread {
                    if (destroyed.get()) return@runOnUiThread
                    if (needs) askPasswordForBackend(wrong = false) { startExtraction(treeUri, selection) }
                    else runExtraction(treeUri, selection)
                }
            }, "uv-$workerTag-probe").start()
            return
        }
        runExtraction(treeUri, selection)
    }

    /** True when reading the first selected file needs a password. Reads one byte at most. */
    private fun probeNeedsPassword(reader: ArchiveBackend, selection: Set<String>?): Boolean {
        if (!beginOperationQuiet(reader)) return false
        try {
            val first = reader.entries.firstOrNull { e ->
                !e.isDirectory && e.size != 0L && ArchivePolicy.safeRelativePath(e.name)?.let { included(it, selection) } == true
            } ?: return false
            reader.openEntry(first, 1L) { destroyed.get() }.use { it.read() }
            return false
        } catch (e: ArchiveException) {
            return e.kind == Kind.PASSWORD_REQUIRED
        } catch (_: Exception) {
            return false
        } finally {
            endOperation(reader)
        }
    }

    private fun beginOperationQuiet(reader: ArchiveBackend): Boolean = !reader.serialized || operationBusy.compareAndSet(false, true)

    private fun runExtraction(treeUri: Uri, selection: Set<String>?) {
        val reader = backend ?: return
        if (!beginOperation(reader)) return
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
                val archiveReader = backend ?: throw IllegalStateException("The archive is no longer open.")
                val stop = { cancel.get() || destroyed.get() }
                var lastUi = 0L
                val result = ArchiveExtractor(archiveReader, guard, DocumentSink(destination), passwordsSupported = supportsPasswords)
                    .run(selection, stop) { files, bytes, current ->
                        progress.files = files; progress.bytes = bytes
                        val now = System.currentTimeMillis()
                        if (now - lastUi > 200) {
                            lastUi = now
                            val text = "$files files · ${ViewerUtils.formatSize(bytes)}\n$current"
                            runOnUiThread { label.text = text }
                        }
                    }
                progress.files = result.files; progress.bytes = result.bytes
                progress.skipped = result.skippedUnsafe; progress.encrypted = result.skippedEncrypted
                outcome = if (result.cancelled) "Cancelled. ${progress.files} files were already extracted."
                else "Extracted ${progress.files} files (${ViewerUtils.formatSize(progress.bytes)})."
                if (progress.skipped > 0) outcome += "\nSkipped ${progress.skipped} entries with unsafe paths."
                if (progress.encrypted > 0) outcome += "\nSkipped ${progress.encrypted} password-protected files."
                if (folderName.isNotEmpty()) outcome += "\nFolder: $folderName"
            } catch (e: ArchivePolicy.LimitException) {
                outcome = "Stopped: ${e.reason}\n${progress.files} files were extracted before that."
            } catch (e: ArchiveException) {
                outcome = when (e.kind) {
                    Kind.LIMIT -> "Stopped: a file in the archive expands beyond the allowed size (possible archive bomb).\n${progress.files} files were extracted before that."
                    Kind.CANCELLED -> "Cancelled. ${progress.files} files were already extracted."
                    Kind.PASSWORD_REQUIRED, Kind.WRONG_PASSWORD -> "Stopped: a file needs a password that wasn't accepted.\n${progress.files} files were extracted before that."
                    else -> "Extraction failed: ${e.message ?: e.kind.name}\n${progress.files} files were extracted before that."
                }
            } catch (e: Exception) {
                outcome = "Extraction failed: ${Redact.error(e)}\n${progress.files} files were extracted before that."
            } finally {
                endOperation(reader)
            }
            runOnUiThread {
                runCatching { dialog.dismiss() }
                if (!isDestroyed) {
                    AlertDialog.Builder(this).setTitle("Extraction").setMessage(outcome).setPositiveButton("OK", null).show()
                }
            }
        }, "uv-$workerTag-extract").start()
    }

    /** Writes extraction output into the folder the person picked, through the Storage Access Framework. Never overwrites: names are made unique. */
    private inner class DocumentSink(private val root: DocumentFile) : ArchiveExtractor.Sink {
        private val folders = HashMap<String, DocumentFile>().apply { put("", root) }

        private fun folderFor(parts: List<String>): DocumentFile {
            var key = ""
            var current = root
            for (part in parts) {
                key = if (key.isEmpty()) part else "$key/$part"
                current = folders.getOrPut(key) {
                    current.findFile(part)?.takeIf { it.isDirectory }
                        ?: current.createDirectory(part)
                        ?: throw IllegalStateException("Couldn't create the folder \"$part\".")
                }
            }
            return current
        }

        override fun directory(parts: List<String>) { folderFor(parts) }

        override fun createFile(parent: List<String>, wantedName: String): ArchiveExtractor.Target {
            val dir = folderFor(parent)
            val name = ShareNaming.uniqueName(wantedName) { dir.findFile(it) != null }
            val file = dir.createFile(FileTypeDetector.mimeForName(name), name) ?: throw IllegalStateException("Couldn't create \"$name\".")
            val out = contentResolver.openOutputStream(file.uri) ?: throw IllegalStateException("Couldn't write \"$name\".")
            return object : ArchiveExtractor.Target {
                override val name = name
                override val stream = out
                override fun discard() { runCatching { file.delete() } }
            }
        }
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
                    this@ArchiveViewerActivity,
                    if (isSelected) R.drawable.ic_keep else iconFor(item),
                    if (item.isDirectory || isSelected) ViewerUtils.FOREGROUND else ViewerUtils.SECONDARY
                )
            )
            row.setBackgroundColor(if (isSelected) UvPalette.from(this@ArchiveViewerActivity).pillFill else 0)
            holder.name.text = item.displayName
            holder.meta.text = when {
                item.isDirectory -> if (item.size > 0) "Folder · ${item.size} items" else "Folder"
                item.size >= 0 -> "${ViewerUtils.kindLabel(item.displayName)} · ${ViewerUtils.formatSize(item.size)}"
                else -> ViewerUtils.kindLabel(item.displayName)
            }
            return row
        }

        private fun buildRow(): View {
            val ctx = this@ArchiveViewerActivity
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
