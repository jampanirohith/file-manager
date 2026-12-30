package com.personalserver.app.hub

import android.accounts.Account
import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.personalserver.app.drive.DriveApi
import com.personalserver.app.drive.DriveProvider
import com.personalserver.app.drive.TokenSource
import com.personalserver.app.storage.KeyValueStore
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageRegistry
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Access tokens for one Google account, from Google Play services. The first sign-in shows Google's own consent screen (see
 * [DriveAccounts.request]); after that this runs silently. Tokens are never stored by the app: Play services keeps them.
 */
class GoogleTokenSource(private val context: Context, private val email: String) : TokenSource {
    @Volatile private var last: String? = null

    override fun token(forceRefresh: Boolean): String {
        val client = Identity.getAuthorizationClient(context)
        try {
            if (forceRefresh) last?.let { Tasks.await(client.clearToken(ClearTokenRequest.builder().setToken(it).build()), 15, TimeUnit.SECONDS) }
            val result = Tasks.await(client.authorize(DriveAccounts.request(Account(email, "com.google"))), 20, TimeUnit.SECONDS)
            if (result.hasResolution()) throw StorageException(StorageException.Kind.DENIED, "Google needs you to allow Drive access again. Open Settings and add the account again.")
            return (result.accessToken ?: throw StorageException(StorageException.Kind.DENIED, "Google did not give access to Drive")).also { last = it }
        } catch (e: StorageException) { throw e
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause ?: e
            // No internet is not "access denied": a Drive folder that was saved offline must still open, and a copy must wait, not fail.
            if (DriveAccounts.isNetworkFailure((cause as? com.google.android.gms.common.api.ApiException)?.statusCode, cause.message.orEmpty(), cause))
                throw StorageException(StorageException.Kind.OFFLINE, "Couldn't reach Google. Check the connection.", e)
            throw StorageException(StorageException.Kind.DENIED, DriveAccounts.explain(cause), e)
        } catch (e: java.util.concurrent.TimeoutException) {
            throw StorageException(StorageException.Kind.OFFLINE, "Google took too long to answer", e)
        } catch (e: Exception) {
            if (DriveAccounts.isNetworkFailure((e as? com.google.android.gms.common.api.ApiException)?.statusCode, e.message.orEmpty(), e))
                throw StorageException(StorageException.Kind.OFFLINE, "Couldn't reach Google. Check the connection.", e)
            throw StorageException(StorageException.Kind.DENIED, DriveAccounts.explain(e), e)
        }
    }
}

/**
 * The Google accounts the user added, and a Drive location for each. Adding goes through Google's consent screen ([request] +
 * [DriveSignInActivity]); removing forgets the account, its offline copies and its location on this phone.
 */
