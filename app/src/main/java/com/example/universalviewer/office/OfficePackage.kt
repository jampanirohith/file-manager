package com.example.universalviewer.office

/** Read access to the parts of an OOXML / ODF zip package. Implemented over the app's ZipArchive on Android and java.util.zip in tests. */
interface OfficePackage {
    fun has(name: String): Boolean
    /** Part bytes, or null when missing / larger than [maxBytes]. */
    fun bytes(name: String, maxBytes: Long = MAX_PART): ByteArray?
    fun names(): Collection<String>

    companion object { const val MAX_PART = 48L * 1024 * 1024 }
}

/** Turns image bytes into an `src` value (normally a data: URI), or null when the format cannot be shown. */
fun interface ImageEncoder {
    fun encode(partName: String, bytes: ByteArray): String?
}

/** Colours the page chrome around the document (the document's own page stays as authored). */
class OfficeTheme(
    val dark: Boolean,
    val backdrop: String,     // behind the pages
    val text: String,         // text on the backdrop
    val muted: String,
    val accent: String,
    val hairline: String
) {
    companion object {
        val DARK = OfficeTheme(true, "#0B0B0B", "#EDEDED", "#A8A8A8", "#BB86FC", "#242424")
        val LIGHT = OfficeTheme(false, "#E4E4E4", "#111111", "#5C5C5C", "#7B3FCC", "#CFCFCF")
    }
}

/** How a unit (page, slide, sheet) is laid out. Cycled by the dock's layout button. */
enum class OfficeLayout(val label: String) {
    /** Documents: the page as authored, scaled to the screen width. Slides: all slides in a column. Sheets: real column widths. */
    PAGE("Page layout"),
    /** Documents: text re-wrapped to the screen. Slides: one slide at a time. Sheets: all columns fit to the width. */
    ALT("Reading layout");
}

enum class OfficeKind { DOCUMENT, SLIDES, SHEETS }

/** A relationship target, resolved against the part that owns the .rels file. */
object Rels {
    fun partDir(part: String): String = part.substringBeforeLast('/', "")
    fun relsName(part: String): String {
        val dir = partDir(part); val file = part.substringAfterLast('/')
        return (if (dir.isEmpty()) "" else "$dir/") + "_rels/$file.rels"
    }

    /** id -> (type, target path inside the package or the external URL). */
    class Rel(val type: String, val target: String, val external: Boolean)

    fun read(pkg: OfficePackage, part: String): Map<String, Rel> {
        val bytes = pkg.bytes(relsName(part), 4L * 1024 * 1024) ?: return emptyMap()
        val root = try { XNode.parse(bytes) } catch (_: Exception) { return emptyMap() }
        val dir = partDir(part)
        val out = LinkedHashMap<String, Rel>()
        for (r in root.childs("Relationship")) {
            val id = r.a("Id") ?: continue
            val target = r.a("Target") ?: continue
            val ext = r.a("TargetMode").equals("External", true)
            out[id] = Rel(r.a("Type") ?: "", if (ext) target else resolve(dir, target), ext)
        }
        return out
    }

    fun resolve(dir: String, target: String): String {
        if (target.startsWith("/")) return target.removePrefix("/")
        val parts = ArrayList<String>()
        if (dir.isNotEmpty()) parts.addAll(dir.split('/'))
        for (seg in target.split('/')) when (seg) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            else -> parts.add(seg)
        }
        return parts.joinToString("/")
    }
}
