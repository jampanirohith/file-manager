package com.personalserver.app.vault

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Asks the person to unlock with what their phone asks for: a fingerprint (or face, where the phone allows it for this), and the PIN,
 * pattern or password of the screen lock as the other way. Personal Server never sees the fingerprint or the PIN; Android shows its own
 * screen and only says yes or no. A yes also lets [VaultDeviceKey] work for the next few seconds.
 *
 * Create it as a field of the activity (it registers for a result, which must happen before the activity starts).
 * Android 10 and newer use the system's fingerprint-or-lock prompt; Android 9 has no such prompt, so the lock-screen confirmation is used.
 */
class DeviceAuth(private val activity: ComponentActivity) {
    enum class Result { OK, CANCELLED, NO_LOCK, ERROR }

    private var waiting: ((Result) -> Unit)? = null
    private var cancel: CancellationSignal? = null
    private var askedAt = 0L
    /** Counts the prompts, so that an answer from a prompt that was dropped is not taken for the answer to the new one. */
    private var generation = 0

    private val confirm = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val callback = waiting; waiting = null
        callback?.invoke(if (r.resultCode == Activity.RESULT_OK) Result.OK else Result.CANCELLED)
    }

    private val keyguard get() = activity.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    /** Whether the phone has a screen lock (PIN, pattern, password) or a fingerprint set up on top of one. The vault needs it. */
    fun hasScreenLock(): Boolean = keyguard.isDeviceSecure

    /** Shows the prompt; [done] runs on the main thread exactly once. */
    fun request(title: String, subtitle: String, done: (Result) -> Unit) {
        if (!hasScreenLock()) { done(Result.NO_LOCK); return }
        if (waiting != null) {
            // A second tap a moment after the first changes nothing; an older prompt that never reported back (the screen was left while it
            // was up) must not block every later tap, so it is dropped and asked again.
            if (SystemClock.elapsedRealtime() - askedAt < DOUBLE_TAP_MS) return
            generation++
            try { cancel?.cancel() } catch (_: Exception) { }
            waiting = null; cancel = null
        }
        askedAt = SystemClock.elapsedRealtime()
        waiting = done
        val mine = ++generation
        try {
            if (Build.VERSION.SDK_INT >= 29) prompt(title, subtitle, mine) else legacy(title, subtitle)
        } catch (e: Exception) {
            finish(mine, Result.ERROR)
        }
    }

    private fun finish(prompt: Int, result: Result) {
        if (prompt != generation) return
        val callback = waiting; waiting = null; cancel = null
        callback?.invoke(result)
    }

    private fun legacy(title: String, subtitle: String) {
        @Suppress("DEPRECATION")
        val intent = keyguard.createConfirmDeviceCredentialIntent(title, subtitle)
        if (intent == null) finish(generation, Result.NO_LOCK) else confirm.launch(intent)
    }

    @androidx.annotation.RequiresApi(29)
    private fun prompt(title: String, subtitle: String, mine: Int) {
        val builder = BiometricPrompt.Builder(activity).setTitle(title).setSubtitle(subtitle)
        if (Build.VERSION.SDK_INT >= 30) {
            // Strong biometrics only: weaker ones (some face unlocks) cannot release a Keystore key.
            builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        val signal = CancellationSignal().also { cancel = it }
        builder.build().authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) { finish(mine, Result.OK) }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                finish(mine, if (errorCode in CANCEL_CODES) Result.CANCELLED else Result.ERROR)
            }
        })
    }

    /** Dismisses a prompt that is still up (the screen is going away). */
    fun dismiss() { try { cancel?.cancel() } catch (_: Exception) { } }

    private companion object {
        /** BiometricPrompt's own codes for "the person (or the system) closed it": canceled, user canceled, negative button. */
        val CANCEL_CODES = setOf(5, 10, 13)
        const val DOUBLE_TAP_MS = 700L
    }
}
