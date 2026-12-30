package com.personalserver.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.personalserver.app.util.BoundedRead

/**
 * Picture viewer.
 *
 * - One picture, or a collection: several pictures shared together, the pictures of a folder the user chose, or - once the
 *   user has allowed All files access - the other pictures beside the one that was opened. Android gives a viewer only the single
 *   file it was handed, so the folder is never read without that grant; the viewer asks once, never blocks, and works without it.
 * - Swipe sideways (when the picture is not zoomed past its edge) or use the keyboard to step through the collection. The picture
 *   follows the finger and settles on the next one; there are no permanent arrow buttons. The counter in the top bar shows where you are.
 * - Drag the whole picture down to close it.
 * - Very large photos are decoded at a screen-friendly size first. Zooming in then decodes the visible part from the file
 *   at full resolution, so detail is real, not upscaled.
 * - Orientation comes from the platform decoder; the details dialog lists the EXIF facts that were found.
 * - A picture appears at once: a small version first, the version made for the screen a moment later, and the real pixels on zoom.
 * - The bottom bar has Share, Delete, Details and More; More holds Move, Rename, Set as wallpaper and Details, nothing else.
 */
class ImageViewerActivity : AppCompatActivity() {

    private companion object {
        const val MAX_DIMENSION = 4096
    }

    /** Two decoders at most, so a quick run of swipes cannot start a dozen 50 MB decodes at once; stale ones return early. */
    private val decoders = java.util.concurrent.Executors.newFixedThreadPool(2) { r -> Thread(r, "uv-image-decode").apply { isDaemon = true } }

    /** The longest edge the version made for the screen is decoded at (see [ImageDecodePlan.fullLimit]). */
    private fun screenDecodeLimit(regionAvailable: Boolean): Int {
        val m = resources.displayMetrics
        return ImageDecodePlan.fullLimit(maxOf(m.widthPixels, m.heightPixels), regionAvailable)
    }

    /** The name of a picture without asking the provider when the address is one this app made (its last segment is the file name). */
    private fun nameOf(uri: Uri): String {
        if (uri.scheme == "content" && uri.authority == "$packageName.fileprovider") uri.lastPathSegment?.takeIf { it.isNotBlank() }?.let { return it }
        return FileTypeDetector.getFileName(this, uri) ?: "Image"
    }

