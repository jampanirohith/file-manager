package com.personalserver.app

import java.io.File
import java.util.Locale

/**
 * The parts of the 3D viewer that need no Android: which files it opens, which companion files the page may ask for, what the page reports.
 * Unit tested; ModelViewerActivity only wires these to the WebView.
 */
object Model3dLogic {

    /** Extensions the page can parse (see tools/viewer3d/main.js). */
    val EXTENSIONS = setOf("glb", "gltf", "obj", "stl", "ply", "dae", "3mf", "fbx")

    /** A model bigger than this is not opened: the page holds the whole file in memory next to the 3D scene. */
    const val MAX_BYTES = 120L * 1024 * 1024

    /** The largest companion file (a texture, a .bin) served to the page. */
    const val MAX_COMPANION_BYTES = 64L * 1024 * 1024

    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

    /** A 1x1 transparent PNG: what a missing texture is answered with, so a model still shows (without that texture) instead of failing. */
    val TRANSPARENT_PNG: ByteArray = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==")

    /**
     * The format to parse as: the file name's extension when it is one the page knows, otherwise the start of the file ("glTF" is a GLB;
     * a "{" is a glTF in JSON). Null when this is not something the page can open.
     */
    fun formatOf(fileName: String, head: ByteArray?): String? {
        val ext = FileClassifier.extensionOf(fileName)
        if (ext in EXTENSIONS) return ext
        if (head == null || head.size < 4) return null
        if (head[0] == 'g'.code.toByte() && head[1] == 'l'.code.toByte() && head[2] == 'T'.code.toByte() && head[3] == 'F'.code.toByte()) return "glb"
        val first = head.firstOrNull { it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() && it != '\t'.code.toByte() }
        if (first == '{'.code.toByte() && String(head, Charsets.ISO_8859_1).contains("\"asset\"")) return "gltf"
        return null
    }

    fun isImageName(path: String) = path.substringAfterLast('.', "").lowercase(Locale.ROOT) in IMAGE_EXTENSIONS

    /**
     * The companion file [requested] (the part of the page's address after "res/", still percent-encoded) inside [base], or null when it must
     * not be served: an absolute path, a ".." that climbs out of the folder, a backslash, a hidden-folder trick, or a link that leads outside.
     * Sub-folders of the model's folder are fine (textures/wood.jpg).
     */
    fun companionFile(base: File, requested: String): File? {
        val decoded = try { java.net.URLDecoder.decode(requested.replace("+", "%2B"), "UTF-8") } catch (e: Exception) { return null }
        if (decoded.isEmpty() || decoded.length > 400 || decoded.startsWith("/") || decoded.contains('\\') || decoded.contains('\u0000')) return null
        val parts = decoded.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        val root = try { base.canonicalFile } catch (e: Exception) { return null }
        val file = try { File(root, decoded).canonicalFile } catch (e: Exception) { return null }
        if (!file.path.startsWith(root.path + File.separator)) return null
        return file.takeIf { it.isFile && it.length() <= MAX_COMPANION_BYTES }
    }

    /** One console line of the page: "FM3D|kind|{json}". Null for any other console output. */
    class Line(val kind: String, val payload: String)

    fun parseLine(message: String?): Line? {
        if (message == null || !message.startsWith("FM3D|")) return null
        val rest = message.removePrefix("FM3D|")
        val bar = rest.indexOf('|')
        if (bar <= 0) return null
        return Line(rest.substring(0, bar), rest.substring(bar + 1))
    }

    /** What the page reported when the model was on screen. */
    class Facts(
        val bytes: Long, val format: String, val triangles: Long, val vertices: Long, val points: Long, val meshes: Int,
        val materials: Int, val textures: Int, val animations: Int, val size: DoubleArray?, val zUp: Boolean
    )

    private fun number(payload: String, key: String): Double? =
        Regex("\"" + Regex.escape(key) + "\":(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?)").find(payload)?.groupValues?.get(1)?.toDoubleOrNull()

    fun parseFacts(payload: String): Facts? {
        if (number(payload, "meshes") == null) return null
        val size = Regex("\"size\":\\[([^\\]]*)]").find(payload)?.groupValues?.get(1)?.split(',')?.mapNotNull { it.trim().toDoubleOrNull() }?.takeIf { it.size == 3 }?.toDoubleArray()
        return Facts(
            bytes = number(payload, "bytes")?.toLong() ?: 0, format = Regex("\"ext\":\"([^\"]*)\"").find(payload)?.groupValues?.get(1).orEmpty(),
            triangles = number(payload, "triangles")?.toLong() ?: 0, vertices = number(payload, "vertices")?.toLong() ?: 0, points = number(payload, "points")?.toLong() ?: 0,
            meshes = number(payload, "meshes")?.toInt() ?: 0, materials = number(payload, "materials")?.toInt() ?: 0, textures = number(payload, "textures")?.toInt() ?: 0,
            animations = number(payload, "animations")?.toInt() ?: 0, size = size, zUp = payload.contains("\"zUp\":true")
        )
    }

    /** The message of a failure line, or null. */
    fun errorOf(payload: String): Pair<String, String>? {
        val code = Regex("\"code\":\"([^\"]*)\"").find(payload)?.groupValues?.get(1) ?: return null
        val message = Regex("\"message\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(payload)?.groupValues?.get(1)?.replace("\\\"", "\"")?.replace("\\n", " ").orEmpty()
        return code to message
    }

    fun count(n: Long): String = String.format(Locale.US, "%,d", n)

    /** Plain lines for the Info dialog. */
    fun describe(f: Facts, missing: Collection<String>, hasFolderAccess: Boolean): String = buildString {
        append("3D model (").append(f.format.uppercase(Locale.ROOT)).append(")\n")
        if (f.triangles > 0) append("Triangles: ").append(count(f.triangles)).append('\n')
        if (f.vertices > 0) append("Vertices: ").append(count(f.vertices)).append('\n')
        if (f.points > 0) append("Points: ").append(count(f.points)).append('\n')
        if (f.meshes > 1) append("Parts: ").append(f.meshes).append('\n')
        if (f.materials > 0) append("Materials: ").append(f.materials).append('\n')
        if (f.textures > 0) append("Textures: ").append(f.textures).append('\n')
        if (f.animations > 0) append("Animations: ").append(f.animations).append('\n')
        f.size?.let { s -> append("Size: ").append(units(s[0])).append(" x ").append(units(s[1])).append(" x ").append(units(s[2])).append(" (model units)\n") }
        if (missing.isNotEmpty()) {
            append("\nNot found next to the model: ").append(missing.take(5).joinToString(", ")).append(if (missing.size > 5) " and ${missing.size - 5} more" else "")
            if (!hasFolderAccess) append("\nAllow \"All files access\" in Settings so textures and data files next to a model can be loaded.")
        }
    }.trimEnd()

    private fun units(v: Double): String = when {
        v >= 1000 -> String.format(Locale.US, "%,.0f", v)
        v >= 10 -> String.format(Locale.US, "%.1f", v)
        else -> String.format(Locale.US, "%.2f", v)
    }
}
