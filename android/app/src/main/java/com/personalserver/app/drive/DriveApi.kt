package com.personalserver.app.drive

import com.personalserver.app.storage.NetworkWait
import com.personalserver.app.storage.StorageException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/** Gives the current OAuth access token for one Google account. [token] with `forceRefresh` is called after a 401, to get a new one. */
fun interface TokenSource { fun token(forceRefresh: Boolean): String }

class DriveFile(
    val id: String, val name: String, val mimeType: String, val size: Long, val modifiedAt: Long, val md5: String?, val parents: List<String>,
    val canEdit: Boolean, val canDelete: Boolean, val canRename: Boolean, val canAddChildren: Boolean, val canDownload: Boolean, val shortcutTarget: String?,
    /** A short-lived link to a small preview picture Drive made of the file, when it has one. */
    val thumbnailLink: String? = null
) {
    val isFolder: Boolean get() = mimeType == FOLDER
    val isShortcut: Boolean get() = mimeType == SHORTCUT
    val isGoogleDoc: Boolean get() = mimeType.startsWith("application/vnd.google-apps.") && !isFolder && !isShortcut

    companion object {
        const val FOLDER = "application/vnd.google-apps.folder"
        const val SHORTCUT = "application/vnd.google-apps.shortcut"
    }
}

class DriveAbout(val limit: Long, val usage: Long, val email: String, val name: String)
class DrivePage(val files: List<DriveFile>, val next: String?)

/** A response body that closes its connection when the reader is done with it. */
class HttpStream(val stream: InputStream, private val conn: HttpURLConnection?) : FilterInputStream(stream) {
    override fun close() { try { super.close() } finally { conn?.disconnect() } }
}

/**
 * The part of the Google Drive REST API v3 the app uses (list, get, download with ranges, export of Google documents, folder creation,
 * resumable upload, rename, move, trash, quota). It retries what is safe to retry (rate limits, 5xx, one token refresh after a 401) with
 * exponential backoff, and maps every failure to a [StorageException] the UI already knows how to show.
 *
 * It is tested against an in-process fake of Drive. Real sign-in and a real account are not something this build could exercise.
 */
