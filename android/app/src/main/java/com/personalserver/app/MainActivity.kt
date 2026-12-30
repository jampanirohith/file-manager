package com.personalserver.app

import androidx.appcompat.app.AppCompatActivity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * The only externally advertised activity. It receives Open-with (VIEW) and Share (SEND, SEND_MULTIPLE) Intents, works out which
 * viewer each file needs, forwards each file to its viewer and finishes, so it never stays on screen and never disturbs the calling
 * app's task. There is intentionally no MAIN/LAUNCHER filter.
 *
 * Everything that can touch a content provider (display name, MIME type, header probe, persistable grants) runs on a worker thread.
 * Each Intent takes a new [GenerationToken] number; a result is only acted on when its number is still current, so a slow provider
 * can never open a viewer after the user left, rotated, or sent a newer Intent. While a slow provider is answering, a quiet
 * "Opening…" screen with Cancel appears after a short delay; fast opens never flash it.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PersonalServerOpen"
        private const val MAX_FILES_PER_SHARE = 10
        private const val SLOW_ROUTE_MS = 400L
    }

    private val generation = GenerationToken()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker by lazy { Executors.newSingleThreadExecutor { Thread(it, "uv-route") } }
    private var showLoadingRunnable: Runnable? = null

    /** What the worker decided: the viewers to start, a notice to show, and the first failure, if any. */
    private class Plan(val launches: List<Intent>, val note: String?, val firstUri: Uri?, val failure: Throwable?, val apk: Uri? = null, val apkName: String? = null)

    /** True while an app package waits for the person to switch on "Allow from this source"; the install continues when Settings closes. */
    private var waitingForInstallSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            // Best-effort expiry of temporary files; never touches files the user saved.
            Thread({
                runCatching { SharedTextStore.cleanupExpired(applicationContext) }
                runCatching { ShareCache.cleanup(applicationContext) }
                runCatching { TempFileManager.cleanup(applicationContext) }
            }, "uv-cleanup").apply { isDaemon = true }.start()
        }
        // Also after a recreate (rotation while "Opening…" or an error was showing): the original Intent is still ours to act on.
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (waitingForInstallSwitch) {
            waitingForInstallSwitch = false
            ApkInstaller.resumePending(this) { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        generation.invalidate()
        cancelLoadingScreen()
        worker.shutdown()
        super.onDestroy()
    }

    // ---- Routing -----------------------------------------------------------------------------------------

    private fun handleIncomingIntent(incoming: Intent) {
        val token = generation.next()
        cancelLoadingScreen()
        Log.i(TAG, "Incoming action=${incoming.action}, type=${incoming.type}, data=${Redact.uri(incoming.data)}, " +
            "flags=0x${incoming.flags.toString(16)}, clipItems=${incoming.clipData?.itemCount ?: 0}")

        val uris = ViewerRouter.allUris(incoming)
        if (uris.isEmpty()) {
            val sharedText = sharedTextOf(incoming)
            if (sharedText != null) {
                saveSharedTextAndOpen(token, incoming, sharedText)
            } else {
                Log.e(TAG, "No URI or text could be extracted from the incoming Intent. ${describe(incoming)}")
                showProblem(
                    title = "Nothing to open",
                    message = "Android started Personal Server without a file or any text.",
                    incoming = incoming, firstUri = null, retry = false, details = describe(incoming)
                )
            }
            return
        }

        scheduleLoadingScreen(token)
        worker.execute {
            val plan = try {
                plan(incoming, uris)
            } catch (e: Exception) {
                Log.e(TAG, "Routing failed: ${Redact.error(e)}")
                Plan(emptyList(), null, uris.firstOrNull(), e)
            }
            runOnUiThread { deliver(token, incoming, plan) }
        }
    }

    /** Worker thread. Decides what to start; touches providers but never the UI. */
    private fun plan(incoming: Intent, uris: List<Uri>): Plan {
        // An app package is never shown here: it goes straight to the phone's installer.
        if (incoming.action == Intent.ACTION_VIEW || uris.size == 1) {
            val name = FileTypeDetector.getFileName(this, uris.first())
            if (ApkInstaller.isPackage(name, incoming.type)) return Plan(emptyList(), null, uris.first(), null, apk = uris.first(), apkName = name ?: "app.apk")
        }
        // Several pictures (or several videos) shared together are one collection to step through, not a pile of windows.
        // A VIEW that Personal Server sent itself (through Android's "Open with") lists the folder's neighbours in ClipData in order:
        // keep that order, whatever the other items are, so the viewer starts on the tapped file at the right place.
        val ordered = if (incoming.action == Intent.ACTION_VIEW && (incoming.clipData?.itemCount ?: 0) > 1) {
            ViewerRouter.collectionOf(incoming).first.ifEmpty { uris }
        } else uris
        if (ordered.size > 1) collectionPlan(incoming, ordered)?.let { return it }

        val handled = uris.take(MAX_FILES_PER_SHARE)
        val launches = ArrayList<Intent>()
        var failure: Throwable? = null
        for (uri in handled) {
            try {
                launches += routeOne(incoming, uri)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to route ${Redact.uri(uri)}: ${Redact.error(e)}")
                if (failure == null) failure = e
            }
        }
        return Plan(launches, RouteNotes.forFiles(uris.size, launches.size, MAX_FILES_PER_SHARE), handled.firstOrNull(), failure)
    }

    private fun collectionPlan(incoming: Intent, uris: List<Uri>): Plan? {
        val limited = uris.take(CollectionPolicy.MAX_ITEMS)
        // Names alone decide here (no content probing per file); anything unrecognised keeps the one-window-per-file behaviour.
        val types = limited.map { u -> FileTypeDetector.getFileName(this, u)?.let { FileClassifier.byName(it) } }
        val kind = CollectionPolicy.collectionKind(types) ?: return null
        val type = if (kind == CollectionPolicy.Kind.IMAGE) FileType.IMAGE else FileType.VIDEO
        return try {
            limited.forEach { ViewerRouter.tryPersist(this, incoming, it) }
            val start = incoming.data?.let { limited.indexOf(it) }?.takeIf { it >= 0 } ?: 0
            Plan(listOf(ViewerRouter.forwardCollectionIntent(this, limited, start, type)),
                RouteNotes.forCollection(limited.size, uris.size), limited.firstOrNull(), null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open collection: ${Redact.error(e)}")
            null // fall back to one window per file
        }
    }

    private fun routeOne(incoming: Intent, uri: Uri): Intent {
        ViewerRouter.tryPersist(this, incoming, uri)
        val routed = ViewerOpenCoordinator.route(this, uri, incoming.type)
        Log.i(TAG, "Routing name=${Redact.name(routed.name)}, detected=${routed.type}, source=${routed.sourceKind}, " +
            "probeMs=${routed.probeMs}, uri=${Redact.uri(uri)}")
        return routed.intent
    }

    /** Main thread. Starts the planned viewers, unless this result is stale. */
    private fun deliver(token: Int, incoming: Intent, plan: Plan) {
        if (!generation.isCurrent(token) || isFinishing || isDestroyed) return
        cancelLoadingScreen()
        plan.apk?.let { uri ->
            ApkInstaller.openUri(this, uri, plan.apkName ?: "app.apk") { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            if (ApkInstaller.isWaiting()) waitingForInstallSwitch = true else finish()
            return
        }
        var opened = 0
        var failure = plan.failure
        for (launch in plan.launches) {
            try {
                startActivity(launch)
                opened++
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start a viewer: ${Redact.error(e)}")
                if (failure == null) failure = e
            }
        }
        if (opened == 0) {
            showProblem(
                title = "Couldn't open this file",
                message = "Personal Server received the file but couldn't start a viewer for it.",
                incoming = incoming, firstUri = plan.firstUri, retry = true,
                details = describe(incoming) + failure?.let { "\nError: ${Redact.error(it)}" }.orEmpty()
            )
            return
        }
        plan.note?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        finish()
    }

    // ---- Shared text -------------------------------------------------------------------------------------

    /** EXTRA_TEXT, or plain text taken out of EXTRA_HTML_TEXT. Shared HTML is never rendered or executed. */
    private fun sharedTextOf(incoming: Intent): Pair<String, String?>? {
        if (incoming.action != Intent.ACTION_SEND) return null
        val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT) ?: incoming.getStringExtra(Intent.EXTRA_TITLE)
        val text = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
        if (text != null) return text to subject
        val html = incoming.getStringExtra(Intent.EXTRA_HTML_TEXT)?.takeIf { it.isNotBlank() } ?: return null
        val plain = android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
        return if (plain.isBlank()) null else plain to subject
    }

    private fun saveSharedTextAndOpen(token: Int, incoming: Intent, shared: Pair<String, String?>) {
        val (text, subject) = shared
        worker.execute {
            try {
                val saved = SharedTextStore.save(applicationContext, text, subject)
                runOnUiThread {
                    if (!generation.isCurrent(token) || isFinishing || isDestroyed) return@runOnUiThread
                    try {
                        startActivity(ViewerRouter.forwardIntent(this, saved.uri, saved.displayName, FileType.TEXT))
                        if (!saved.savedToDownloads) {
                            Toast.makeText(this, "Couldn't write to Downloads; showing a private copy", Toast.LENGTH_LONG).show()
                        }
                        finish()
                    } catch (e: Exception) {
                        Log.e(TAG, "Shared text saved but could not be opened: ${Redact.error(e)}")
                        showProblem("Couldn't open the shared text", "The text was saved, but its viewer could not be started.",
                            incoming, saved.uri, retry = true, details = "Error: ${Redact.error(e)}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save shared text: ${Redact.error(e)}")
                runOnUiThread {
                    if (!generation.isCurrent(token) || isFinishing || isDestroyed) return@runOnUiThread
                    showProblem("Couldn't save the shared text", "Personal Server could not write the text to a file.",
                        incoming, null, retry = true, details = "Error: ${Redact.error(e)}")
                }
            }
        }
    }

    // ---- Screens -----------------------------------------------------------------------------------------

    private fun scheduleLoadingScreen(token: Int) {
        val show = Runnable {
            if (generation.isCurrent(token) && !isFinishing && !isDestroyed) showLoading()
        }
        showLoadingRunnable = show
        mainHandler.postDelayed(show, SLOW_ROUTE_MS)
    }

    private fun cancelLoadingScreen() {
        showLoadingRunnable?.let { mainHandler.removeCallbacks(it) }
        showLoadingRunnable = null
    }

    private fun showLoading() {
        ViewerUi.edgeToEdge(this)
        val frame = FrameLayout(this).apply { background = ViewerUi.appBackground(this@MainActivity) }
        frame.addView(ViewerUi.loadingScreen(this, "Opening…"), FrameLayout.LayoutParams(-1, -1))
        frame.addView(ViewerUi.textButton(this, "Cancel") { generation.invalidate(); finish() },
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = ViewerUtils.dp(this@MainActivity, 32) })
        ViewerUi.padForSystemBars(frame)
        setContentView(frame)
    }

    /** Only shown for invalid/open-failure cases; this is not a normal app home screen. */
    private fun showProblem(title: String, message: String, incoming: Intent, firstUri: Uri?, retry: Boolean, details: String) {
        ViewerUi.edgeToEdge(this)
        val actions = ArrayList<ViewerUi.ProblemAction>()
        if (retry) actions += ViewerUi.ProblemAction("Try again", primary = true) { handleIncomingIntent(incoming) }
        if (firstUri != null) {
            actions += ViewerUi.ProblemAction("Open with another app", primary = !retry) {
                ViewerUtils.openWithAnotherApp(this, firstUri, incoming.type ?: FileTypeDetector.mimeForName(
                    FileTypeDetector.getFileName(this, firstUri).orEmpty()))
            }
        }
        actions += ViewerUi.ProblemAction("Close", primary = false) { finish() }
        val screen = ViewerUi.problemScreen(this, title, message, actions, details)
        ViewerUi.padForSystemBars(screen)
        setContentView(screen)
    }

    private fun describe(incoming: Intent): String = buildString {
        appendLine("Action: ${incoming.action}")
        appendLine("MIME type: ${incoming.type}")
        appendLine("Data: ${Redact.uri(incoming.data)}")
        appendLine("ClipData items: ${incoming.clipData?.itemCount ?: 0}")
        appendLine("Extras: ${incoming.extras?.keySet()?.joinToString().orEmpty()}")
        append("Flags: 0x${incoming.flags.toString(16)}")
    }
}
