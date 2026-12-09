package com.example.universalviewer

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar

/**
 * Picture viewer.
 *
 * - One picture, or a collection: several pictures shared together, the pictures of a folder the user chose, or - once the
 *   user has allowed All files access - the other pictures beside the one that was opened. Android gives a viewer only the single
 *   file it was handed, so the folder is never read without that grant; the viewer asks once, never blocks, and works without it.
 * - Swipe sideways (when the picture is not zoomed past its edge), the arrow buttons, or the keyboard step through the
 *   collection; the counter shows where you are.
 * - Very large photos are decoded at a screen-friendly size first. Zooming in then decodes the visible part from the file
 *   at full resolution, so detail is real, not upscaled.
 * - Orientation comes from the platform decoder; the details dialog lists the EXIF facts that were found.
 */
class ImageViewerActivity : AppCompatActivity() {

    private companion object {
        const val MAX_DIMENSION = 4096
    }

    private var items: List<Uri> = emptyList()
    private var index = 0
    private var folderName: String? = null
    private lateinit var current: Uri
    private lateinit var currentName: String

    private lateinit var root: FrameLayout
    private lateinit var content: FrameLayout
    private lateinit var toolbar: Toolbar
    private var topBar: FrameLayout? = null
    private lateinit var dock: ViewerDock
    private lateinit var counterCell: ViewerDock.Cell
    private lateinit var zoomOutCell: ViewerDock.Cell
    private lateinit var zoomInCell: ViewerDock.Cell
    private lateinit var fitCell: ViewerDock.Cell
    private lateinit var bottomStack: LinearLayout
    private lateinit var siblingBanner: LinearLayout
    private var svgView: WebView? = null
    private var awaitingAccess = false
    private var siblingCheckedFor: Uri? = null
    private lateinit var prevButton: ImageButton
    private lateinit var nextButton: ImageButton
    private var barsVisible = true
    private var loadToken = 0