    /**
     * Quick previews of the pictures on either side of the one on screen, decoded at screen size by their own thread, so a swipe can
     * slide the next picture in beside the finger and a page turn shows a picture at once instead of a blank that fades in later.
     */
    private val previews = object : android.util.LruCache<Uri, Bitmap>(previewBudget()) {
        override fun sizeOf(key: Uri, value: Bitmap): Int = (value.width * value.height * 4).coerceAtLeast(1)
    }
    private val prefetcher = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "uv-image-prefetch").apply { isDaemon = true } }
    private val prefetching = HashSet<Uri>()
    @Volatile private var near: Set<Uri> = emptySet()

    private fun previewBudget(): Int = minOf(Runtime.getRuntime().maxMemory() / 10, 48L * 1024 * 1024).toInt().coerceAtLeast(16 * 1024 * 1024)

    private fun previewLimit(): Int {
        val m = resources.displayMetrics
        return maxOf(m.widthPixels, m.heightPixels).coerceIn(1024, 2048)
    }

    /** The picture beside the one on screen while a page turn is under way. */
    private lateinit var peek: ImageView
    private var peekIndex = -1
    private var settling = false

    private var items: List<Uri> = emptyList()
    private var index = 0
    private var folderName: String? = null
    private lateinit var current: Uri
    private lateinit var currentName: String

    private lateinit var root: FrameLayout
    private lateinit var content: FrameLayout
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var moreButton: View
    private var topBar: FrameLayout? = null
    private var bottomBar: LinearLayout? = null
        private lateinit var siblingHost: FrameLayout
    private lateinit var siblingBanner: LinearLayout
    private lateinit var hint: HintPill
    private var siblingOffered = false
    private var svgView: WebView? = null
    private var awaitingAccess = false
    private var siblingCheckedFor: Uri? = null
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
        currentName = nameOf(current)

        ViewerUi.edgeToEdge(this)
        root = FrameLayout(this).apply { background = ViewerUi.appBackground(this@ImageViewerActivity) }
        setContentView(root)

        // The picture fills the whole screen; the top bar floats over a fade matched to the active theme.
        content = FrameLayout(this)
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        peek = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(peek, FrameLayout.LayoutParams(-1, -1))

        buildChrome()

        hint = HintPill(root, bottomMarginDp = 96)
        buildSiblingBanner()

        show(index, 0)
        checkSiblings(manual = false)
    }

    /**
     * The controls float over the picture: a round back button with the name at the top, and at the bottom Share, Delete, Details and More
     * (like the Photos app of a phone). Tap the picture and the controls fade away together with the system bars.
     */
    private fun buildChrome() {
        val p = UvPalette.from(this)
        val back = ViewerUi.glassIconButton(this, R.drawable.ic_back, "Back", 44, 22) { BackPolicy.up(this) }
        titleView = TextView(this).apply {
            text = currentName
            textSize = 16f
            setTextColor(p.foreground)
            typeface = com.personalserver.app.UvFont.medium
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        subtitleView = TextView(this).apply {
            text = subtitleLine()
            textSize = 12.5f
            setTextColor(p.secondary)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView, LinearLayout.LayoutParams(-1, -2))
            addView(subtitleView, LinearLayout.LayoutParams(-1, -2))
        }
        topBar = FrameLayout(this).apply {
            background = ViewerUi.scrimBackground(this@ImageViewerActivity, 0xB0)
            clipChildren = false
            setPadding(0, 0, 0, dp(28))
            addView(back, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.TOP).apply { setMargins(dp(12), dp(10), 0, 0) })
            addView(titles, FrameLayout.LayoutParams(-1, dp(44), Gravity.TOP).apply { setMargins(dp(68), dp(10), dp(24), 0) })
        }
        titles.gravity = Gravity.CENTER_VERTICAL
        ViewerUi.padForSystemBars(topBar!!, top = true, bottom = false)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // The bottom bar: four equal buttons, an icon over a short word each. More opens a menu of exactly four rows.
        fun action(icon: Int, label: String, onClick: (View) -> Unit): View = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ViewerUi.ripple(this@ImageViewerActivity, null, 16)
            isClickable = true; isFocusable = true
            contentDescription = label
            addView(ImageView(this@ImageViewerActivity).apply {
                setImageDrawable(ViewerUi.icon(this@ImageViewerActivity, icon, p.foreground))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(TextView(this@ImageViewerActivity).apply { text = label; textSize = 11.5f; setTextColor(p.foreground); maxLines = 1 },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
            setOnClickListener { onClick(this) }
        }
        moreButton = action(R.drawable.ic_more, "More") { showMoreMenu(it) }
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ViewerUi.scrimBackground(this@ImageViewerActivity, 0xC0, bottomUp = true)
            setPadding(dp(8), dp(22), dp(8), dp(6))
            addView(action(R.drawable.ic_share, "Share") { ViewerUtils.share(this@ImageViewerActivity, current, currentName) }, LinearLayout.LayoutParams(0, dp(56), 1f))
            addView(action(R.drawable.ic_delete, "Delete") { deleteCurrent() }, LinearLayout.LayoutParams(0, dp(56), 1f))
            addView(action(R.drawable.ic_info, "Details") { showDetails() }, LinearLayout.LayoutParams(0, dp(56), 1f))
            addView(moreButton, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        ViewerUi.padForSystemBars(bottomBar!!, top = false, bottom = true)
        root.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    // ---- Menu, collection chrome and folder photos -------------------------------------------------------------

    /** "3 / 12 · 2.4 MB · Today": the position in the collection leads, so there is no separate counter on screen. */
    private fun subtitleLine(): String {
        val base = ViewerUtils.subtitleFor(this, current, currentName)
        return if (items.size > 1) "${CollectionPolicy.counter(index, items.size)} · $base" else base
    }

    /**
     * The offer to read the other photos in this folder. It floats over the picture (never a bar), appears only while the
     * controls are shown, and goes away for good when dismissed twice.
     */
    private fun buildSiblingBanner() {
        val p = UvPalette.from(this)
        siblingBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@ImageViewerActivity, 16, raised = true)
            elevation = dp(4).toFloat()
            setPadding(dp(16), dp(4), dp(4), dp(4))
        }
        siblingBanner.addView(TextView(this).apply {
            text = "See the other photos in this folder"
            textSize = 14f
            setTextColor(p.foreground)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        siblingBanner.addView(ViewerUi.pillButton(this, "Allow", primary = true) { requestSiblingAccess() }, LinearLayout.LayoutParams(-2, dp(44)))
        siblingBanner.addView(ViewerUi.iconButton(this, R.drawable.ic_close, "Not now", 48, 20) {
            ViewerStateStore.dismissSiblingPrompt(this)
            siblingOffered = false
            syncSiblingBanner()
        })
        siblingHost = FrameLayout(this)
        siblingHost.addView(siblingBanner, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(88) })
        // The banner is as wide as the window (not the screen), so a floating or split window never clips it.
        siblingHost.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = minOf(right - left - dp(24), dp(480)).coerceAtLeast(dp(200))
            val lp = siblingBanner.layoutParams
            if (lp.width != width) { lp.width = width; siblingBanner.layoutParams = lp }
        }
        ViewerUi.padForSystemBars(siblingHost, top = false, bottom = true)
        root.addView(siblingHost, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        syncSiblingBanner()
    }

    private fun syncSiblingBanner() {
        val show = siblingOffered && barsVisible
        siblingBanner.visibility = if (show) View.VISIBLE else View.GONE
        siblingHost.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** Zoom has no on-screen buttons (pinch and double-tap do it); assistive services get the same actions by name instead. */
    private fun installZoomActions(view: View) {
        androidx.core.view.ViewCompat.addAccessibilityAction(view, "Zoom in") { _, _ -> zoomImage(1.5f); true }
        androidx.core.view.ViewCompat.addAccessibilityAction(view, "Zoom out") { _, _ -> zoomImage(1f / 1.5f); true }
    }

    private fun zoomImage(factor: Float) {
        zoomView?.zoomBy(factor)
        svgView?.let { try { it.zoomBy(factor) } catch (_: Exception) { } }
    }

    private fun refreshCollectionChrome() {
        subtitleView.text = subtitleLine()
        zoomView?.pagingEnabled = items.size > 1
    }

    // ---- The bottom bar's actions -------------------------------------------------------------------------

    /** More: exactly Move, Rename, Set as wallpaper and Details (no favourite, no editing). It opens above the bar. */
    private fun showMoreMenu(anchor: View) {
        val rows = listOf(
            MenuAction("move", "Move", R.drawable.ic_move, MenuGroup.FILE) { moveCurrent() },
            MenuAction("rename", "Rename", R.drawable.ic_rename, MenuGroup.FILE) { renameCurrent() },
            MenuAction("wallpaper", "Set as wallpaper", R.drawable.ic_wallpaper, MenuGroup.FILE, enabled = zoomView != null) { chooseWallpaper() },
            MenuAction("details", "Details", R.drawable.ic_info, MenuGroup.FILE) { showDetails() }
        )
        ViewerUi.showMenu(this, anchor, rows, clear = bottomBar)
    }

    /** What happens with the file on screen: it must be a real file of this phone's storage, found off the main thread. */
    private fun withFile(then: (java.io.File) -> Unit) {
        val shown = current
        Thread({
            val file = MediaActions.fileOf(this, shown)
            runOnUiThread {
                if (isFinishing || isDestroyed || current != shown) return@runOnUiThread
                if (file == null) Toast.makeText(this, "This picture can't be changed from here", Toast.LENGTH_SHORT).show() else then(file)
            }
        }, "ps-file").start()
    }

    private fun deleteCurrent() = withFile { file -> MediaActions.delete(this, file) { removeCurrent() } }

    private fun moveCurrent() = withFile { file -> MediaActions.move(this, file) { removeCurrent() } }

    private fun renameCurrent() = withFile { file ->
        MediaActions.rename(this, file) { renamed ->
            // The picture stays where it is in the collection; only its address and name change.
            val list = items.toMutableList()
            val uri = ViewerOpenCoordinator.uriFor(this, renamed)
            list[index] = uri
            items = list
            show(index, 0)
        }
    }

    /** The picture on screen is gone from the collection (deleted or moved): show the next one, or the one before, or close when it was the last. */
    private fun removeCurrent() {
        val list = items.toMutableList()
        if (list.size <= 1) { finish(); return }
        list.removeAt(index)
        items = list
        show(index.coerceAtMost(list.size - 1), 0)
    }

    /** Name, where it is, size, date, resolution and what the camera recorded. */
    private fun showDetails() {
        val shown = current
        val name = currentName
        val facts = ImageFacts.rows(imageWidth, imageHeight, exif)
        val position = if (items.size > 1) CollectionPolicy.counter(index, items.size) else null
        Thread({
            val file = MediaActions.fileOf(this, shown)
            val size = file?.length() ?: (try { FileTypeDetector.getSize(this, shown) } catch (_: Exception) { null }) ?: -1L
            val rows = ArrayList<Pair<String, String>>()
            rows += "Name" to name
            if (file != null) rows += "Location" to (file.parent ?: "")
            if (size >= 0) rows += "Size" to ViewerUtils.formatSize(size)
            val modified = file?.lastModified() ?: 0L
            if (modified > 0) rows += "Modified" to java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(modified))
            rows += facts
            if (position != null) rows += "Position" to position
            runOnUiThread { if (!isFinishing && !isDestroyed) com.personalserver.app.fm.FmDialogs.details(this, "Details", rows) }
        }, "ps-details").start()
    }

    /** Asks where the picture goes, then sets it (or opens the phone's own wallpaper screen to crop it first). */
    private fun chooseWallpaper() {
        val picture = current
        val name = currentName
        ViewerUi.showChoiceDialog(
            this, "Set as wallpaper",
            listOf(
                ViewerUi.ChoiceOption(WallpaperSetter.Where.HOME.label, R.drawable.ic_wallpaper),
                ViewerUi.ChoiceOption(WallpaperSetter.Where.LOCK.label, R.drawable.ic_lock),
                ViewerUi.ChoiceOption(WallpaperSetter.Where.BOTH.label, R.drawable.ic_wallpaper),
                ViewerUi.ChoiceOption("Crop and preview…", R.drawable.ic_aspect, "Opens your phone's wallpaper screen")
            ),
            -1
        ) { i ->
            if (i == 3) {
                val mime = FileTypeDetector.mimeForName(name).takeIf { it.startsWith("image/") } ?: "image/jpeg"
                try {
                    startActivity(Intent.createChooser(WallpaperSetter.attachIntent(picture, mime), "Set picture as").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: Exception) {
                    Toast.makeText(this, "No app on this phone can set a wallpaper from here", Toast.LENGTH_LONG).show()
                }
            } else {
                val where = WallpaperSetter.Where.values()[i]
                Toast.makeText(this, "Setting wallpaper…", Toast.LENGTH_SHORT).show()
                Thread({
                    val result = WallpaperSetter.apply(applicationContext, picture, where)
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        Toast.makeText(this, when (result) {
                            WallpaperSetter.Result.Done -> "Wallpaper set: ${where.label.lowercase()}"
                            WallpaperSetter.Result.NotAllowed -> "This phone doesn't allow the wallpaper to be changed from here"
                            is WallpaperSetter.Result.Failed -> "Couldn't set the wallpaper: ${result.reason}"
                        }, Toast.LENGTH_LONG).show()
                    }
                }, "uv-wallpaper").start()
            }
        }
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
                        siblingOffered = false
                        syncSiblingBanner()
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
                    else if (resolvable && ViewerStateStore.siblingPromptDismissals(this) < 2) { siblingOffered = true; syncSiblingBanner() }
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

    private fun canStep(delta: Int) = index + delta in items.indices

    /** Keyboard / assistive step to the neighbouring picture. At either end of the collection the picture just nudges. */
    private fun step(delta: Int) {
        if (items.size < 2 || settling) return
        if (!canStep(delta)) { nudge(delta); return }
        settle(index + delta, delta)
    }

    /** The picture leans toward [delta] and settles back: "there is nothing further that way". */
    private fun nudge(delta: Int) {
        content.animate().cancel()
        content.animate().translationX(-delta * dp(28).toFloat()).setDuration(90).withEndAction {
            content.animate().translationX(0f).alpha(1f).setDuration(260).setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).start()
        }.start()
    }

    private fun pageWidth(): Int = content.width.takeIf { it > 0 } ?: dp(360)

    /** How far a page travels to replace the one beside it: the window width plus a thin gap, like a real pager. */
    private fun pageTravel(): Float = (pageWidth() + dp(14)).toFloat()

    private val pageEase = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)

    /** Shows the preview of picture [target] in the page beside the current one (an empty page when it isn't decoded yet). */
    private fun preparePeek(target: Int) {
        if (peekIndex == target) return
        peekIndex = target
        peek.setImageBitmap(items.getOrNull(target)?.let { previews.get(it) })
        peek.visibility = View.VISIBLE
        prefetchNeighbours()
    }

    private fun hidePeek() {
        peek.animate().cancel()
        peek.visibility = View.GONE
        peek.setImageDrawable(null)
        peekIndex = -1
    }

    /**
     * Two pages side by side, the way a pager works: the picture on screen and its neighbour move together with the finger (1:1, no
     * dimming or scaling, which is what made the old transition feel like a fade). Where there is no neighbour the picture resists.
     */
    private fun onPageDrag(dx: Float) {
        if (settling) return
        content.animate().cancel()
        peek.animate().cancel()
        val delta = if (dx < 0) 1 else -1
        if (canStep(delta)) {
            preparePeek(index + delta)
            content.translationX = dx
            peek.translationX = dx + delta * pageTravel()
        } else {
            if (peekIndex >= 0) hidePeek()
            content.translationX = dx * 0.25f
        }
    }

    private fun onPageRelease(dx: Float, vx: Float) {
        if (settling) return
        val delta = if (dx < 0) 1 else -1
        val flung = kotlin.math.abs(vx) > 900f && (vx < 0) == (dx < 0)
        val far = kotlin.math.abs(dx) > pageWidth() * 0.22f
        if (dx != 0f && canStep(delta) && (far || flung)) settle(index + delta, delta) else bounceBack()
    }

    /** Both pages glide the rest of the way; the neighbour becomes the current picture only when it has arrived. */
    private fun settle(target: Int, delta: Int) {
        val travel = pageTravel()
        settling = true
        content.animate().cancel()
        if (peekIndex != target) {
            preparePeek(target)
            peek.translationX = content.translationX + delta * travel
        }
        val remaining = kotlin.math.abs(content.translationX + delta * travel)
        val duration = (remaining / travel * 260f).toLong().coerceIn(140L, 260L)
        peek.animate().translationX(0f).setDuration(duration).setInterpolator(pageEase).start()
        content.animate().translationX(-delta * travel).setDuration(duration).setInterpolator(pageEase).withEndAction {
            content.translationX = 0f
            show(target, delta)
            hidePeek()
            settling = false
        }.start()
    }

    private fun bounceBack() {
        val side = peekIndex - index
        settling = true
        peek.animate().cancel()
        if (peekIndex >= 0) peek.animate().translationX(side * pageTravel()).setDuration(240).setInterpolator(pageEase).start()
        content.animate().cancel()
        content.animate().translationX(0f).setDuration(240).setInterpolator(pageEase).withEndAction {
            hidePeek()
            settling = false
        }.start()
    }

    /** Dragging the whole picture down: it follows the finger, shrinks a little and fades; letting go far enough closes the viewer. */
    private fun onDismissDrag(dy: Float) {
        if (settling) return
        content.animate().cancel()
        val h = content.height.coerceAtLeast(1)
        val t = minOf(1f, maxOf(0f, dy) / (h * 0.5f))
        content.translationY = dy
        content.scaleX = 1f - 0.14f * t
        content.scaleY = 1f - 0.14f * t
        content.alpha = 1f - 0.55f * t
        topBar?.alpha = 1f - t
        bottomBar?.alpha = 1f - t
    }

    private fun onDismissRelease(dy: Float, vy: Float) {
        if (settling) return
        val h = content.height.coerceAtLeast(1)
        if (dy > h * 0.16f || (dy > dp(24) && vy > 1500f)) {
            content.animate().cancel()
            content.animate().translationY(h * 0.3f).alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(170)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.1f)).withEndAction { finish(); overridePendingTransition(0, 0) }.start()
            topBar?.animate()?.alpha(0f)?.setDuration(120)?.start()
            bottomBar?.animate()?.alpha(0f)?.setDuration(120)?.start()
        } else {
            content.animate().cancel()
            content.animate().translationY(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(240).setInterpolator(pageEase).start()
            topBar?.animate()?.alpha(if (barsVisible) 1f else 0f)?.setDuration(200)?.start()
            bottomBar?.animate()?.alpha(if (barsVisible) 1f else 0f)?.setDuration(200)?.start()
        }
    }

    // ---- Neighbour previews -------------------------------------------------------------------------------------

    /** Decodes the pictures either side of the current one at screen size, one at a time, never ahead of the picture on screen. */
    private fun prefetchNeighbours() {
        if (items.size < 2) return
        val wanted = listOf(index + 1, index - 1).filter { it in items.indices }.map { items[it] }
        near = wanted.toSet() + current
        for (uri in wanted) {
            if (previews.get(uri) != null || !prefetching.add(uri)) continue
            prefetcher.execute {
                var bitmap: Bitmap? = null
                if (!isDestroyed && uri in near) {
                    val name = nameOf(uri)
                    if (FileTypeDetector.extensionOf(name) != "svg") bitmap = try { decodePreview(uri, previewLimit()) } catch (_: Throwable) { null }
                }
                runOnUiThread {
                    prefetching.remove(uri)
                    if (bitmap == null || isDestroyed) return@runOnUiThread
                    previews.put(uri, bitmap)
                    // A page turn may already be under way toward this very picture: show it as soon as it exists.
                    if (peekIndex in items.indices && items[peekIndex] == uri) peek.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun decodePreview(uri: Uri, limit: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            ImageDecodePlan.target(info.size.width, info.size.height, limit)?.let { (w, h) -> decoder.setTargetSize(w, h) }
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
        currentName = nameOf(current)
        loadToken++
        content.animate().cancel()
        content.scaleX = 1f; content.scaleY = 1f; content.translationX = 0f; content.translationY = 0f; content.alpha = 1f
        topBar?.alpha = if (barsVisible) 1f else 0f
        bottomBar?.alpha = if (barsVisible) 1f else 0f
        regionSource?.close(); regionSource = null
        zoomView = null
        exif = null
        imageWidth = 0; imageHeight = 0
        content.removeAllViews()
        titleView.text = currentName
        svgView = null
        refreshCollectionChrome()
        if (!barsVisible && items.size > 1) hint.show(CollectionPolicy.counter(index, items.size), 900)
        near = setOf(current)
        if (FileTypeDetector.extensionOf(currentName) == "svg") { openSvg(content, current); prefetchNeighbours() }
        else openRaster(content, current, currentName, previews.get(current))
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

    /** Tap the picture to hide or show every control, system bars included, so the picture has the whole screen. */
    private fun toggleBar() {
        barsVisible = !barsVisible
        topBar?.let { ViewerUi.fade(it, barsVisible) }
        bottomBar?.let { ViewerUi.fade(it, barsVisible) }
        refreshCollectionChrome()
        syncSiblingBanner()
        if (barsVisible) ViewerUtils.exitImmersive(window, root) else ViewerUtils.enterImmersive(window, root)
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

    private fun openRaster(container: FrameLayout, fileUri: Uri, fileName: String, preview: Bitmap? = null) {
        val token = loadToken
        val imageView = ZoomImageView(this).apply {
            background = null
            contentDescription = "Image"
        }
        zoomView = imageView
        // Two fingers twisting turn the picture freely; near a quarter turn it snaps straight, and double-tap straightens it.
        imageView.rotateWithFingers = true
        installZoomActions(imageView)
        imageView.onSingleTap = { toggleBar() }
        imageView.pagingEnabled = items.size > 1
        imageView.onPageDrag = { dx -> onPageDrag(dx) }
        imageView.onPageRelease = { dx, vx -> onPageRelease(dx, vx) }
        imageView.onDismissDrag = { dy -> onDismissDrag(dy) }
        imageView.onDismissRelease = { dy, vy -> onDismissRelease(dy, vy) }
        // A picture that was already previewed appears at once (no blank frame) and is upgraded to the full decode in place; one that
        // wasn't fades in when it has been decoded.
        val showedPreview = preview != null
        if (preview != null) imageView.setImageDrawable(android.graphics.drawable.BitmapDrawable(resources, preview)) else imageView.alpha = 0f
        container.addView(imageView, FrameLayout.LayoutParams(-1, -1))

        // First look: a small version, made on the second thread while the full one is still being decoded, so the screen is never blank
        // for the length of a big decode. It is replaced (not faded over) when the real one is ready, and never shown after it.
        var upgraded = false
        var quick = false
        if (!showedPreview) decoders.execute {
            if (token != loadToken || isDestroyed) return@execute
            val small = try { decodePreview(fileUri, ImageDecodePlan.QUICK_LIMIT) } catch (_: Throwable) { null } ?: return@execute
            runOnUiThread {
                if (token != loadToken || isDestroyed || upgraded) return@runOnUiThread
                quick = true
                imageView.setImageDrawable(BitmapDrawable(resources, small))
                imageView.animate().alpha(1f).setDuration(80).start()
            }
        }

        decoders.execute {
            if (token != loadToken || isDestroyed) return@execute
            try {
                var width = 0
                var height = 0
                var downsized = false
                // Orientation first (a few bytes): a picture whose pixels are stored upright and whose format the region decoder reads can be
                // decoded for the screen only, because zooming in then reads the real pixels. Anything else is decoded larger (see ImageDecodePlan).
                val facts = AndroidExif.read(this, fileUri)
                val canRegion = AndroidRegionSource.supports(fileName) && !ImageFacts.needsOrientation(facts?.orientation ?: 0)
                val limit = screenDecodeLimit(canRegion)
                val source = ImageDecoder.createSource(contentResolver, fileUri)
                val drawable = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    width = info.size.width
                    height = info.size.height
                    ImageDecodePlan.target(width, height, limit)?.let { (w, h) -> decoder.setTargetSize(w, h); downsized = true }
                }
                if (token != loadToken || isDestroyed) return@execute
                val region = if (downsized && drawable is BitmapDrawable && canRegion) AndroidRegionSource.open(this, fileUri) else null
                runOnUiThread {
                    if (token != loadToken || isDestroyed) { region?.close(); return@runOnUiThread }
                    upgraded = true
                    imageWidth = width; imageHeight = height; exif = facts
                    regionSource = region
                    if (showedPreview || quick) imageView.replaceDrawable(drawable)
                    else { imageView.setImageDrawable(drawable); imageView.animate().alpha(1f).setDuration(140).start() }
                    imageView.detailSource = region
                    if (drawable is AnimatedImageDrawable) drawable.start()
                    prefetchNeighbours()
                }
            } catch (_: Throwable) {
                // Throwable on purpose: a huge image can fail with OutOfMemoryError rather than an exception.
                runOnUiThread { if (token == loadToken && !isDestroyed) { showFailure(container, fileUri, fileName); prefetchNeighbours() } }
            }
        }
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
        installZoomActions(webView)
        container.addView(webView, FrameLayout.LayoutParams(-1, -1))
        Thread {
            var tooLarge = false
            val text = try {
                contentResolver.openInputStream(fileUri)?.use { input ->
                    val bytes = BoundedRead.readAtMost(input, BoundedRead.MAX_SVG_BYTES)
                    if (bytes == null) { tooLarge = true; null } else String(bytes, Charsets.UTF_8)
                }
            } catch (_: Exception) { null }
            runOnUiThread {
                if (token != loadToken || isDestroyed) return@runOnUiThread
                if (text != null) {
                    webView.loadDataWithBaseURL("about:blank", text, "image/svg+xml", "UTF-8", null)
                } else {
                    val message = if (tooLarge) "This SVG is larger than ${BoundedRead.MAX_SVG_BYTES / (1024 * 1024)} MB, which is too large to draw safely here."
                    else "Couldn't open this SVG. The file may be damaged or no longer available."
                    container.removeAllViews()
                    svgView = null
                    container.addView(
                        ViewerUi.errorScreen(this, message) { ViewerUtils.openWithAnotherApp(this, fileUri, FileTypeDetector.mimeForName(currentName)) },
                        FrameLayout.LayoutParams(-1, -1)
                    )
                }
            }
        }.start()
    }

    override fun onDestroy() {
        loadToken++
        decoders.shutdownNow()
        prefetcher.shutdownNow()
        previews.evictAll()
        hint.release()
        regionSource?.close()
        regionSource = null
        super.onDestroy()
    }
}
