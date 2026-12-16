package com.example.universalviewer.office

import com.example.universalviewer.Redact
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.xml.XmlParseException
import com.example.universalviewer.zip.ZipEncryptedException
import com.example.universalviewer.zip.ZipFormatException
import com.example.universalviewer.zip.ZipLimitException

/**
 * Why a document could not be shown with its layout. The category decides what the screen offers (retry only helps for
 * transient I/O; a text view only when text can actually be extracted) and which plain-language sentence the person reads.
 * Stack traces never reach the screen: [technical] is the exception class plus a message scrubbed of paths and URIs.
 */
class OfficeFailure(val kind: Kind, val technical: String) {

    enum class Kind(val retryable: Boolean) {
        /** Not a ZIP/OpenDocument package at all (wrong extension, a download that is really a web page). */
        NOT_A_PACKAGE(false),
        /** A genuine older binary Office file (.doc / .xls / .ppt): valid, but a different format family from the one this renderer reads. */
        LEGACY(false),
        ENCRYPTED(false),
        /** A package or XML part is truncated or corrupt. */
        DAMAGED(false),
        UNSUPPORTED(false),
        EMPTY(false),
        /** Over a resource limit (part size, memory, nesting). */
        TOO_LARGE(false),
        /** The provider refused or the file is gone. */
        ACCESS(false),
        /** Transient read problem (cloud file, slow provider). */
        IO(true),
        /** The renderer hit something it cannot handle: a defect on our side, not the file's fault. */
        RENDERER(false),
        /** The WebView could not display the generated page, or its process died. */
        WEBVIEW(true)
    }

    fun message(): String = when (kind) {
        Kind.NOT_A_PACKAGE -> "This file isn't a Word, Excel, PowerPoint or OpenDocument package. The download may be incomplete, or it may have been saved with the wrong file type."
        Kind.LEGACY -> "This is an older Office file (.doc, .xls or .ppt). It can't be shown with its layout here. Open it with an app that supports the older format."
        Kind.ENCRYPTED -> "This document is password-protected, so it can't be shown here. Open it with an app that supports passwords."
        Kind.DAMAGED -> "The file looks damaged or incomplete, so it can't be shown with its layout."
        Kind.UNSUPPORTED -> "This format can't be shown with its layout here."
        Kind.EMPTY -> "This file contains no content."
        Kind.TOO_LARGE -> "This document is too large to show with its full layout on this device."
        Kind.ACCESS -> "File Viewer can no longer read this file. Open it again from the app that shared it."
        Kind.IO -> "The file couldn't be read. This can happen with cloud files or an unstable connection."
        Kind.RENDERER -> "This document uses something the layout renderer can't handle yet."
        Kind.WEBVIEW -> "The page couldn't be displayed."
    }

    companion object {
        private val MODERN_OFFICE = setOf(
            "docx", "docm", "dotx", "dotm", "xlsx", "xlsm", "xltx", "xltm", "pptx", "pptm", "ppsx", "ppsm", "potx", "potm"
        )

        /**
         * A file that is not a ZIP can still be a valid Office document, and which kind decides what the person should be told.
         * Password-protected modern files (.docx, .xlsx, .pptx) are stored as an old-style OLE2 container, exactly like the
         * genuine old binary formats. So the *extension* separates them: a modern extension on an OLE2 container is an encrypted
         * document; any other extension is an older-format file. Only the first bytes are examined.
         */
        fun refineForHead(f: OfficeFailure, head: ByteArray?, extension: String): OfficeFailure {
            if (f.kind != Kind.NOT_A_PACKAGE || head == null) return f
            // Nothing in it at all: an empty download, not a mystery format.
            if (head.isEmpty()) return OfficeFailure(Kind.EMPTY, f.technical + " (0 bytes)")
            // It begins like a ZIP but its directory is missing: a transfer that stopped part-way, i.e. damaged, not "another format".
            if (com.example.universalviewer.io.ZipSniffer.looksLikeZip(head)) return OfficeFailure(Kind.DAMAGED, f.technical + " (truncated ZIP)")
            if (!com.example.universalviewer.io.ZipSniffer.looksLikeOle2(head)) return f
            val kind = if (extension.lowercase() in MODERN_OFFICE) Kind.ENCRYPTED else Kind.LEGACY
            return OfficeFailure(kind, f.technical + " (OLE2 container)")
        }

        /** An OpenDocument package whose manifest declares encrypted content: the ZIP itself is readable, the XML inside is not. */
        fun isOdfEncrypted(manifestXml: String?): Boolean =
            manifestXml != null && manifestXml.contains("encryption-data")

        fun classify(t: Throwable): OfficeFailure {
            val kind = when (t) {
                is ZipEncryptedException -> Kind.ENCRYPTED
                is ZipFormatException -> if (t.message.orEmpty().startsWith("Not a ZIP")) Kind.NOT_A_PACKAGE else Kind.DAMAGED
                is XmlParseException -> Kind.DAMAGED
                is java.io.EOFException -> Kind.DAMAGED
                is ZipLimitException, is AndroidSources.TooLargeException, is OfficeEngine.TooLarge,
                is OutOfMemoryError, is StackOverflowError -> Kind.TOO_LARGE
                is OfficeEngine.UnsupportedFormat -> Kind.UNSUPPORTED
                is OfficeEngine.EmptyDocument -> Kind.EMPTY
                is SecurityException, is java.io.FileNotFoundException -> Kind.ACCESS
                is java.io.IOException -> Kind.IO
                else -> Kind.RENDERER
            }
            return OfficeFailure(kind, Redact.error(t))
        }
    }
}
