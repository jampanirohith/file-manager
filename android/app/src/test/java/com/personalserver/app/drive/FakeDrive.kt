package com.personalserver.app.drive

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** A small in-process imitation of the parts of Google Drive v3 the client uses, with switches to make it misbehave like the real one does. */
class FakeDrive {
    class Node(val id: String, var name: String, val mime: String, var parents: MutableList<String>, var content: ByteArray = ByteArray(0), var modified: Long = 1_700_000_000_000L) {
        var trashed = false
        var canEdit = true
    }

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val nodes = ConcurrentHashMap<String, Node>()
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"
    private val ids = AtomicInteger(1)

    // Misbehaviour switches
    val failNext = ConcurrentLinkedQueue<Int>()       // status codes returned instead of handling the next requests
    @Volatile var validToken = "good"
    @Volatile var quotaFull = false
    @Volatile var ignoreRange = false
    @Volatile var dropAfterChunkOnce = false
    @Volatile var limitBytes = 1000L; @Volatile var usedBytes = 250L
    /**
     * Real Google Drive answers to "root" but names the top folder with an id of its own (and reports that id as the parent of every top-level
     * item). When this is set, the fake does the same: "root" and this id are two names for one folder.
     */
    @Volatile var realRoot: String? = null
    private fun canon(id: String) = if (realRoot != null && id == realRoot) "root" else id
    private fun shown(id: String) = if (realRoot != null && id == "root") realRoot!! else id
    val requests = ConcurrentLinkedQueue<String>()
    val uploads = ConcurrentHashMap<String, Upload>()

    class Upload(val name: String, val parents: List<String>, val mime: String, val total: Long, val replaceId: String?, val modified: Long?) { val data = ByteArrayOutputStream() }

    init {
        nodes["root"] = Node("root", "My Drive", FOLDER, mutableListOf())
        server.createContext("/") { ex -> try { handle(ex) } catch (e: Throwable) { reply(ex, 500, """{"error":{"message":"${e.message}"}}""") } }
        server.start()
    }

    fun stop() = server.stop(0)

    fun add(name: String, parent: String = "root", content: ByteArray = ByteArray(0), mime: String = "application/octet-stream"): Node {
        val n = Node("id${ids.getAndIncrement()}", name, mime, mutableListOf(parent), content); nodes[n.id] = n; return n
    }
    fun folder(name: String, parent: String = "root") = add(name, parent, mime = FOLDER)

    private fun reply(ex: HttpExchange, code: Int, body: String, headers: Map<String, String> = emptyMap(), contentType: String = "application/json") {
        val bytes = body.toByteArray(); replyBytes(ex, code, bytes, headers, contentType)
    }
    private fun replyBytes(ex: HttpExchange, code: Int, bytes: ByteArray, headers: Map<String, String> = emptyMap(), contentType: String = "application/json") {
        ex.responseHeaders.add("Content-Type", contentType); headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        if (bytes.isEmpty()) { ex.sendResponseHeaders(code, -1) } else { ex.sendResponseHeaders(code, bytes.size.toLong()); ex.responseBody.write(bytes) }
        ex.close()
    }
    private fun err(ex: HttpExchange, code: Int, reason: String, msg: String, headers: Map<String, String> = emptyMap()) =
        reply(ex, code, """{"error":{"code":$code,"message":"$msg","errors":[{"reason":"$reason"}]}}""", headers)

