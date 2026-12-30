package com.personalserver.app.hub

import com.personalserver.app.drive.PinStore
import java.io.File
import java.security.MessageDigest

/**
 * Drive files kept for offline use, one folder per account and file: `<root>/<account hash>/<file id hash>/<name>` and a small
 * `.remote-modified` file that remembers which version of the file the copy is. A copy is written under a temporary name and only
 * renamed into place by [commit], so a cancelled or failed download never leaves something that looks like a finished copy.
 */
class FilePinStore(private val root: File) : PinStore {

    private fun short(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    private fun dir(account: String, fileId: String) = File(root, short(account) + "/" + short(fileId))
    private fun safe(name: String): String = name.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("").trim().ifEmpty { "file" }.take(120)

    override fun file(accountId: String, fileId: String): File? =
        dir(accountId, fileId).listFiles()?.firstOrNull { it.isFile && !it.name.startsWith(".") && !it.name.endsWith(PARTIAL) }

    override fun newFile(accountId: String, fileId: String, name: String): File {
        val d = dir(accountId, fileId).apply { mkdirs() }
        d.listFiles()?.forEach { if (it.name.endsWith(PARTIAL)) it.delete() }
        return File(d, safe(name) + PARTIAL)
    }

    override fun commit(accountId: String, fileId: String, file: File, remoteModifiedAt: Long) {
        val d = dir(accountId, fileId)
        d.listFiles()?.forEach { if (it != file && it.isFile) it.delete() }
        val final = File(d, file.name.removeSuffix(PARTIAL))
        if (!file.renameTo(final)) { file.copyTo(final, overwrite = true); file.delete() }
        File(d, META).writeText(remoteModifiedAt.toString())
    }

    override fun remove(accountId: String, fileId: String) { dir(accountId, fileId).deleteRecursively() }

    override fun remoteModifiedAt(accountId: String, fileId: String): Long = try { File(dir(accountId, fileId), META).readText().trim().toLong() } catch (_: Exception) { 0L }

    /** Forgets every offline copy of an account (when the account is removed from the app). */
    fun removeAccount(accountId: String) { File(root, short(accountId)).deleteRecursively() }

    fun sizeOf(accountId: String): Long = File(root, short(accountId)).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private companion object { const val PARTIAL = ".part"; const val META = ".remote-modified" }
}