class DriveAccounts(
    private val app: Application,
    private val registry: StorageRegistry,
    private val prefs: KeyValueStore,
    private val network: com.personalserver.app.storage.NetworkWait = com.personalserver.app.storage.NetworkWait.NONE,
    private val allowMobileData: () -> Boolean
) {
    private val pins = FilePinStore(File(app.filesDir, "drive-offline"))
    private val providers = java.util.concurrent.ConcurrentHashMap<String, DriveProvider>()

    fun emails(): List<String> = prefs.getString(KEY, null).orEmpty().split('\n').map { it.trim() }.filter { it.contains('@') }.distinct()

    fun restore() { emails().forEach { register(it) } }

    private fun register(email: String) {
        val provider = providers.getOrPut(email) {
            DriveProvider(email, DriveApi(GoogleTokenSource(app, email), transferGate = ::gate, network = network), pins, File(app.cacheDir, "drive-tmp"))
        }
        registry.register(provider)
    }

    fun provider(email: String): DriveProvider? = providers[email]

    /** True when [email] is already added (an address is the same whatever its capital letters). */
    fun has(email: String): Boolean = emails().any { it.equals(email.trim(), ignoreCase = true) }

    fun add(email: String) {
        val clean = email.trim()
        if (!clean.contains('@') || has(clean)) return
        prefs.putString(KEY, (emails() + clean).joinToString("\n"))
        register(clean)
    }

    fun remove(email: String) {
        prefs.putString(KEY, emails().filter { it != email }.joinToString("\n"))
        providers.remove(email)?.let { registry.unregister(it.id) }
        pins.removeAccount(email)
        try { Identity.getAuthorizationClient(app).revokeAccess(com.google.android.gms.auth.api.identity.RevokeAccessRequest.builder().setAccount(Account(email, "com.google")).setScopes(listOf(Scope(SCOPE))).build()) } catch (_: Exception) { }
    }

    fun offlineBytes(email: String): Long = pins.sizeOf(email)

    /** Refuses a transfer while on mobile data when the user has not allowed that for Drive. */
    private fun gate() {
        if (allowMobileData()) return
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            throw StorageException(StorageException.Kind.OFFLINE, "Waiting for Wi-Fi. Mobile data is off for Google Drive transfers (Settings, Sync).")
        }
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive"
        private const val KEY = "drive.accounts"

        fun request(account: Account? = null): AuthorizationRequest =
            AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).apply { if (account != null) setAccount(account) }.build()

        /** A sentence for the person, from whatever Google's sign-in threw. The status code is kept in brackets so it can be looked up. */
        fun explain(e: Throwable): String {
            val text = e.message.orEmpty()
            val code = (e as? com.google.android.gms.common.api.ApiException)?.statusCode
            return explainCode(code, text)
        }

        /**
         * True when Google's sign-in failed only because the phone has no usable connection (Play services status NETWORK_ERROR 7,
         * INTERRUPTED 14, TIMEOUT 15, or the call was cut during an update 20 to 22; or an unreachable host). Pure and testable.
         */
        fun isNetworkFailure(code: Int?, text: String, cause: Throwable? = null): Boolean {
            if (code != null) return code in setOf(7, 14, 15, 20, 21, 22)
            var c: Throwable? = cause
            while (c != null) { if (c is java.io.IOException) return true; c = c.cause }
            val t = text.uppercase()
            return t.trimStart().startsWith("7:") || "NETWORK_ERROR" in t || "UNKNOWNHOST" in t || "TIMED OUT" in t || "UNABLE TO RESOLVE HOST" in t
        }

        /** Pure and testable: [code] is the Google Play services status code when there is one, [text] the exception message. */
        fun explainCode(code: Int?, text: String): String = when {
            isUnregistered(code, text) ->
                "Google Drive isn't set up for this build yet: Google doesn't know this app's package name and signing key, so it refuses every sign-in. " +
                    "The developer registers an OAuth client for this package name and key once in Google Cloud Console (the README explains how; Settings, About, Diagnostics lists both values). (code ${code ?: 10})"
            code == 7 || text.trimStart().startsWith("7:") || "NETWORK" in text.uppercase() -> "Couldn't reach Google. Check the connection and try again. (code 7)"
            code == 16 || code == 12501 || text.trimStart().startsWith("16:") || "CANCELED" in text.uppercase() -> "Sign-in was cancelled"
            code == 17 || text.trimStart().startsWith("17:") -> "Google Play services couldn't connect. Update Google Play services and try again. (code 17)"
            code != null -> "Google sign-in failed (code $code)" + if (text.isNotBlank()) ": $text" else ""
            text.isNotBlank() -> "Google sign-in failed: $text"
            else -> "Google sign-in failed"
        }

        /** Google answers "this app isn't registered" as code 10 (DEVELOPER_ERROR) or as code 8 with status UNREGISTERED_ON_API_CONSOLE. */
        fun isUnregistered(code: Int?, text: String): Boolean =
            code == 10 || "DEVELOPER_ERROR" in text || "UNREGISTERED_ON_API_CONSOLE" in text || text.trimStart().startsWith("10:")

        /** True for a message produced by [explainCode] for that case, so a screen can offer the setup help next to it. */
        fun needsSetup(message: String): Boolean = message.contains("isn't set up for this build yet")

        fun emailOf(result: AuthorizationResult): String? = try { result.toGoogleSignInAccount()?.email?.takeIf { it.contains('@') } } catch (_: Exception) { null }
    }
}

