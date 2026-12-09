package com.example.universalviewer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Shared PDF helpers for both PDF viewers: the contents (outline) panel, go-to-page and printing.
 *
 * The outline comes from [PdfOutlineReader], which reads the file structure directly. When it cannot
 * (encrypted or damaged files) the panel says so plainly; it never invents entries.
 */
object PdfContents {

    /** Blocking: call from a background thread. [localCopy], when the viewer already has the file in cache, is used as is. */
    fun load(context: Context, uri: Uri, localCopy: File? = null): PdfOutlineResult {
        if (localCopy != null && localCopy.exists()) {
            return try {
                RandomAccessFile(localCopy, "r").use { raf -> PdfOutlineReader.read(ChannelPdfSource(raf.channel)) }
            } catch (e: Exception) {
                PdfOutlineResult.Unavailable("The file could not be read (${e.javaClass.simpleName})")
            }
        }
        // Seekable descriptor first: no copy needed.
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { stream ->
                    val channel = stream.channel
                    channel.position(0) // throws on pipes; falls through to the copy below
                    return PdfOutlineReader.read(ChannelPdfSource(channel))
                }
            }
        } catch (_: Exception) {
            // not seekable: copy below
        }
        var copy: File? = null
        return try {
            val target = File(context.cacheDir, "uv_outline_${System.nanoTime()}.pdf")
            copy = target
            val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> TempFileManager.writeDocument(input, output, ArchivePolicy.MAX_PREVIEW_BYTES + 1) }
            } ?: return PdfOutlineResult.Unavailable("The file could not be opened")
            if (copied > ArchivePolicy.MAX_PREVIEW_BYTES) {
                PdfOutlineResult.Unavailable("The file is too large to read the contents from this source")
            } else {
                RandomAccessFile(target, "r").use { raf -> PdfOutlineReader.read(ChannelPdfSource(raf.channel)) }
            }
        } catch (e: Exception) {
            PdfOutlineResult.Unavailable("The file could not be read (${e.javaClass.simpleName})")
        } finally {
            runCatching { copy?.delete() }
        }
    }

    /** Document information and outline in one dialog. Tapping an entry calls [onGoToPage] with a 0-based page. */
    fun show(activity: Activity, result: PdfOutlineResult, onGoToPage: (Int) -> Unit) {
        val density = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * density).toInt()

        val infoLines: List<String>
        val entries: List<PdfOutlineEntry>
        val emptyMessage: String?
        when (result) {
            is PdfOutlineResult.Ready -> {
                val info = result.info
                infoLines = listOfNotNull(
                    info.title?.takeIf { it.isNotBlank() }?.let { "Title: $it" },
                    info.author?.takeIf { it.isNotBlank() }?.let { "Author: $it" },
                    info.version?.let { "PDF version: $it" },
                    if (info.pageCount > 0) "Pages: ${info.pageCount}" else null
                )
                entries = result.entries
                emptyMessage = if (entries.isEmpty()) "This PDF has no table of contents." else null
            }
            is PdfOutlineResult.Unavailable -> {
                infoLines = emptyList()
                entries = emptyList()
                emptyMessage = "Contents aren't available for this file: ${result.reason}."
            }
        }

        val list = ListView(activity).apply {
            divider = null
            dividerHeight = 0
        }
        val header = TextView(activity).apply {
            setTextColor(ViewerUtils.SECONDARY)
            textSize = 13f
            setLineSpacing(0f, 1.2f)
            setTextIsSelectable(true)
            text = (infoLines + listOfNotNull(emptyMessage)).joinToString("\n")
            setPadding(px(24), px(4), px(24), px(12))
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
        lateinit var dialog: AlertDialog
        list.addHeaderView(header, null, false)
        list.adapter = object : BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(position: Int) = entries[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val entry = entries[position]
                val row = (convertView as? TextView) ?: TextView(activity).apply {
                    textSize = 15f
                    setPadding(px(24), px(11), px(24), px(11))
                }
                val indent = px(minOf(entry.depth, 6) * 16)
                row.setPadding(px(24) + indent, px(11), px(24), px(11))
                val page = if (entry.pageIndex >= 0) "   ·  p. ${entry.pageIndex + 1}" else ""
                row.text = entry.title.ifBlank { "(untitled)" } + page
                row.setTextColor(if (entry.pageIndex >= 0) ViewerUtils.FOREGROUND else ViewerUtils.TERTIARY)
                return row
            }
        }
        list.setOnItemClickListener { _, _, position, _ ->
            val index = position - list.headerViewsCount
            val entry = entries.getOrNull(index) ?: return@setOnItemClickListener
            if (entry.pageIndex >= 0) {
                dialog.dismiss()
                onGoToPage(entry.pageIndex)
            } else {
                Toast.makeText(activity, "This entry has no page the viewer can resolve", Toast.LENGTH_SHORT).show()
            }
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("Contents")
            .setView(list)
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    /** Small "Go to page" prompt. [total] may be 0 when unknown. */
    fun askPage(activity: Activity, current: Int, total: Int, onGoToPage: (Int) -> Unit) {
        val input = EditText(activity).apply {
            hint = if (total > 0) "Page (1–$total)" else "Page number"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText((current + 1).toString())
            selectAll()
            setTextColor(ViewerUtils.FOREGROUND)
            setHintTextColor(ViewerUtils.TERTIARY)
        }
        val frame = FrameLayout(activity).apply {
            val side = (24 * resources.displayMetrics.density).toInt()
            setPadding(side, (8 * resources.displayMetrics.density).toInt(), side, 0)
            addView(input, ViewGroup.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(activity)
            .setTitle("Go to page")
            .setView(frame)
            .setPositiveButton("Go") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull() ?: return@setPositiveButton
                val page = if (total > 0) n.coerceIn(1, total) else n.coerceAtLeast(1)
                onGoToPage(page - 1)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Hands the original PDF bytes to the system print framework (it prints PDFs directly). */
    fun print(activity: Activity, uri: Uri, name: String) {
        val manager = activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager
        if (manager == null) {
            Toast.makeText(activity, "Printing isn't available on this device", Toast.LENGTH_SHORT).show()
            return
        }
        val resolver = activity.applicationContext.contentResolver
        val adapter = object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?,
                newAttributes: PrintAttributes?,
                cancellationSignal: CancellationSignal?,
                callback: LayoutResultCallback,
                extras: Bundle?
            ) {
                if (cancellationSignal?.isCanceled == true) { callback.onLayoutCancelled(); return }
                val info = PrintDocumentInfo.Builder(if (name.endsWith(".pdf", true)) name else "$name.pdf")
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                    .build()
                callback.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out PageRange>?,
                destination: ParcelFileDescriptor,
                cancellationSignal: CancellationSignal?,
                callback: WriteResultCallback
            ) {
                Thread({
                    try {
                        resolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(destination.fileDescriptor).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    if (cancellationSignal?.isCanceled == true) { callback.onWriteCancelled(); return@Thread }
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    output.write(buffer, 0, n)
                                }
                            }
                        } ?: throw IllegalStateException("The file could not be opened")
                        callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                    } catch (e: Exception) {
                        callback.onWriteFailed(e.message)
                    }
                }, "uv-pdf-print").start()
            }
        }
        manager.print(name, adapter, null)
    }
}