    private var zoomView: ZoomImageView? = null
    private var regionSource: AndroidRegionSource? = null
    private var imageWidth = 0
    private var imageHeight = 0
    private var exif: ImageFacts.Exif? = null

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) browseFolder(tree)
    }

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.installFinishOnBack(this)
        val first = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        val (shared, at) = ViewerRouter.collectionOf(intent)
        items = if (shared.isEmpty()) listOf(first) else shared
        index = at.coerceIn(0, items.size - 1)
        current = items[index]
        currentName = FileTypeDetector.getFileName(this, current) ?: "Image"

        ViewerUi.edgeToEdge(this)
        root = FrameLayout(this).apply { background = ViewerUi.appBackground(this@ImageViewerActivity) }
        setContentView(root)

        // The picture fills the whole screen; the top bar floats over a fade matched to the active theme.
        content = FrameLayout(this)
        root.addView(content, FrameLayout.LayoutParams(-1, -1))

        toolbar = ViewerUi.toolbar(
            this, currentName, dark = ViewerUtils.isDarkTheme(this),
            onBack = { finish() },
            onShare = { ViewerUtils.share(this, current, currentName) },
            onInfo = { ViewerUtils.showFileInfo(this, current, imageDetails()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, current, FileTypeDetector.mimeForName(currentName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, current, currentName) },
            menuProvider = { folderMenu() },
            subtitle = ViewerUtils.subtitleFor(this, current, currentName),
            transparent = true
        )
        topBar = FrameLayout(this).apply {
            background = ViewerUi.scrimBackground(this@ImageViewerActivity)
            addView(toolbar, FrameLayout.LayoutParams(-1, dp(56)))
        }
        ViewerUi.padForSystemBars(topBar!!, top = true, bottom = false)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        buildBottomBar()
        prevButton = ViewerUi.iconButton(this, R.drawable.ic_prev, "Previous image", 48, 24) { step(-1) }.apply {
            background = ViewerUi.ripple(this@ImageViewerActivity, ViewerUi.overlayBackground(this@ImageViewerActivity, 24), 24)
            visibility = View.GONE
        }
        nextButton = ViewerUi.iconButton(this, R.drawable.ic_next, "Next image", 48, 24) { step(1) }.apply {
            background = ViewerUi.ripple(this@ImageViewerActivity, ViewerUi.overlayBackground(this@ImageViewerActivity, 24), 24)
            visibility = View.GONE
        }
        root.addView(prevButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(12) })
        root.addView(nextButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(12) })

        show(index, 0)
        checkSiblings(manual = false)
    }

    // ---- Bottom bar and folder photos ------------------------------------------------------------------------

    private fun buildBottomBar() {
        val p = UvPalette.from(this)
        bottomStack = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(p.bar) }
        siblingBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@ImageViewerActivity, 16, raised = true)
            setPadding(dp(14), dp(4), dp(4), dp(4))
            visibility = View.GONE
        }
        siblingBanner.addView(TextView(this).apply {
            text = "See the other photos in this folder"
            textSize = 14f
            setTextColor(p.foreground)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        siblingBanner.addView(ViewerUi.pillButton(this, "Allow", primary = true) { requestSiblingAccess() }, LinearLayout.LayoutParams(-2, dp(36)))
        siblingBanner.addView(ViewerUi.iconButton(this, R.drawable.ic_close, "Not now", 40, 20) {
            ViewerStateStore.dismissSiblingPrompt(this); siblingBanner.visibility = View.GONE
        })
        bottomStack.addView(siblingBanner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(10), dp(8), dp(10), dp(4)) })

        dock = ViewerDock(this)
        counterCell = dock.label(minWidthDp = 56, caption = "Photo")
        counterCell.visibility = View.GONE
        zoomOutCell = dock.button(R.drawable.ic_zoom_out, "Zoom out", caption = "Zoom out") { zoomImage(1f / 1.5f) }
        zoomInCell = dock.button(R.drawable.ic_zoom_in, "Zoom in", caption = "Zoom in") { zoomImage(1.5f) }
        fitCell = dock.button(R.drawable.ic_fit_page, "Fit", caption = "Fit") { toggleFit() }
        dock.button(R.drawable.ic_rotate, "Rotate", caption = "Rotate") { rotate() }
        dock.button(R.drawable.ic_info, "Picture details", caption = "Details") { ViewerUtils.showFileInfo(this, current, imageDetails()) }
        bottomStack.addView(dock.view, LinearLayout.LayoutParams(-1, dp(60)))
        ViewerUi.padForSystemBars(bottomStack, top = false, bottom = true)
        root.addView(bottomStack, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    private fun zoomImage(factor: Float) {
        zoomView?.zoomBy(factor)
        svgView?.let { try { it.zoomBy(factor) } catch (_: Exception) { } }
    }

    private fun syncZoomCells() {
        val z = zoomView
        if (z != null) { dock.setEnabled(zoomOutCell, z.canZoomOut()); dock.setEnabled(zoomInCell, z.canZoomIn()) }
        else { dock.setEnabled(zoomOutCell, svgView != null); dock.setEnabled(zoomInCell, svgView != null) }
        val width = zoomView?.fitMode == ZoomImageView.Fit.WIDTH
        fitCell.setImageResource(if (width) R.drawable.ic_fit_width else R.drawable.ic_fit_page)
        fitCell.contentDescription = if (width) "Fit: width. Tap to fit the screen." else "Fit: screen. Tap to fit the width."
        dock.setEnabled(fitCell, zoomView != null)
    }

    private fun refreshCollectionChrome() {
        val multi = items.size > 1
        counterCell.visibility = if (multi) View.VISIBLE else View.GONE
        counterCell.setValue(CollectionPolicy.counter(index, items.size))
        counterCell.setCaption(folderName?.let { if (it.length > 9) it.take(8) + "…" else it } ?: "Photo")
        prevButton.visibility = if (multi && barsVisible) View.VISIBLE else View.GONE
        nextButton.visibility = prevButton.visibility
    }

    private fun folderMenu(): List<MenuAction> {
        val out = ArrayList<MenuAction>()
        val granted = SiblingFiles.hasAccess(this)
        if (items.size < 2) out += MenuAction("folder_photos", "Photos in this folder", R.drawable.ic_image,
            subtitle = if (granted) null else "Needs access to all files") { checkSiblings(manual = true) }
        out += MenuAction("choose_folder", "Choose a folder…", R.drawable.ic_folder_open) { folderPicker.launch(null) }
        return out
    }

    /** Looks for the other pictures beside the opened one. Silent unless [manual]; never blocks the picture. */
    private fun checkSiblings(manual: Boolean) {
        if (items.size > 1) return
        val opened = current
        val name = currentName
        if (!manual && siblingCheckedFor == opened) return
        siblingCheckedFor = opened
        Thread {
            val granted = SiblingFiles.hasAccess(this)
            if (granted) {
                val r = SiblingFiles.imagesAround(this, opened, name)
                runOnUiThread {
                    if (isDestroyed || current != opened) return@runOnUiThread
                    if (r != null) {
                        items = r.uris; index = r.position; folderName = r.folderLabel
                        siblingBanner.visibility = View.GONE
                        refreshCollectionChrome()
                        if (manual) Toast.makeText(this, "${r.uris.size} photos in this folder", Toast.LENGTH_SHORT).show()
                    } else if (manual) {
                        Toast.makeText(this, "No other pictures found next to this one", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                val resolvable = SiblingFiles.resolvePath(this, opened) != null
                runOnUiThread {
                    if (isDestroyed || current != opened) return@runOnUiThread
                    if (manual) { if (resolvable) requestSiblingAccess() else folderPicker.launch(null) }
                    else if (resolvable && ViewerStateStore.siblingPromptDismissals(this) < 2) siblingBanner.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun requestSiblingAccess() {
        if (SiblingFiles.needsSettingsPage()) {
            awaitingAccess = true
            try { startActivity(SiblingFiles.settingsIntent(this)) } catch (_: Exception) { awaitingAccess = false; Toast.makeText(this, "Couldn't open the settings page", Toast.LENGTH_LONG).show() }
        } else {
            @Suppress("DEPRECATION")
            androidx.core.app.ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 4711)
        }
    }

    override fun onResume() {
        super.onResume()
        if (awaitingAccess && SiblingFiles.hasAccess(this)) { awaitingAccess = false; siblingCheckedFor = null; checkSiblings(manual = true) }
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4711 && grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) { siblingCheckedFor = null; checkSiblings(manual = true) }
    }

    // ---- Navigation -------------------------------------------------------------------------------------

    private fun step(delta: Int) {
        if (items.size < 2) return
        val target = CollectionPolicy.wrap(index, delta, items.size)
        val width = content.width.takeIf { it > 0 } ?: dp(360)
        content.animate().translationX(-delta * width * 0.25f).alpha(0f).setDuration(110).withEndAction {
            show(target, delta)
            content.translationX = delta * width * 0.25f
            content.animate().translationX(0f).alpha(1f).setDuration(140).start()
        }.start()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN -> { step(1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP -> { step(-1); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun show(newIndex: Int, @Suppress("UNUSED_PARAMETER") direction: Int) {
        index = newIndex.coerceIn(0, items.size - 1)
        current = items[index]
        currentName = FileTypeDetector.getFileName(this, current) ?: "Image"
        loadToken++
        regionSource?.close(); regionSource = null
        zoomView = null
        exif = null
        imageWidth = 0; imageHeight = 0
        content.removeAllViews()
        toolbar.title = currentName
        toolbar.subtitle = ViewerUtils.subtitleFor(this, current, currentName)
        svgView = null
        refreshCollectionChrome()
        syncZoomCells()
        if (FileTypeDetector.extensionOf(currentName) == "svg") openSvg(content, current) else openRaster(content, current, currentName)
    }

    /** Lists the pictures in a folder the user picked and makes them the collection, starting at the current picture. */
    private fun browseFolder(tree: Uri) {
        val openedName = currentName
        Toast.makeText(this, "Reading folder…", Toast.LENGTH_SHORT).show()
        Thread {
            val names = ArrayList<String>()
            val uris = ArrayList<Uri>()
            var label: String? = null
            try {
                val rootId = DocumentsContract.getTreeDocumentId(tree)
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
                contentResolver.query(
                    children,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext() && names.size < 20_000) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                        names.add(name)
                        uris.add(DocumentsContract.buildDocumentUriUsingTree(tree, id))
                    }
                }
                label = rootId.substringAfterLast(':').substringAfterLast('/').ifEmpty { null }
            } catch (_: Exception) {
            }
            val arranged = CollectionPolicy.arrangeFolder(names, openedName) { FileClassifier.byName(it) == FileType.IMAGE }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (arranged.order.isEmpty()) {
                    Toast.makeText(this, "No pictures found in that folder", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val list = arranged.order.take(CollectionPolicy.MAX_ITEMS * 4).map { uris[it] }
                folderName = label
                if (arranged.currentPosition >= 0) {
                    items = list
                    show(arranged.currentPosition, 0)
                } else {
                    // The picture that was open isn't in that folder: keep it first and add the folder's pictures after it.
                    items = listOf(current) + list
                    show(0, 0)
                    Toast.makeText(this, "That folder doesn't contain this picture; showing it first", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ---- Controls -----------------------------------------------------------------------------------------

    private fun rotate() {
        zoomView?.rotateClockwise()
    }

    private fun toggleFit() {
        val view = zoomView ?: return
        val next = if (view.fitMode == ZoomImageView.Fit.SCREEN) ZoomImageView.Fit.WIDTH else ZoomImageView.Fit.SCREEN
        view.setFit(next)
        ViewerStateStore.saveImageFit(this, if (next == ZoomImageView.Fit.WIDTH) 1 else 0)
        syncZoomCells()
    }

    /** Tap the picture to hide or show the top bar and the collection controls. */
    private fun toggleBar() {
        val bar = topBar ?: return
        barsVisible = !barsVisible
        val multi = items.size > 1
        bar.animate().alpha(if (barsVisible) 1f else 0f).setDuration(160).withEndAction {
            bar.visibility = if (barsVisible) View.VISIBLE else View.GONE
        }.start()
        if (barsVisible) bar.visibility = View.VISIBLE
        val v = if (barsVisible && multi) View.VISIBLE else View.GONE
        prevButton.visibility = v; nextButton.visibility = v
        bottomStack.animate().alpha(if (barsVisible) 1f else 0f).setDuration(160).withEndAction {
            bottomStack.visibility = if (barsVisible) View.VISIBLE else View.GONE
        }.start()
        if (barsVisible) bottomStack.visibility = View.VISIBLE
    }

    private fun imageDetails(): String {
        val sizeText = ImageFacts.describe(imageWidth, imageHeight, exif, null)
        val position = if (items.size > 1) "Position\n${CollectionPolicy.counter(index, items.size)}" else ""
        return listOf(sizeText, position).filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private fun showFailure(container: FrameLayout, fileUri: Uri, fileName: String) {
        container.removeAllViews()
        container.addView(
            ViewerUi.errorScreen(this, "Couldn't open this image. It may be damaged or in a format this device can't decode.") {
                ViewerUtils.openWithAnotherApp(this, fileUri, FileTypeDetector.mimeForName(fileName))
            },
            FrameLayout.LayoutParams(-1, -1)
        )
    }

    // ---- Loading ------------------------------------------------------------------------------------------

    private fun openRaster(container: FrameLayout, fileUri: Uri, fileName: String) {
        val token = loadToken
        val imageView = ZoomImageView(this).apply {
            background = null
            contentDescription = "Image"
            setFit(if (ViewerStateStore.imageFit(this@ImageViewerActivity) == 1) ZoomImageView.Fit.WIDTH else ZoomImageView.Fit.SCREEN)
        }
        zoomView = imageView
        imageView.onZoomChanged = { syncZoomCells() }
        syncZoomCells()
        imageView.onSingleTap = { toggleBar() }
        imageView.onSwipe = { direction -> step(direction) }
        container.addView(imageView, FrameLayout.LayoutParams(-1, -1))

        Thread {
            try {
                var width = 0
                var height = 0
                var downsized = false
                val source = ImageDecoder.createSource(contentResolver, fileUri)
                val drawable = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    width = info.size.width
                    height = info.size.height
                    if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
                        val ratio = minOf(MAX_DIMENSION.toFloat() / width, MAX_DIMENSION.toFloat() / height)
                        decoder.setTargetSize((width * ratio).toInt().coerceAtLeast(1), (height * ratio).toInt().coerceAtLeast(1))
                        downsized = true
                    }
                }
                val facts = AndroidExif.read(this, fileUri)
                // Full-resolution detail only for pictures that were shrunk, only for formats the region decoder reads,
                // and only when the stored pixels are already upright.
                val region = if (downsized && drawable is BitmapDrawable && AndroidRegionSource.supports(fileName) &&
                    !ImageFacts.needsOrientation(facts?.orientation ?: 0)) AndroidRegionSource.open(this, fileUri) else null
                runOnUiThread {
                    if (token != loadToken || isDestroyed) { region?.close(); return@runOnUiThread }
                    imageWidth = width; imageHeight = height; exif = facts
                    regionSource = region
                    imageView.setImageDrawable(drawable)
                    imageView.detailSource = region
                    if (drawable is AnimatedImageDrawable) drawable.start()
                }
            } catch (_: Throwable) {
                // Throwable on purpose: a huge image can fail with OutOfMemoryError rather than an exception.
                runOnUiThread { if (token == loadToken && !isDestroyed) showFailure(container, fileUri, fileName) }
            }
        }.start()
    }

    private fun openSvg(container: FrameLayout, fileUri: Uri) {
        val token = loadToken
        val webView = WebView(this).apply {
            setBackgroundColor(UvPalette.from(this@ImageViewerActivity).background)
            settings.javaScriptEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.blockNetworkLoads = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webViewClient = WebViewClient()
        }
        svgView = webView
        syncZoomCells()
        container.addView(webView, FrameLayout.LayoutParams(-1, -1))
        Thread {
            val text = try {
                contentResolver.openInputStream(fileUri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            } catch (_: Exception) { null }
            runOnUiThread {
                if (token != loadToken || isDestroyed) return@runOnUiThread
                if (text != null) {
                    webView.loadDataWithBaseURL("about:blank", text, "image/svg+xml", "UTF-8", null)
                } else {
                    webView.loadData("<h3 style='color:white'>Couldn't open SVG</h3>", "text/html", "UTF-8")
                }
            }
        }.start()
    }

    override fun onDestroy() {
        loadToken++
        regionSource?.close()
        regionSource = null
        super.onDestroy()
    }
}
