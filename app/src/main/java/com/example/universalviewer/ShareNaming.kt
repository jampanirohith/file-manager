package com.example.universalviewer

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Filename and URL helpers for shared text (plan sections 3.2, 4). Android-free. */
object ShareNaming {

    private val illegal = Regex("[\\u0000-\\u001F<>:\"/\\\\|?*]")

    /** Safe single file name: no separators or control characters, no leading/trailing dots. */
    fun sanitizeFileName(name: String, maxLength: Int = 120): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(illegal, "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
        val capped = if (base.length > maxLength) {
            val ext = base.substringAfterLast('.', "").takeIf { it.length in 1..10 }
            if (ext != null) base.take(maxLength - ext.length - 1).trimEnd() + "." + ext else base.take(maxLength)
        } else base
        return capped.ifBlank { "file" }
    }

    /** `name`, then `name (1)`, `name (2)` ... until [exists] is false. Never returns an existing name. */
    fun uniqueName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (n in 1..9999) {
            val candidate = "$base ($n)$ext"
            if (!exists(candidate)) return candidate
        }
        return "${System.currentTimeMillis()}_$name"
    }

    private val urlRegex = Regex("""https?://[^\s<>"'`]+""", RegexOption.IGNORE_CASE)

    fun extractUrls(text: String, limit: Int = 50): List<String> =
        urlRegex.findAll(text).map { trimUrl(it.value) }.filter { it.length > 8 }.distinct().take(limit).toList()

    private fun trimUrl(raw: String): String {
        var url = raw.trimEnd('.', ',', ';', ':', '!', '?')
        // Drop an unbalanced closing bracket that belongs to the surrounding prose.
        while (url.endsWith(")") && url.count { it == ')' } > url.count { it == '(' }) url = url.dropLast(1)
        while (url.endsWith("]") && url.count { it == ']' } > url.count { it == '[' }) url = url.dropLast(1)
        return url
    }

    fun isSingleUrl(text: String): Boolean {
        val t = text.trim()
        if (t.contains(Regex("\\s"))) return false
        return extractUrls(t).singleOrNull() == t
    }

    fun hostOf(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfter('@').substringBefore(':').removePrefix("www.")

    fun timestamp(nowMillis: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply { timeZone = zone }.format(Date(nowMillis))

    /**
     * Name for a temporary share file, e.g. `Trip notes.txt`, `shared-link-example.com-20261024-153000.txt`
     * or `shared-text-20261024-153000.txt`. [subject] is EXTRA_SUBJECT / EXTRA_TITLE when the sender gave one.
     */
    fun sharedTextFileName(subject: String?, text: String, nowMillis: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val title = subject?.trim().orEmpty()
        if (title.isNotEmpty() && !title.startsWith("http", ignoreCase = true)) {
            val safe = sanitizeFileName(title, 60).trimEnd('.')
            if (safe != "file") return "$safe.txt"
        }
        val stamp = timestamp(nowMillis, zone)
        if (isSingleUrl(text)) {
            val host = sanitizeFileName(hostOf(text.trim()), 40)
            return if (host == "file") "shared-link-$stamp.txt" else "shared-link-$host-$stamp.txt"
        }
        return "shared-text-$stamp.txt"
    }
}

/**
 * Bookkeeping for the temporary files this app created from shared text.
 * One record per line: `createdAtMillis<TAB>uri`. Only listed URIs are ever auto-deleted, so a file
 * the user saved on purpose, or kept via "Keep permanently", can never be removed by cleanup.
 */
object TempShareRecords {
    const val DEFAULT_RETENTION_DAYS = 7
    private const val DAY_MS = 24L * 60 * 60 * 1000

    data class Record(val createdAt: Long, val uri: String)

    fun encode(record: Record): String = "${record.createdAt}\t${record.uri.replace('\n', ' ').replace('\t', ' ')}"

    fun decode(line: String): Record? {
        val tab = line.indexOf('\t')
        if (tab <= 0) return null
        val created = line.substring(0, tab).toLongOrNull() ?: return null
        val uri = line.substring(tab + 1)
        return if (uri.isBlank()) null else Record(created, uri)
    }

    fun isExpired(record: Record, nowMillis: Long, retentionDays: Int = DEFAULT_RETENTION_DAYS): Boolean =
        nowMillis - record.createdAt >= retentionDays.coerceAtLeast(1) * DAY_MS

    fun expired(lines: Collection<String>, nowMillis: Long, retentionDays: Int = DEFAULT_RETENTION_DAYS): List<Record> =
        lines.mapNotNull { decode(it) }.filter { isExpired(it, nowMillis, retentionDays) }

    /** A record whose file still could not be removed is retried at every start for this long after it expired, then dropped. */
    const val GIVE_UP_DAYS_AFTER_EXPIRY = 30

    /**
     * The record lines to keep once cleanup has tried to remove the expired files. [removed] holds the URIs that are gone (deleted,
     * or already missing). A record whose deletion failed stays, so the next start tries again, instead of being forgotten while
     * its file lingers in Downloads; after [GIVE_UP_DAYS_AFTER_EXPIRY] it is dropped so a file that can never be removed does not
     * keep a record forever. Lines that cannot be read are dropped.
     */
    fun survivors(lines: Collection<String>, removed: Set<String>, nowMillis: Long, retentionDays: Int = DEFAULT_RETENTION_DAYS): Set<String> {
        val giveUpAfterMs = (retentionDays.coerceAtLeast(1) + GIVE_UP_DAYS_AFTER_EXPIRY) * DAY_MS
        return lines.filterTo(LinkedHashSet()) { line ->
            val record = decode(line) ?: return@filterTo false
            when {
                !isExpired(record, nowMillis, retentionDays) -> true
                record.uri in removed -> false
                else -> nowMillis - record.createdAt < giveUpAfterMs
            }
        }
    }
}
