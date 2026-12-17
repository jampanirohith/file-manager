package com.filemanager.app.fm

import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.filemanager.app.hub.Diag
import com.filemanager.app.hub.DriveSignIn

/**
 * No screen of its own: it opens Google's consent screen, stores the chosen account, and closes. A failure is shown as a dialog that
 * says what went wrong (with the sign-in help when Google doesn't know this build), not as a toast that disappears.
 */
class DriveSignInActivity : AppCompatActivity() {

    private val consent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        Diag.log("drive", "consent screen closed with result code ${result.resultCode}")
        DriveSignIn.finish(this, result.data, ::added, ::failed)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return   // the consent screen is already open (rotation)
        DriveSignIn.begin(this, { sender -> consent.launch(IntentSenderRequest.Builder(sender).build()) }, ::added, ::failed)
    }

    private fun added(email: String) {
        // Drive does not depend on the device hub or its key, so adding the account never waits for them.
        try {
            AppServices.get(this).drive.add(email)
            Diag.log("drive", "account added")
            Toast.makeText(this, "Added $email", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Diag.log("drive", "could not save the account", e)
            Toast.makeText(this, "Couldn't save the account: ${e.message ?: "unknown error"}", Toast.LENGTH_LONG).show()
        }
        finish()
    }

    private fun failed(message: String) {
        if (isFinishing || isDestroyed) return
        val setup = com.filemanager.app.hub.DriveAccounts.needsSetup(message)
        FmDialogs.notice(this, "Google Drive didn't connect", message, if (setup) "Drive sign-in help" else null, onAction = { DriveHelp.show(this) { finish() } }, onClose = { finish() })
    }
}