    private fun query(ex: HttpExchange): Map<String, String> = ex.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
        val i = it.indexOf('='); URLDecoder.decode(it.substring(0, i), "UTF-8") to URLDecoder.decode(it.substring(i + 1), "UTF-8")
    }

    private fun json(n: Node) = Json.write(buildMap<String, Any?> {
        put("id", shown(n.id)); put("name", n.name); put("mimeType", n.mime)
        if (n.mime != FOLDER && !n.mime.startsWith("application/vnd.google-apps.")) { put("size", n.content.size.toString()) }
        put("modifiedTime", Instant.ofEpochMilli(n.modified).toString()); put("parents", n.parents.map { shown(it) })
        put("capabilities", mapOf("canEdit" to n.canEdit, "canDelete" to n.canEdit, "canRename" to n.canEdit, "canAddChildren" to n.canEdit, "canDownload" to true))
    })

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path
        val method = ex.requestHeaders.getFirst("X-HTTP-Method-Override") ?: ex.requestMethod
        requests += "$method $path"
        val body = ex.requestBody.readBytes()
        failNext.poll()?.let { code ->
            if (code == 429) return err(ex, 429, "rateLimitExceeded", "slow down", mapOf("Retry-After" to "0"))
            return err(ex, code, "backendError", "boom")
        }
        val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
        if (auth != "Bearer $validToken") return err(ex, 401, "authError", "Invalid Credentials")
        val q = query(ex)
        when {
            path == "/drive/v3/about" -> reply(ex, 200, Json.write(mapOf("storageQuota" to mapOf("limit" to limitBytes.toString(), "usage" to usedBytes.toString()), "user" to mapOf("emailAddress" to "me@example.com", "displayName" to "Me"))))
            path == "/drive/v3/files" && method == "GET" -> list(ex, q)
            path == "/drive/v3/files" && method == "POST" -> {
                if (quotaFull) return err(ex, 403, "storageQuotaExceeded", "The user's Drive storage quota has been exceeded.")
                val m = Json.obj(String(body)); val n = Node("id${ids.getAndIncrement()}", m["name"] as String, m["mimeType"] as String, ((m["parents"] as? List<*>)?.map { canon(it as String) } ?: listOf("root")).toMutableList())
                nodes[n.id] = n; reply(ex, 200, json(n))
            }
            path.startsWith("/upload/drive/v3/files") -> startUpload(ex, method, q, body)
            path.startsWith("/upload/session/") -> chunk(ex, body)
            path.startsWith("/drive/v3/files/") && path.endsWith("/export") -> {
                val n = nodes[path.removePrefix("/drive/v3/files/").removeSuffix("/export")] ?: return err(ex, 404, "notFound", "File not found")
                replyBytes(ex, 200, "EXPORT:${q["mimeType"]}:${n.name}".toByteArray(), contentType = "application/octet-stream")
            }
            path.startsWith("/drive/v3/files/") -> {
                val n = nodes[canon(path.removePrefix("/drive/v3/files/"))] ?: return err(ex, 404, "notFound", "File not found")
                when (method) {
                    "GET" -> if (q["alt"] == "media") media(ex, n) else reply(ex, 200, json(n))
                    "PATCH" -> {
                        val m = if (body.isEmpty()) emptyMap() else Json.obj(String(body))
                        (m["name"] as? String)?.let { n.name = it }
                        if (m["trashed"] == true) n.trashed = true
                        q["addParents"]?.let { add -> n.parents.removeAll(q["removeParents"].orEmpty().split(',').map { canon(it) }.toSet()); n.parents.add(canon(add)) }
                        reply(ex, 200, json(n))
                    }
                    else -> err(ex, 405, "nope", "method")
                }
            }
            else -> err(ex, 404, "notFound", "No such endpoint $path")
        }
    }

    private fun list(ex: HttpExchange, q: Map<String, String>) {
        val expr = q["q"].orEmpty()
        val parent = Regex("^'(.*)' in parents").find(expr)?.groupValues?.get(1)?.let { canon(it) }
        val text = Regex("name contains '(.*)'").find(expr)?.groupValues?.get(1)?.replace("\\'", "'")
        var items = nodes.values.filter { !it.trashed && it.id != "root" && (parent == null || parent in it.parents) && (text == null || it.name.contains(text, true)) }
            .sortedWith(compareBy<Node>({ it.mime != FOLDER }, { it.name }, { it.id }))
        val size = (q["pageSize"]?.toIntOrNull() ?: 100).coerceAtMost(1000)
        val from = q["pageToken"]?.toIntOrNull() ?: 0
        val page = items.drop(from).take(size)
        val next = if (from + size < items.size) (from + size).toString() else null
        reply(ex, 200, Json.write(buildMap { put("files", page.map { Json.obj(json(it)) }); if (next != null) put("nextPageToken", next) }))
    }

    private fun media(ex: HttpExchange, n: Node) {
        val range = ex.requestHeaders.getFirst("Range")
        if (range == null || ignoreRange) return replyBytes(ex, 200, n.content, contentType = "application/octet-stream")
        val m = Regex("bytes=(\\d+)-(\\d*)").find(range)!!
        val from = m.groupValues[1].toInt(); val to = m.groupValues[2].toIntOrNull()?.coerceAtMost(n.content.size - 1) ?: (n.content.size - 1)
        if (from >= n.content.size) return replyBytes(ex, 416, ByteArray(0))
        replyBytes(ex, 206, n.content.copyOfRange(from, to + 1), mapOf("Content-Range" to "bytes $from-$to/${n.content.size}"), "application/octet-stream")
    }

    private fun startUpload(ex: HttpExchange, method: String, q: Map<String, String>, body: ByteArray) {
        if (quotaFull) return err(ex, 403, "storageQuotaExceeded", "The user's Drive storage quota has been exceeded.")
        val m = Json.obj(String(body))
        val replace = ex.requestURI.path.removePrefix("/upload/drive/v3/files").removePrefix("/").ifEmpty { null }
        val sid = "s${ids.getAndIncrement()}"
        uploads[sid] = Upload(m["name"] as? String ?: nodes[replace]?.name.orEmpty(), (m["parents"] as? List<*>)?.map { canon(it as String) } ?: emptyList(), ex.requestHeaders.getFirst("X-Upload-Content-Type").orEmpty(),
            ex.requestHeaders.getFirst("X-Upload-Content-Length")!!.toLong(), replace, (m["modifiedTime"] as? String)?.let { Instant.parse(it).toEpochMilli() })
        reply(ex, 200, "", mapOf("Location" to "$baseUrl/upload/session/$sid"))
    }

    private fun chunk(ex: HttpExchange, body: ByteArray) {
        val sid = ex.requestURI.path.substringAfterLast('/')
        val u = uploads[sid] ?: return err(ex, 404, "notFound", "Upload session expired")
        val cr = ex.requestHeaders.getFirst("Content-Range").orEmpty()
        if (cr.startsWith("bytes */")) {
            return if (u.data.size().toLong() >= u.total) finish(ex, u) else
                reply(ex, 308, "", if (u.data.size() > 0) mapOf("Range" to "bytes=0-${u.data.size() - 1}") else emptyMap())
        }
        val m = Regex("bytes (\\d+)-(\\d+)/(\\d+)").find(cr) ?: return err(ex, 400, "badRequest", "Bad Content-Range")
        val start = m.groupValues[1].toInt()
        if (start != u.data.size()) return reply(ex, 308, "", mapOf("Range" to "bytes=0-${u.data.size() - 1}"))   // out of order: tell the client where we are
        u.data.write(body)
        if (dropAfterChunkOnce) { dropAfterChunkOnce = false; ex.close(); return }                                    // stored, but the answer is lost
        if (u.data.size() >= u.total) finish(ex, u) else reply(ex, 308, "", mapOf("Range" to "bytes=0-${u.data.size() - 1}"))
    }

    private fun finish(ex: HttpExchange, u: Upload) {
        val existing = u.replaceId?.let { nodes[it] }
        val n = existing ?: Node("id${ids.getAndIncrement()}", u.name, u.mime, u.parents.toMutableList()).also { nodes[it.id] = it }
        n.content = u.data.toByteArray(); u.modified?.let { n.modified = it }
        reply(ex, 200, json(n))
    }

    companion object { const val FOLDER = DriveFile.FOLDER }
}
