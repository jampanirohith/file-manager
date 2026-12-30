package com.personalserver.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.personalserver.app.fm.PersonalServerActivity
import java.io.File
import java.util.concurrent.Executors

/**
 * "Save to Personal Server" in Android's share sheet. It copies what was shared into a private folder (the right to read it ends with this
 * screen), then opens Personal Server in its choose-a-place mode: the person taps a storage and a folder and "Save here". There is no
 * screen of its own beyond a short "Preparing…" while the copy runs. The other share entry, "View in Personal Server", is [MainActivity].
 */
class ShareSaveActivity : AppCompatActivity() {

    private val worker by lazy { Executors.newSingleThreadExecutor { Thread(it, "uv-share-stage") } }
    @Volatile private var cancelled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showPreparing()
        if (savedInstanceState == null) begin(intent)
    }

    override fun onDestroy() {
        cancelled = true
        worker.shutdown()
        super.onDestroy()
    }

    private fun begin(incoming: Intent) {
        val uris = ViewerRouter.allUris(incoming)
        val text = if (uris.isEmpty()) sharedText(incoming) else null
        if (uris.isEmpty() && text == null) {
            Toast.makeText(this, "There is nothing here to save", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val sources: List<ShareStaging.Source> = if (text != null) {
            listOf(ShareStaging.Source(ShareStaging.textFileName(text.second, text.first)) { text.first.byteInputStream() })
        } else uris.map { uri -> ShareStaging.Source(nameOf(uri, incoming.type)) { contentResolver.openInputStream(uri) } }
        val root = File(cacheDir, ShareStaging.DIR)

        worker.execute {
            val result = try {
                ShareStaging.stage(root, sources, cancelled = { cancelled })
            } catch (e: Exception) {
                runOnUiThread { fail("Couldn't prepare the files: ${e.message ?: e.javaClass.simpleName}") }
                return@execute
            }
            runOnUiThread { deliver(result) }
        }
    }

    private fun deliver(result: ShareStaging.Staged) {
        if (cancelled || isFinishing || isDestroyed) return
        if (result.copied == 0) { fail("Couldn't read the shared files" + (result.firstError?.let { ": $it" } ?: "")); return }
        if (result.failed > 0) Toast.makeText(this, "${result.failed} of ${result.copied + result.failed} files couldn't be read and are left out", Toast.LENGTH_LONG).show()
        try {
            startActivity(
                Intent(this, PersonalServerActivity::class.java)
                    .setAction(PersonalServerActivity.ACTION_SAVE_SHARED)
                    .putExtra(PersonalServerActivity.EXTRA_BATCH, result.batch.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            finish()
        } catch (e: Exception) {
            result.batch.deleteRecursively()
            fail("Couldn't open Personal Server: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun fail(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    /** The display name the sending app gives, with an extension added from the MIME type when it has none. */
    private fun nameOf(uri: Uri, mime: String?): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        } catch (_: Exception) { }
        val base = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "Shared file"
        val type = try { contentResolver.getType(uri) } catch (_: Exception) { null } ?: mime
        val ext = type?.takeIf { !it.contains('*') }?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        return ShareStaging.withExtension(base, ext)
    }

    /** Shared text (a link, a note): its text and the subject, if the sending app gave one. */
    private fun sharedText(incoming: Intent): Pair<String, String?>? {
        if (incoming.action != Intent.ACTION_SEND) return null
        val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT) ?: incoming.getStringExtra(Intent.EXTRA_TITLE)
        val text = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
        if (text != null) return text to subject
        val html = incoming.getStringExtra(Intent.EXTRA_HTML_TEXT)?.takeIf { it.isNotBlank() } ?: return null
        val plain = android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
        return if (plain.isBlank()) null else plain to subject
    }

    private fun showPreparing() {
        ViewerUi.edgeToEdge(this)
        val frame = FrameLayout(this).apply { background = ViewerUi.appBackground(this@ShareSaveActivity) }
        frame.addView(ViewerUi.loadingScreen(this, "Preparing…"), FrameLayout.LayoutParams(-1, -1))
        frame.addView(ViewerUi.textButton(this, "Cancel") { cancelled = true; finish() },
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = ViewerUtils.dp(this@ShareSaveActivity, 32) })
        ViewerUi.padForSystemBars(frame)
        setContentView(frame)
    }
}
