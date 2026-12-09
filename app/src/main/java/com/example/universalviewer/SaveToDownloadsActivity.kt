package com.example.universalviewer

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.IOException

/** Transparent helper so every viewer can save a received content URI to Downloads. */
class SaveToDownloadsActivity : Activity() {
    companion object {
        const val EXTRA_FILE_NAME = "com.example.universalviewer.extra.SAVE_FILE_NAME"
        private const val REQUEST_WRITE_PERMISSION = 9137
    }

    private var sourceUri: Uri? = null
    private var requestedName: String = "file"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sourceUri = ViewerUtils.incomingUri(intent)
        requestedName = intent.getStringExtra(EXTRA_FILE_NAME)?.takeIf { it.isNotBlank() }
            ?: sourceUri?.let { FileTypeDetector.getFileName(this, it) }
            ?: "file"

        val uri = sourceUri
        if (uri == null) {
            toastAndFinish("No file was supplied to save")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            copyToDownloads(uri, requestedName)
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            copyToDownloads(uri, requestedName)
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_WRITE_PERMISSION)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_WRITE_PERMISSION) return
        val uri = sourceUri
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && uri != null) {
            copyToDownloads(uri, requestedName)
        } else {
            toastAndFinish("Storage permission was not granted")
        }
    }

    /** Copies the source bytes unchanged into Downloads; an existing name is never overwritten. */
    private fun copyToDownloads(source: Uri, originalName: String) {
        Thread({
            try {
                val result = DownloadsWriter.write(applicationContext, originalName) { output ->
                    val input = contentResolver.openInputStream(source) ?: throw IOException("Source file is no longer readable")
                    input.use { it.copyTo(output, 64 * 1024) }
                }
                runOnUiThread { toastAndFinish("Saved to Downloads/${result.displayName}") }
            } catch (error: Exception) {
                runOnUiThread { toastAndFinish("Couldn't save file: ${error.message ?: error.javaClass.simpleName}") }
            }
        }, "uv-save-downloads").start()
    }

    private fun toastAndFinish(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