/**
 * Opens Google's consent screen from an activity and hands the chosen account back.
 *
 * Google's authorization answer carries an access token but, by Google's own documentation, **no information about the account**, so the
 * email is read from Drive itself (`about.get`, which the Drive scope allows). An earlier approach relied on the answer to name the account and always
 * stopped with "Google did not say which account was chosen".
 */
object DriveSignIn {
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor(com.personalserver.app.fm.SafeThreads.factory("uv-drive-signin"))
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Google's own account chooser, always shown. Without it Google silently answers with the account that was approved before, so a second
     * account could never be added. The chooser lists every Google account on the phone and has "Add another account" at the end.
     */
    fun chooserIntent(): android.content.Intent = com.google.android.gms.common.AccountPicker.newChooseAccountIntent(
        com.google.android.gms.common.AccountPicker.AccountChooserOptions.Builder()
            .setAllowableAccountsTypes(listOf("com.google"))
            .setAlwaysShowAccountPicker(true)
            .setTitleOverrideText("Choose a Google account for Drive")
            .build()
    )

    /** The address the chooser returned, or null when it was closed without a choice. */
    fun accountFrom(data: android.content.Intent?): String? = data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)?.trim()?.takeIf { it.contains('@') }

    /** Starts the approval for [account] (the one the person chose), or for whatever Google offers when [account] is null. */
    fun begin(activity: Activity, account: String?, launch: (android.content.IntentSender) -> Unit, onAccount: (String) -> Unit, onError: (String) -> Unit) {
        Diag.log("drive", "sign-in: asking Google for access")
        try {
            Identity.getAuthorizationClient(activity).authorize(DriveAccounts.request(account?.let { Account(it, "com.google") }))
                .addOnSuccessListener { result ->
                    val pending = result.pendingIntent
                    if (result.hasResolution() && pending != null) { Diag.log("drive", "sign-in: Google wants the person to approve"); launch(pending.intentSender) }
                    else { Diag.log("drive", "sign-in: access was already granted"); identify(result, account, onAccount, onError) }
                }
                .addOnFailureListener { fail(it, onError) }
        } catch (e: Exception) { fail(e, onError) }
    }

    fun finish(activity: Activity, data: android.content.Intent?, account: String?, onAccount: (String) -> Unit, onError: (String) -> Unit) {
        try {
            val result = Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)
            Diag.log("drive", "sign-in: the person answered Google's screen")
            identify(result, account, onAccount, onError)
        } catch (e: Exception) { fail(e, onError) }
    }

    private fun fail(e: Throwable, onError: (String) -> Unit) {
        val text = DriveAccounts.explain(e)
        Diag.log("drive", "sign-in failed: $text", e)
        onError(text)
    }

    /** Finds out which account was approved. Network work happens off the main thread; the answer is delivered on it. */
    private fun identify(result: AuthorizationResult, chosen: String?, onAccount: (String) -> Unit, onError: (String) -> Unit) {
        // The person chose the account in the chooser: that is the account (no need to ask Drive who it is).
        if (chosen != null) { Diag.log("drive", "sign-in: account chosen by the person"); onAccount(chosen); return }
        DriveAccounts.emailOf(result)?.let { Diag.log("drive", "sign-in: account named by Google"); onAccount(it); return }
        val token = result.accessToken
        if (token == null) { Diag.log("drive", "sign-in: Google gave no access token"); onError("Google didn't give access to Drive. Try again."); return }
        worker.execute {
            try {
                val email = com.personalserver.app.drive.DriveApi({ token }).about().email
                if (email.isBlank()) throw StorageException(StorageException.Kind.IO, "Drive did not name the account")
                Diag.log("drive", "sign-in: account read from Drive")
                main.post { onAccount(email) }
            } catch (e: Exception) {
                val text = (e as? StorageException)?.message ?: DriveAccounts.explain(e)
                Diag.log("drive", "sign-in: could not read the account from Drive: $text", e)
                main.post { onError("Google approved, but Drive said: $text") }
            }
        }
    }
}
