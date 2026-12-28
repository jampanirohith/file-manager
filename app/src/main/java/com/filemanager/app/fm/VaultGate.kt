package com.filemanager.app.fm

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.filemanager.app.UvPalette
import com.filemanager.app.ViewerUtils
import com.filemanager.app.hub.Diag
import com.filemanager.app.vault.DeviceAuth
import com.filemanager.app.vault.VaultCrypto
import com.filemanager.app.vault.VaultDeviceKey
import java.util.concurrent.Executors

/**
 * Everything the person goes through to get into the private vault, in one place: setting it up, unlocking it, and getting back in with the
 * recovery code. There is no vault password: unlocking is what the phone itself asks for (fingerprint, or the PIN, pattern or password of
 * the screen lock). Create it as a field of the activity ([DeviceAuth] has to register before the activity starts).
 */
class VaultGate(private val activity: ComponentActivity) {
    private val auth = DeviceAuth(activity)
    private val services get() = AppServices.get(activity)
    private val session get() = services.vault
    private val io = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-vault"))

    private fun ui(block: () -> Unit) = activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) block() }
    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    /** Makes sure the vault exists and is unlocked, then runs [then] on the main thread. Does nothing more if the person backs out. */
    fun open(then: () -> Unit) {
        when {
            session.isUnlocked -> then()
            !session.exists() -> explain(then)
            else -> unlock(then)
        }
    }

    /** Keeps screenshots and the recent-apps picture from showing the vault's file names while it is open. */
    fun applySecureFlag() {
        if (session.isUnlocked) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun dismiss() = auth.dismiss()

    // ---- Setting up ---------------------------------------------------------------------------------------

    private fun explain(then: () -> Unit) {
        FmDialogs.confirm(
            activity, "Private vault",
            "Files you move here are encrypted and open with your fingerprint or screen lock. You will get a recovery code once; keep it safe.",
            "Set up"
        ) { setUp(then) }
    }

    private fun setUp(then: () -> Unit) {
        if (!auth.hasScreenLock()) { needScreenLock(); return }
        io.execute {
            try {
                VaultDeviceKey.create()
                ui { askForSetup(then) }
            } catch (e: Exception) {
                Diag.log("vault", "could not make the key for the vault", e)
                ui { FmDialogs.notice(activity, "Couldn't set up the vault", "Android would not make the key that locks it (${e.javaClass.simpleName}). Check that a screen lock is set, then try again.") }
            }
        }
    }

    private fun needScreenLock() {
        FmDialogs.notice(
            activity, "Set a screen lock first",
            "Set a PIN, pattern or password in Android Settings first, then come back.",
            actionLabel = "Open Settings", onAction = {
                try { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) } catch (_: Exception) { try { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) { } }
            }
        )
    }

    private fun askForSetup(then: () -> Unit) {
        auth.request("Set up the private vault", "Confirm to create it") { r ->
            when (r) {
                DeviceAuth.Result.OK -> finishSetUp(then)
                DeviceAuth.Result.NO_LOCK -> { VaultDeviceKey.delete(); needScreenLock() }
                DeviceAuth.Result.CANCELLED -> VaultDeviceKey.delete()
                DeviceAuth.Result.ERROR -> { VaultDeviceKey.delete(); toast("Couldn't check your fingerprint or screen lock. Try again.") }
            }
        }
    }

    private fun finishSetUp(then: () -> Unit) {
        io.execute {
            try {
                val created = session.store.create { VaultDeviceKey.wrap(it) }
                session.unlock(created.master)
                VaultCrypto.wipe(created.master)
                services.registerVault()
                ui { showRecoveryCode(created.recoveryCode) { applySecureFlag(); then() } }
            } catch (e: Exception) {
                Diag.log("vault", "could not create the vault", e)
                VaultDeviceKey.delete()
                ui { FmDialogs.notice(activity, "Couldn't set up the vault", e.message ?: "Something went wrong while it was being made. Nothing was created.") }
            }
        }
    }

    /** The recovery code, once. It cannot be dismissed by tapping outside, so it is not skipped by accident. */
    fun showRecoveryCode(code: String, then: () -> Unit) {
        val p = UvPalette.from(activity)
        val view = TextView(activity).apply {
            text = code; textSize = 20f; setTextColor(p.foreground); typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true); gravity = android.view.Gravity.CENTER
            setPadding(ViewerUtils.dp(activity, 20), ViewerUtils.dp(activity, 16), ViewerUtils.dp(activity, 20), ViewerUtils.dp(activity, 8))
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Your recovery code")
            .setMessage("Write it down. It is shown only once and is the only way in if your screen lock is removed.")
            .setView(view)
            .setCancelable(false)
            .setPositiveButton("I've saved it") { _, _ -> then() }
            .setNeutralButton("Copy", null)
            .setNegativeButton("Share", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Recovery code", code))
                Toast.makeText(activity, "Copied", Toast.LENGTH_SHORT).show()
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "File Manager vault recovery code: $code")
                try { activity.startActivity(Intent.createChooser(send, "Save the recovery code")) } catch (_: Exception) { }
            }
        }
        dialog.show(); FmDialogs.tint(dialog)
    }

    // ---- Unlocking ---------------------------------------------------------------------------------------

    private fun unlock(then: () -> Unit) {
        auth.request("Private vault", "Unlock with your fingerprint or screen lock") { r ->
            when (r) {
                DeviceAuth.Result.OK -> openWithKey(then)
                DeviceAuth.Result.CANCELLED -> { }
                DeviceAuth.Result.NO_LOCK -> recoverBecauseKeyIsGone(then)
                DeviceAuth.Result.ERROR -> toast("Couldn't check your fingerprint or screen lock. Try again.")
            }
        }
    }

    private fun openWithKey(then: () -> Unit) {
        io.execute {
            try {
                val master = VaultDeviceKey.unwrap(session.store.deviceBlob())
                try { session.unlock(master) } finally { VaultCrypto.wipe(master) }
                services.registerVault()
                ui { applySecureFlag(); then() }
            } catch (e: Exception) {
                Diag.log("vault", "could not unlock the vault", e)
                ui {
                    when (VaultDeviceKey.classify(e)) {
                        VaultDeviceKey.Problem.KEY_GONE -> recoverBecauseKeyIsGone(then)
                        VaultDeviceKey.Problem.NOT_AUTHENTICATED -> toast("That took too long. Try again.")
                        VaultDeviceKey.Problem.OTHER -> FmDialogs.notice(activity, "Couldn't open the vault", e.message ?: e.javaClass.simpleName)
                    }
                }
            }
        }
    }

    // ---- Recovery ----------------------------------------------------------------------------------------

    private fun recoverBecauseKeyIsGone(then: () -> Unit) {
        FmDialogs.prompt(
            activity, "Enter the recovery code",
            "", "XXXX-XXXX-XXXX-XXXX-XXXX", "Open the vault", selectBaseName = false,
            validate = { if (com.filemanager.app.vault.VaultCrypto.Recovery.normalize(it) == null) "The code has 20 letters and numbers" else null }
        ) { typed -> recoverWith(typed, then) }
    }

    private fun recoverWith(code: String, then: () -> Unit) {
        toast("Checking the code…")
        io.execute {
            val master = session.store.unlockWithRecovery(code)
            if (master == null) { ui { FmDialogs.notice(activity, "That code isn't right", "Check it letter by letter and try again.") }; return@execute }
            ui {
                if (!auth.hasScreenLock()) { VaultCrypto.wipe(master); needScreenLock(); return@ui }
                renewKey(master, then)
            }
        }
    }

    /** After a recovery: a new phone key is made and the master key is sealed under it, so the next unlock is the normal one. */
    private fun renewKey(master: ByteArray, then: () -> Unit) {
        io.execute {
            try {
                VaultDeviceKey.create()
                ui {
                    auth.request("Private vault", "Unlock to set the vault up again on this phone") { r ->
                        if (r != DeviceAuth.Result.OK) { VaultCrypto.wipe(master); return@request }
                        io.execute {
                            try {
                                session.store.replaceDeviceBlob(VaultDeviceKey.wrap(master))
                                session.unlock(master)
                                services.registerVault()
                                ui { applySecureFlag(); then() }
                            } catch (e: Exception) {
                                Diag.log("vault", "could not renew the key after recovery", e)
                                ui { FmDialogs.notice(activity, "Couldn't finish", e.message ?: "Try again.") }
                            } finally { VaultCrypto.wipe(master) }
                        }
                    }
                }
            } catch (e: Exception) {
                VaultCrypto.wipe(master)
                ui { FmDialogs.notice(activity, "Couldn't finish", "Android would not make a new key (${e.javaClass.simpleName}). Check the screen lock and try again.") }
            }
        }
    }

    /** From Settings: a new recovery code (the old one stops working). The vault has to be unlocked. */
    fun newRecoveryCode() {
        open {
            io.execute {
                try {
                    val master = session.masterCopy()
                    val code = try { session.store.newRecoveryCode(master) } finally { VaultCrypto.wipe(master) }
                    ui { showRecoveryCode(code) { } }
                } catch (e: Exception) { ui { FmDialogs.notice(activity, "Couldn't make a new code", e.message ?: "Try again.") } }
            }
        }
    }
}
