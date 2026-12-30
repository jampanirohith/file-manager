package com.personalserver.app.storage

import java.util.Locale

/** Small, pure helpers shared by the browser screens. */
object PathUtil {

    /** "1.4 MB" style size, 1024-based, one decimal for MB and above. */
    fun formatSize(bytes: Long): String {
        if (bytes < 0) return ""
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes.toDouble() / 1024
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return if (i == 0) String.format(Locale.ROOT, "%.0f %s", v, units[i]) else String.format(Locale.ROOT, "%.1f %s", v, units[i])
    }

    /** Capacity as phone settings show it: decimal units, one decimal below 100 ("38.8 GB"), none from 100 up ("223 GB"). */
    fun formatCapacity(bytes: Long): String {
        if (bytes < 0) return "—"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = bytes.toDouble()
        var i = 0
        while (v >= 1000 && i < units.lastIndex) { v /= 1000; i++ }
        return if (i == 0 || v >= 100) String.format(Locale.ROOT, "%.0f %s", v, units[i]) else String.format(Locale.ROOT, "%.1f %s", v, units[i])
    }

    /** Splits "report.final.pdf" into ("report.final", "pdf"); ".bashrc" and "README" have no extension. */
    fun splitName(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0 || dot == name.length - 1) name to "" else name.substring(0, dot) to name.substring(dot + 1)
    }

    /** Returns an error text for a name the user typed, or null when it is fine. */
    fun nameProblem(name: String, existing: Collection<String>, current: String? = null): String? {
        val t = name
        if (t.isBlank()) return "Enter a name"
        if (t == "." || t == "..") return "That name can't be used"
        if (t.any { it == '/' || it == '\u0000' }) return "A name can't contain /"
        if (t.any { it.isISOControl() }) return "That name can't be used"
        if (t.toByteArray(Charsets.UTF_8).size > 255) return "That name is too long"
        if (existing.any { it.equals(t, ignoreCase = true) && !it.equals(current, ignoreCase = false) }) return "That name is already used"
        return null
    }

    private val formatters = java.util.concurrent.ConcurrentHashMap<String, java.time.format.DateTimeFormatter>()
    @Volatile private var todayMemo: Triple<Long, java.time.ZoneId, java.time.LocalDate>? = null

    /**
     * "16 December" for this year, "16 Dec 2024" for an earlier one; "" when the time is unknown. A list of twenty thousand rows asks for
     * this twenty thousand times, so the formatters (building one parses its pattern) and today's date are kept instead of made each time.
     */
    fun formatDate(millis: Long, nowMillis: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String {
        if (millis <= 0) return ""
        val date = java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        val memo = todayMemo
        val today = if (memo != null && memo.first == nowMillis && memo.second == zone) memo.third
        else java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().also { todayMemo = Triple(nowMillis, zone, it) }
        val pattern = if (date.year == today.year) "d MMMM" else "d MMM yyyy"
        return formatters.getOrPut(pattern + "|" + locale.toLanguageTag()) { java.time.format.DateTimeFormatter.ofPattern(pattern, locale) }.format(date)
    }

    /** "3 items" / "1 item" / "Empty" for a folder, or "" when unknown. */
    fun itemCount(n: Int): String = when {
        n < 0 -> ""
        n == 0 -> "0 items"
        n == 1 -> "1 item"
        else -> "$n items"
    }

    /** The second line of a list row: "3 items | 16 December" for a folder, "2.8 MB | 15 December" for a file. Empty parts are left out. */
    fun subtitle(item: StorageItem, childCount: Int, nowMillis: Long): String {
        val first = if (item.isDirectory) itemCount(childCount) else formatSize(item.size)
        return listOf(first, formatDate(item.modifiedAt, nowMillis)).filter { it.isNotEmpty() }.joinToString(" | ")
    }

    /** How many items and how large, for "3 selected · 12.4 MB". */
    fun summary(items: List<StorageItem>): String {
        val files = items.count { !it.isDirectory }
        val folders = items.size - files
        val size = items.filter { !it.isDirectory && it.size >= 0 }.sumOf { it.size }
        val parts = ArrayList<String>()
        if (folders > 0) parts += if (folders == 1) "1 folder" else "$folders folders"
        if (files > 0) parts += if (files == 1) "1 file" else "$files files"
        if (size > 0) parts += formatSize(size)
        return parts.joinToString(" · ")
    }
}
