package com.filemanager.app.fm

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.filemanager.app.BackPolicy
import com.filemanager.app.R
import com.filemanager.app.UvPalette
import com.filemanager.app.ViewerUi
import com.filemanager.app.ViewerUtils
import com.filemanager.app.device.PairingLink
import com.filemanager.app.device.TrustedDevice
import com.filemanager.app.hub.DeviceHub
import com.filemanager.app.hub.Diag
import com.filemanager.app.hub.PairingSession
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Add a device. One phone shows a QR code (with the same code written out), the other scans it or types it. The code works once, for two
 * minutes, and only for the phone that scans it; scanning also proves to the scanner that it is talking to the phone in front of it.
 * Both phones must be on the same Wi-Fi (one phone's hotspot works too).
 */
class PairActivity : AppCompatActivity() {

    private lateinit var services: AppServices
    private val main = Handler(Looper.getMainLooper())
    private var session: PairingSession? = null
    private var known = emptySet<String>()
    private var showMode = true
    private var busy = false
    private var after: (() -> Unit)? = null

    private lateinit var showPanel: LinearLayout
    private lateinit var scanPanel: LinearLayout
    private lateinit var qr: ImageView
    private lateinit var typed: TextView
    private lateinit var countdown: TextView
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var showChip: TextView
    private lateinit var scanChip: TextView

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        services.applyVisibility()
        if (granted) { after?.invoke() } else setStatus("Without this permission your phones can't find each other.")
        after = null
    }

    private val hubListener: () -> Unit = { onHubChanged() }

    private val tick = object : Runnable {
        override fun run() { updateCountdown(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.edgeToEdge(this)
        services = AppServices.get(this)
        val p = UvPalette.from(this)
        fun dp(v: Int) = ViewerUtils.dp(this, v)

        val back = ViewerUi.iconButton(this, R.drawable.ic_back, "Back") { BackPolicy.up(this) }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(back)
            addView(TextView(this@PairActivity).apply { text = "Add a device"; textSize = 22f; setTextColor(p.foreground); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        }

        showChip = ViewerUi.chip(this, "Show code") { setMode(true) }
        scanChip = ViewerUi.chip(this, "Scan or type") { setMode(false) }
        val chips = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(showChip, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(10) })
            addView(scanChip, LinearLayout.LayoutParams(-2, dp(40)))
        }

        qr = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Pairing code. Scan it with the other phone." }
        val qrCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(22).toFloat() }
            addView(qr, LinearLayout.LayoutParams(dp(232), dp(232)))
        }
        typed = TextView(this).apply {
            textSize = 15f; setTextColor(p.foreground); typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER; letterSpacing = 0.06f
            setTextIsSelectable(true); setPadding(dp(8), dp(14), dp(8), dp(4))
        }
        countdown = TextView(this).apply { textSize = 13.5f; setTextColor(p.secondary); gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(4)) }
        showPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(note("On the other phone open File Manager, then Add a device, then Scan or type. Keep this screen open."))
            addView(qrCard, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })
            addView(TextView(this@PairActivity).apply { text = "No camera? Type this code instead"; textSize = 13f; setTextColor(p.secondary); gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0) })
            addView(typed, LinearLayout.LayoutParams(-1, -2))
            addView(countdown, LinearLayout.LayoutParams(-1, -2))
            addView(ViewerUi.pillButton(this@PairActivity, "New code", false) { newCode() }, LinearLayout.LayoutParams(-2, dp(44)).apply { topMargin = dp(8) })
        }

        input = EditText(this).apply {
            hint = "Code from the other phone"; setHintTextColor(p.tertiary); setTextColor(p.foreground); textSize = 16f; typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            backgroundTintList = android.content.res.ColorStateList.valueOf(p.accent)
            maxLines = 3
        }
        scanPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(note("Open Add a device on the other phone and show its code, then scan it here."))
            addView(ViewerUi.pillButton(this@PairActivity, "Scan QR code", true) { scan() }, LinearLayout.LayoutParams(-2, dp(48)).apply { topMargin = dp(20) })
            addView(TextView(this@PairActivity).apply { text = "Or type the code"; textSize = 13f; setTextColor(p.secondary); setPadding(0, dp(26), 0, dp(4)) }, LinearLayout.LayoutParams(-1, -2))
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(ViewerUi.pillButton(this@PairActivity, "Connect", false) { connectTyped() }, LinearLayout.LayoutParams(-2, dp(44)).apply { topMargin = dp(14) })
        }
        status = TextView(this).apply { textSize = 14f; setTextColor(p.secondary); gravity = Gravity.CENTER; setPadding(dp(8), dp(18), dp(8), 0) }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(8), dp(20), dp(28))
            addView(chips, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) })
            addView(showPanel, LinearLayout.LayoutParams(-1, -2))
            addView(scanPanel, LinearLayout.LayoutParams(-1, -2))
            addView(status, LinearLayout.LayoutParams(-1, -2))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.background)
            addView(header, LinearLayout.LayoutParams(-1, dp(56)))
            addView(ScrollView(this@PairActivity).apply { isVerticalScrollBarEnabled = false; addView(column); WidthCap.install(this, column) }, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        ViewerUi.padForSystemBars(root)
        BackPolicy.install(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setMode(true)
    }

    private fun note(text: String) = TextView(this).apply { this.text = text; textSize = 14f; setTextColor(UvPalette.from(this@PairActivity).secondary); gravity = Gravity.CENTER; setPadding(ViewerUtils.dp(this@PairActivity, 12), 0, ViewerUtils.dp(this@PairActivity, 12), 0) }

    override fun onStart() {
        super.onStart()
        services.screenVisible(true)
        services.inBackground {
            try {
                val hub = services.ensureHub()
                known = hub.devices().map { it.deviceId }.toSet(); hub.addListener(hubListener)
                services.main.post { if (showMode) newCode() }
            } catch (e: Exception) {
                Diag.log("pair", "the device list could not be opened", e)
                services.main.post { setStatus("Couldn't start device pairing: ${e.message ?: e.javaClass.simpleName}. Settings, Diagnostics has the details.") }
            }
        }
        main.post(tick)
    }

    override fun onStop() {
        main.removeCallbacks(tick)
        services.hubOrNull?.let { it.removeListener(hubListener); services.inBackground { it.endPairing() } }
        session = null
        services.screenVisible(false)
        super.onStop()
    }

    // ---- Modes --------------------------------------------------------------------------------------------

    private fun setMode(show: Boolean) {
        showMode = show
        showPanel.visibility = if (show) View.VISIBLE else View.GONE
        scanPanel.visibility = if (show) View.GONE else View.VISIBLE
        val p = UvPalette.from(this)
        showChip.alpha = if (show) 1f else 0.55f; scanChip.alpha = if (show) 0.55f else 1f
        showChip.setTextColor(if (show) p.accent else p.secondary); scanChip.setTextColor(if (show) p.secondary else p.accent)
        setStatus("")
        if (show && services.hubOrNull != null) newCode() else if (!show) services.hubOrNull?.let { h -> services.inBackground { h.endPairing() } }
    }

    private fun setStatus(text: String) { status.text = text }

    /** Runs [block] once the local-network permission (Android 17) is in place. */
    private fun withNetwork(block: () -> Unit) {
        LocalNetwork.ensure(this, { after = block; permission.launch(LocalNetwork.PERMISSION) }, block)
    }

    // ---- Showing a code -----------------------------------------------------------------------------------

    private fun newCode() = withNetwork {
        setStatus("")
        services.inBackground {
            try {
                val hub = services.ensureHub()
                val s = hub.beginPairing()
                val bitmap = qrBitmap(s.qrText)
                Diag.log("pair", "code open; ${s.link.endpoints.size} Wi-Fi address(es) in it")
                services.main.post {
                    session = s; qr.setImageBitmap(bitmap); typed.text = s.typedCode.replace('-', ' '); updateCountdown()
                    if (s.link.endpoints.isEmpty()) setStatus("This device has no Wi-Fi address right now. Connect to Wi-Fi (or turn on a hotspot), then tap New code.")
                }
            } catch (e: Exception) {
                Diag.log("pair", "could not open a code", e)
                services.main.post { setStatus("Couldn't open a pairing code: ${e.message ?: e.javaClass.simpleName}. Settings, Diagnostics has the details.") }
            }
        }
    }

    private fun updateCountdown() {
        val s = session ?: run { countdown.text = ""; return }
        val left = (s.expiresAt - System.currentTimeMillis()) / 1000
        countdown.text = when {
            s.offer.used -> ""
            left <= 0 -> "This code has expired. Tap New code."
            else -> "Works once, for ${left / 60}:${"%02d".format(left % 60)}"
        }
    }

    private fun qrBitmap(text: String): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
        val scale = (900 / matrix.width).coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(matrix.width * scale, matrix.height * scale, Bitmap.Config.RGB_565)
        val px = IntArray(bmp.width * bmp.height)
        for (y in 0 until bmp.height) for (x in 0 until bmp.width) px[y * bmp.width + x] = if (matrix.get(x / scale, y / scale)) Color.BLACK else Color.WHITE
        bmp.setPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return bmp
    }

    /** Called when the hub says something changed: a device that was not there before means the other phone just paired with this one. */
    private fun onHubChanged() {
        val hub = services.hubOrNull ?: return
        val added = hub.devices().firstOrNull { it.deviceId !in known } ?: return
        known = known + added.deviceId
        if (busy) return   // this phone was the scanner; the scan flow reports it itself
        session = null; countdown.text = ""
        setStatus("Paired with ${added.name}")
        CommonSetup.askToShare(this, services, added) { SharingSetup.ask(this, services, added) { finishPaired(added) } }
    }

    private fun finishPaired(d: TrustedDevice) {
        setStatus("Paired with ${d.name}. Find it on Home.")
        main.postDelayed({ if (!isFinishing) finish() }, 900)
    }

    // ---- Scanning or typing -------------------------------------------------------------------------------

    private fun scan() = withNetwork {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { code ->
                val link = PairingLink.parseQr(code.rawValue.orEmpty())
                if (link == null) setStatus("That isn't a File Manager code.") else connect(link)
            }
            .addOnCanceledListener { }
            .addOnFailureListener { e -> Diag.log("pair", "the code scanner failed", e); setStatus("The scanner isn't available on this device (${e.message ?: e.javaClass.simpleName}). Type the code instead.") }
    }

    private fun connectTyped() = withNetwork {
        val link = PairingLink.parseTyped(input.text.toString())
        if (link == null) setStatus("That code isn't the right length. It has 42 letters and digits.") else connect(link)
    }

    private fun connect(link: PairingLink) {
        if (busy) return
        busy = true
        setStatus(if (link.name.isNotEmpty()) "Connecting to ${link.name}…" else "Looking for the other phone…")
        services.inBackground {
            val hub: DeviceHub = services.ensureHub()
            try {
                val device = hub.pair(link)
                services.main.post { busy = false; known = known + device.deviceId; setStatus("Paired with ${device.name}"); CommonSetup.askToShare(this, services, device) { SharingSetup.ask(this, services, device) { finishPaired(device) } } }
            } catch (e: Exception) {
                Diag.log("pair", "pairing failed", e)
                services.main.post { busy = false; setStatus(e.message ?: "Couldn't pair") }
            }
        }
    }
}
