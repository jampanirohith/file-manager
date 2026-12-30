package com.personalserver.app.fm

import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.personalserver.app.hub.Diag
import com.personalserver.app.hub.DriveSignIn

/**
 * No screen of its own: it shows Google's account chooser (so a second, third... Google account can be added, not only the first), then
 * Google's consent screen for the chosen account, stores the account, and closes. A failure is shown as a dialog that says what went
 * wrong, not as a toast that disappears.
 */
class DriveSignInActivity : AppCompatActivity() {

    /** The account the person chose; kept across a rotation while Google's consent screen is open. */
    private var chosen: String? = null

    private val consent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        Diag.log("drive", "consent screen closed with result code ${result.resultCode}")
        DriveSignIn.finish(this, result.data, chosen, ::added, ::failed)
    }

    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val account = DriveSignIn.accountFrom(result.data)
        if (result.resultCode != RESULT_OK || account == null) { Diag.log("drive", "account chooser closed without a choice"); finish(); return@registerForActivityResult }
        if (AppServices.get(this).drive.has(account)) {
            Toast.makeText(this, "$account is already added", Toast.LENGTH_LONG).show()
            finish(); return@registerForActivityResult
        }
        chosen = account
        begin(account)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { chosen = savedInstanceState.getString(KEY_CHOSEN); return }   // a screen of Google's is already open (rotation)
        try { chooser.launch(DriveSignIn.chooserIntent()) } catch (e: Exception) {
            // No account chooser on this phone (no Google Play services): Google's own consent screen picks the account.
            Diag.log("drive", "account chooser unavailable, using the consent screen alone", e)
            begin(null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putString(KEY_CHOSEN, chosen) }

    private fun begin(account: String?) {
        DriveSignIn.begin(this, account, { sender -> consent.launch(IntentSenderRequest.Builder(sender).build()) }, ::added, ::failed)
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
        FmDialogs.notice(this, "Google Drive didn't connect", message, onClose = { finish() })
    }

    private companion object { const val KEY_CHOSEN = "drive.chosen" }
}