class DriveApi(
    private val tokens: TokenSource,
    private val baseUrl: String = "https://www.googleapis.com",
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val maxAttempts: Int = 5,
    private val chunkSize: Int = 8 * 1024 * 1024,
    /** Called before a download or upload starts; throws to refuse (for example: mobile data is off for transfers). */
    private val transferGate: () -> Unit = {},
    /** Waits for the network when an upload loses its connection: the upload continues where Drive says it stopped instead of failing. */
    private val network: NetworkWait = NetworkWait.NONE,
    /** How long one upload may stay interrupted before it gives up. */
    private val patienceMs: Long = 20L * 60_000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    init { require(chunkSize % (256 * 1024) == 0) { "Upload chunks must be a multiple of 256 KiB" } }

    // ---- Core request ------------------------------------------------------------------------------------

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private class Failure(val code: Int, val reason: String, val message: String, val retryAfterMs: Long)

    private fun readError(conn: HttpURLConnection): Failure {
        val text = try { conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty() } catch (_: IOException) { "" }
        var reason = ""; var message = ""
        try {
            val err = Json.obj(text).map("error")
            message = err?.str("message").orEmpty()
            reason = err?.list("errors")?.firstOrNull()?.str("reason").orEmpty()
        } catch (_: Exception) { }
        val retryAfter = (conn.getHeaderField("Retry-After")?.toLongOrNull() ?: 0L) * 1000
        return Failure(conn.responseCode, reason, message, retryAfter)
    }

    private fun fail(f: Failure): Nothing = throw when {
        f.code == 404 -> StorageException(StorageException.Kind.NOT_FOUND, "Not found in Google Drive")
        f.reason == "storageQuotaExceeded" -> StorageException(StorageException.Kind.NO_SPACE, "Your Google Drive storage is full")
        f.code == 401 || f.code == 403 -> StorageException(StorageException.Kind.DENIED, f.message.ifEmpty { "Google Drive refused this" })
        f.code == 400 -> StorageException(StorageException.Kind.INVALID, f.message.ifEmpty { "Google Drive could not understand this" })
        else -> StorageException(StorageException.Kind.IO, f.message.ifEmpty { "Google Drive error ${f.code}" })
    }

    private fun isRetryable(f: Failure) = f.code == 429 || f.code >= 500 || (f.code == 403 && f.reason in setOf("rateLimitExceeded", "userRateLimitExceeded", "backendError"))

    /** Sends one request. [accept] lists the success codes beyond 2xx (308 for resumable uploads). Returns an open connection. */
    private fun send(method: String, url: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null, accept: Set<Int> = emptySet(), retryNetwork: Boolean = method == "GET"): HttpURLConnection {
        var refreshed = false
        var attempt = 0
        while (true) {
            attempt++
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                // HttpURLConnection (also on Android) cannot send PATCH; Google's APIs accept it as a POST with this header.
                if (method == "PATCH") { conn.requestMethod = "POST"; conn.setRequestProperty("X-HTTP-Method-Override", "PATCH") } else conn.requestMethod = method
                conn.connectTimeout = 15_000; conn.readTimeout = 60_000
                conn.setRequestProperty("Authorization", "Bearer " + tokens.token(false))
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (body != null) { conn.doOutput = true; conn.setFixedLengthStreamingMode(body.size); conn.outputStream.use { it.write(body) } }
                val code = conn.responseCode
                if (code in 200..299 || code in accept) return conn
                val f = readError(conn)
                conn.disconnect()
                if (code == 401 && !refreshed) { refreshed = true; tokens.token(true); attempt--; continue }
                if (isRetryable(f) && attempt < maxAttempts) { sleeper(maxOf(f.retryAfterMs, backoff(attempt))); continue }
                fail(f)
            } catch (e: StorageException) { conn.disconnect(); throw e }
            catch (e: IOException) {
                conn.disconnect()
                if (retryNetwork && attempt < maxAttempts) { sleeper(backoff(attempt)); continue }
                throw StorageException(StorageException.Kind.OFFLINE, "Can't reach Google Drive", e)
            }
        }
    }

    private fun backoff(attempt: Int) = (500L shl (attempt - 1).coerceAtMost(5)) + (attempt * 37L)

    private fun readJson(conn: HttpURLConnection): Map<String, Any?> = try { conn.inputStream.bufferedReader().use { Json.obj(it.readText()) } } catch (e: Json.JsonException) {
        throw StorageException(StorageException.Kind.IO, "Unexpected answer from Google Drive", e)
    } finally { conn.disconnect() }

    private fun json(method: String, path: String, body: Any? = null): Map<String, Any?> =
        readJson(send(method, baseUrl + path, if (body != null) mapOf("Content-Type" to "application/json; charset=UTF-8") else emptyMap(), body?.let { Json.write(it).toByteArray() }, retryNetwork = method == "GET" || method == "PATCH"))

    // ---- Metadata ----------------------------------------------------------------------------------------

    private fun parse(m: Map<String, Any?>): DriveFile {
        val caps = m.map("capabilities")
        return DriveFile(
            id = m.str("id") ?: throw StorageException(StorageException.Kind.IO, "Unexpected answer from Google Drive"),
            name = m.str("name").orEmpty(), mimeType = m.str("mimeType").orEmpty(), size = m.long("size") ?: -1L,
            modifiedAt = m.str("modifiedTime")?.let { try { Instant.parse(it).toEpochMilli() } catch (_: Exception) { 0L } } ?: 0L,
            md5 = m.str("md5Checksum"), parents = (m["parents"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
            canEdit = caps?.bool("canEdit") ?: true, canDelete = caps?.bool("canDelete") ?: true, canRename = caps?.bool("canRename") ?: true,
            canAddChildren = caps?.bool("canAddChildren") ?: true, canDownload = caps?.bool("canDownload") ?: true,
            shortcutTarget = m.map("shortcutDetails")?.str("targetId"),
            thumbnailLink = m.str("thumbnailLink")
        )
    }

    fun about(): DriveAbout {
        val m = json("GET", "/drive/v3/about?fields=" + enc("storageQuota(limit,usage),user(emailAddress,displayName)"))
        val quota = m.map("storageQuota"); val user = m.map("user")
        return DriveAbout(quota?.long("limit") ?: -1L, quota?.long("usage") ?: 0L, user?.str("emailAddress").orEmpty(), user?.str("displayName").orEmpty())
    }

    fun get(id: String): DriveFile = parse(json("GET", "/drive/v3/files/${enc(id)}?supportsAllDrives=true&fields=" + enc(FILE_FIELDS)))

    fun list(parentId: String, pageToken: String? = null, pageSize: Int = 1000): DrivePage {
        val q = "'${escape(parentId)}' in parents and trashed = false"
        return query(q, pageToken, pageSize)
    }

    fun search(text: String, pageToken: String? = null, pageSize: Int = 100): DrivePage = query("name contains '${escape(text)}' and trashed = false", pageToken, pageSize)

    private fun query(q: String, pageToken: String?, pageSize: Int): DrivePage {
        val url = "/drive/v3/files?supportsAllDrives=true&includeItemsFromAllDrives=true&pageSize=$pageSize&orderBy=" + enc("folder,name") +
            "&q=" + enc(q) + "&fields=" + enc("nextPageToken,files($FILE_FIELDS)") + (pageToken?.let { "&pageToken=" + enc(it) } ?: "")
        val m = json("GET", url)
        return DrivePage(m.list("files").map(::parse), m.str("nextPageToken")?.takeIf { it.isNotEmpty() })
    }

    fun listAll(parentId: String, limit: Int = 50_000): List<DriveFile> {
        val out = ArrayList<DriveFile>(); var token: String? = null
        do { val page = list(parentId, token); out += page.files; token = page.next } while (token != null && out.size < limit)
        return out
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")

    // ---- Content -----------------------------------------------------------------------------------------

    /** The bytes of a stored file, starting at [offset] and at most [length] long (null = to the end). The caller closes the stream. */
    fun download(id: String, offset: Long = 0, length: Long? = null): HttpStream {
        val headers = if (offset > 0 || length != null) mapOf("Range" to "bytes=$offset-" + (length?.let { (offset + it - 1).toString() } ?: "")) else emptyMap()
        if (length == 0L) return HttpStream(java.io.ByteArrayInputStream(ByteArray(0)), null)
        transferGate()
        val conn = send("GET", baseUrl + "/drive/v3/files/${enc(id)}?alt=media&supportsAllDrives=true", headers, accept = setOf(416))
        if (conn.responseCode == 416) { conn.disconnect(); return HttpStream(java.io.ByteArrayInputStream(ByteArray(0)), conn) }
        var stream = conn.inputStream
        if (conn.responseCode == 200 && offset > 0) {
            // The server ignored the range: skip to it ourselves.
            var left = offset
            while (left > 0) { val n = stream.skip(left); if (n <= 0) break; left -= n }
        }
        val limited = if (length != null && conn.responseCode == 200) com.personalserver.app.storage.LimitedInput(stream, length) else stream
        return HttpStream(limited, conn)
    }

    /**
     * The preview picture Drive made of a file, about [px] pixels on its long side, or null when it cannot be had. The sign-in token is
     * sent only to Google's own hosts: the link comes out of an API answer, and a token must never go to any other address.
     */
    fun thumbnail(link: String, px: Int): ByteArray? {
        val host = try { URL(link).host.lowercase() } catch (_: Exception) { return null }
        if (!(host.endsWith(".googleusercontent.com") || host.endsWith(".google.com") || host == "drive.google.com" || host == "localhost" || host == "127.0.0.1")) return null
        val sized = if (Regex("=s\\d+(-[a-z0-9-]+)?$").containsMatchIn(link)) link.replace(Regex("=s\\d+"), "=s" + px.coerceIn(64, 1024)) else link
        val conn = try { send("GET", sized, retryNetwork = false) } catch (e: StorageException) { return null }
        return try { conn.inputStream.use { input -> com.personalserver.app.util.BoundedRead.readAtMost(input, 768 * 1024) } } catch (_: IOException) { null } finally { conn.disconnect() }
    }

    /** A Google document, sheet, slide deck or drawing converted to [mime] (Google limits exports to 10 MB). */
    fun export(id: String, mime: String): HttpStream {
        transferGate()
        val conn = send("GET", baseUrl + "/drive/v3/files/${enc(id)}/export?mimeType=" + enc(mime))
        return HttpStream(conn.inputStream, conn)
    }

    // ---- Changes -----------------------------------------------------------------------------------------

    fun createFolder(parentId: String, name: String): DriveFile =
        parse(json("POST", "/drive/v3/files?supportsAllDrives=true&fields=" + enc(FILE_FIELDS), mapOf("name" to name, "mimeType" to DriveFile.FOLDER, "parents" to listOf(parentId))))

    fun rename(id: String, name: String): DriveFile =
        parse(json("PATCH", "/drive/v3/files/${enc(id)}?supportsAllDrives=true&fields=" + enc(FILE_FIELDS), mapOf("name" to name)))

    /** Moves to Drive's own trash (recoverable there for 30 days); nothing is deleted for good from here. */
    fun trash(id: String) { json("PATCH", "/drive/v3/files/${enc(id)}?supportsAllDrives=true&fields=id", mapOf("trashed" to true)) }

    fun move(id: String, fromParent: String, toParent: String): DriveFile =
        parse(json("PATCH", "/drive/v3/files/${enc(id)}?supportsAllDrives=true&addParents=${enc(toParent)}&removeParents=${enc(fromParent)}&fields=" + enc(FILE_FIELDS), emptyMap<String, Any?>()))

    // ---- Resumable upload --------------------------------------------------------------------------------

    /**
     * Uploads [source] as [name] in [parentId] (or as a new version of [replaceId]). Chunks are retried; when the connection breaks the
     * upload waits for the network (up to [patienceMs]) and then asks Drive how much it already has, so a long upload continues from
     * there instead of starting again and a short loss of signal never fails it.
     */
    fun upload(parentId: String, name: String, mime: String, source: File, modifiedAt: Long = 0L, replaceId: String? = null, progress: (Long) -> Unit = {}): DriveFile {
        transferGate()
        val total = source.length()
        val meta = LinkedHashMap<String, Any?>()
        meta["name"] = name
        if (replaceId == null) meta["parents"] = listOf(parentId)
        if (modifiedAt > 0) meta["modifiedTime"] = Instant.ofEpochMilli(modifiedAt).toString()
        // Starting a session creates nothing in Drive until the bytes arrive, so asking again after a lost connection is safe.
        val session = patiently {
            val init = send(
                if (replaceId == null) "POST" else "PATCH",
                baseUrl + "/upload/drive/v3/files" + (replaceId?.let { "/${enc(it)}" } ?: "") + "?uploadType=resumable&supportsAllDrives=true&fields=" + enc(FILE_FIELDS),
                mapOf("Content-Type" to "application/json; charset=UTF-8", "X-Upload-Content-Type" to mime, "X-Upload-Content-Length" to total.toString()),
                Json.write(meta).toByteArray()
            )
            val location = init.getHeaderField("Location")
            init.disconnect()
            location ?: throw StorageException(StorageException.Kind.IO, "Google Drive did not start the upload")
        }
        RandomAccessFile(source, "r").use { raf ->
            var offset = 0L
            var failures = 0          // chunks that made no progress in a row (Drive answered, but did not take the bytes)
            var interruptions = 0     // lost connections in a row
            var since = 0L
            var resync = false
            while (true) {
                if (resync) {
                    val at = try { resumePoint(session, total) } catch (e: StorageException) {
                        if (e.kind != StorageException.Kind.OFFLINE) throw e
                        if (since == 0L) since = clock()
                        pause(++interruptions, since)
                        continue
                    } ?: throw StorageException(StorageException.Kind.IO, "Google Drive ended the upload. Try the copy again.")
                    // The last chunk had arrived and only its answer was lost: the file is complete.
                    at.finished?.let { progress(total); return it }
                    offset = at.offset; resync = false
                }
                val len = minOf(chunkSize.toLong(), total - offset).toInt()
                val buf = ByteArray(len).also { raf.seek(offset); raf.readFully(it) }
                val range = if (total == 0L) "bytes */0" else "bytes $offset-${offset + len - 1}/$total"
                val conn = try {
                    send("PUT", session, mapOf("Content-Range" to range, "Content-Type" to mime), buf, accept = setOf(308), retryNetwork = false)
                } catch (e: StorageException) {
                    if (e.kind != StorageException.Kind.OFFLINE) throw e
                    if (since == 0L) since = clock()
                    pause(++interruptions, since)
                    resync = true
                    continue
                }
                interruptions = 0; since = 0L
                if (conn.responseCode == 308) {
                    val next = nextOffset(conn.getHeaderField("Range")); conn.disconnect()
                    if (next <= offset) { if (++failures >= maxAttempts) throw StorageException(StorageException.Kind.IO, "Google Drive stopped accepting the upload") } else failures = 0
                    offset = next
                    progress(offset)
                    if (offset >= total && total > 0) throw StorageException(StorageException.Kind.IO, "Google Drive did not finish the upload")
                    continue
                }
                progress(total)
                return parse(readJson(conn))
            }
        }
    }

    /** One pause after a lost connection: gives up after [patienceMs] in all, otherwise waits for the network and for the backoff. */
    private fun pause(attempt: Int, since: Long) {
        if (clock() - since > patienceMs) throw StorageException(StorageException.Kind.OFFLINE, "The connection to Google Drive was lost for too long. Try the copy again when you are back online.")
        val left = (patienceMs - (clock() - since)).coerceAtLeast(0)
        network.await(minOf(left, 60_000L), null)
        sleeper(backoff(attempt))
    }

    /** Runs [action] and, when the connection is lost, waits for it and runs it again, for at most [patienceMs]. Only for actions that are safe to repeat. */
    private fun <T> patiently(action: () -> T): T {
        val since = clock()
        var attempt = 0
        while (true) {
            try { return action() } catch (e: StorageException) {
                if (e.kind != StorageException.Kind.OFFLINE) throw e
                pause(++attempt, since)
            }
        }
    }

    private class Resume(val offset: Long, val finished: DriveFile? = null)

    /** Asks Drive how much of an interrupted upload it has. Null when the session is gone; throws OFFLINE while Drive cannot be reached. */
    private fun resumePoint(session: String, total: Long): Resume? {
        val conn = send("PUT", session, mapOf("Content-Range" to "bytes */$total"), ByteArray(0), accept = setOf(308, 404, 410), retryNetwork = false)
        return when (conn.responseCode) {
            308 -> Resume(nextOffset(conn.getHeaderField("Range"))).also { conn.disconnect() }
            404, 410 -> { conn.disconnect(); null }
            else -> Resume(total, parse(readJson(conn)))
        }
    }

    private fun nextOffset(rangeHeader: String?): Long = rangeHeader?.substringAfter("-", "")?.toLongOrNull()?.plus(1) ?: 0L

    companion object {
        const val FILE_FIELDS = "id,name,mimeType,size,modifiedTime,md5Checksum,parents,capabilities(canEdit,canDelete,canRename,canAddChildren,canDownload),shortcutDetails(targetId),thumbnailLink"
    }
}
