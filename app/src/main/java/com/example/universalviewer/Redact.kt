package com.example.universalviewer

import java.security.MessageDigest

/**
 * Log / diagnostics redaction. A content URI or a file name can contain a person's name, a folder structure or an e-mail address,
 * and logcat is readable by other tools on a developer's machine, so none of that is ever written out verbatim.
 *
 * What remains is enough to debug routing: the scheme, the provider authority, the file extension and a short stable fingerprint
 * (the same URI always gets the same fingerprint, so two log lines can be correlated without revealing the path).
 */
object Redact {

    private val URI_PARTS = Regex("^([A-Za-z][A-Za-z0-9+.-]*):(?://([^/?#]*))?(.*)$", RegexOption.DOT_MATCHES_ALL)

    /** `content://com.android.providers.media.documents/…#3fa91c2e`; never the path, the query or the fragment. */
    fun uriString(raw: String?): String {
        if (raw.isNullOrEmpty()) return "<none>"
        val parts = URI_PARTS.matchEntire(raw) ?: return "<unparsable>#${fingerprint(raw)}"
        val scheme = parts.groupValues[1].lowercase()
        // user:password@ in the authority would be a credential; keep only the host (or provider authority).
        val authority = parts.groupValues[2].substringAfterLast('@')
        val rest = parts.groupValues[3]
        val head = if (authority.isEmpty()) "$scheme:" else "$scheme://$authority"
        return if (rest.isEmpty()) head else "$head/…#${fingerprint(raw)}"
    }

    fun uri(uri: android.net.Uri?): String = uriString(uri?.toString())

    private val URI_IN_TEXT = Regex("""[A-Za-z][A-Za-z0-9+.-]*://\S+""")
    private val PATH_IN_TEXT = Regex("""(?<![\w:/])(/[A-Za-z0-9._@+~%-]+){2,}/?""")

    /** Scrubs free text (exception messages) of URIs and absolute paths before it is logged or copied. */
    fun text(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return raw
            .replace(URI_IN_TEXT) { uriString(it.value) }
            .replace(PATH_IN_TEXT, "/…")
    }

    /** `FileNotFoundException: /…: open failed` : the exception class and a scrubbed message, never a stack trace or a path. */
    fun error(error: Throwable): String {
        val message = text(error.message).take(200)
        return if (message.isEmpty()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $message"
    }

    /** `•••.pdf`: the extension helps to see what failed, the rest of the name is private. */
    fun name(name: String?): String {
        if (name.isNullOrBlank()) return "<none>"
        // Only a real ".ext" suffix; extensionOf() also maps extension-less names such as "README" to a type.
        val clean = name.substringAfterLast('/').substringAfterLast('\\')
        val ext = if ('.' in clean) clean.substringAfterLast('.').lowercase() else ""
        return if (ext.isBlank() || ext.length > 12) "•••" else "•••.$ext"
    }

    /** First [bytes] bytes of SHA-256 as hex. Four by default: a correlation tag for logs, not an identifier. */
    fun fingerprint(value: String, bytes: Int = 4): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(bytes.coerceIn(1, digest.size)).joinToString("") { "%02x".format(it) }
    }
}
