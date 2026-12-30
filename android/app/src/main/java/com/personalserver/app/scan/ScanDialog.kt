package com.personalserver.app.scan

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.personalserver.app.R
import com.personalserver.app.ViewerUi
import com.personalserver.app.fm.FmDialogs

/** Shows the codes found in a picture and what can be done with each. Nothing is opened, dialled or sent until the person chooses it. */
object ScanDialog {

    fun show(activity: Activity, hits: List<ScanHit>?) {
        when {
            hits == null -> Toast.makeText(activity, "Couldn't read this picture to look for codes", Toast.LENGTH_LONG).show()
            hits.isEmpty() -> FmDialogs.notice(activity, "No code found", "Try a sharper, closer picture of the code.")
            hits.size == 1 -> actions(activity, hits[0])
            else -> ViewerUi.showOptionsDialog(
                activity, "${hits.size} codes found",
                hits.map { hit -> ViewerUi.OptionRow(preview(hit.text), "${hit.format} · ${ScanContent.classify(hit.text).label}", R.drawable.ic_qr) { actions(activity, hit) } }
            )
        }
    }

    private fun preview(text: String): String {
        val one = text.replace('\n', ' ').trim()
        return if (one.length > 90) one.take(90) + "…" else one
    }

    private fun actions(activity: Activity, hit: ScanHit) {
        val content = ScanContent.classify(hit.text)
        val rows = ArrayList<ViewerUi.OptionRow>()
        when (content) {
            is ScanContent.Link -> rows += ViewerUi.OptionRow("Open in the browser", content.url, R.drawable.ic_globe) {
                FmDialogs.confirm(activity, "Open this link?", content.url, "Open") { launch(activity, Intent(Intent.ACTION_VIEW, Uri.parse(content.url))) }
            }
            is ScanContent.Phone -> rows += ViewerUi.OptionRow("Open the dialler", content.number, R.drawable.ic_phone) { launch(activity, Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(content.number)))) }
            is ScanContent.Email -> rows += ViewerUi.OptionRow("Write an email", content.address, R.drawable.ic_share) { launch(activity, Intent(Intent.ACTION_SENDTO, Uri.parse(content.raw))) }
            is ScanContent.Sms -> rows += ViewerUi.OptionRow("Write a message", content.number, R.drawable.ic_share) {
                launch(activity, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(content.number))).putExtra("sms_body", content.body.orEmpty()))
            }
            is ScanContent.Place -> rows += ViewerUi.OptionRow("Show on a map", content.raw, R.drawable.ic_globe) { launch(activity, Intent(Intent.ACTION_VIEW, Uri.parse(content.raw))) }
            is ScanContent.Wifi -> {
                val detail = "${content.ssid} · ${securityLabel(content.security)}" + if (content.hidden) " · hidden" else ""
                rows += ViewerUi.OptionRow("Wi-Fi network", detail, R.drawable.ic_wifi) { }
                if (content.password != null) rows += ViewerUi.OptionRow("Copy the password", "Then join in Android's Wi-Fi settings", R.drawable.ic_copy) { copy(activity, content.password, "Password copied") }
            }
            is ScanContent.Contact, is ScanContent.Plain -> { }
        }
        rows += ViewerUi.OptionRow("Copy the text", null, R.drawable.ic_copy) { copy(activity, hit.text, "Copied") }
        rows += ViewerUi.OptionRow("Share the text", null, R.drawable.ic_share) {
            launch(activity, Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, hit.text), "Share"))
        }
        ViewerUi.showOptionsDialog(activity, "${hit.format}: ${content.label}", listOf(ViewerUi.OptionRow(preview(hit.text), null, R.drawable.ic_qr) { }) + rows)
    }

    private fun securityLabel(t: String) = when (t.uppercase()) { "WPA", "WPA2", "WPA3" -> "WPA"; "WEP" -> "WEP"; "NOPASS", "" -> "open"; else -> t }

    private fun copy(activity: Activity, text: String, done: String) {
        (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", text))
        Toast.makeText(activity, done, Toast.LENGTH_SHORT).show()
    }

    private fun launch(activity: Activity, intent: Intent) {
        try { activity.startActivity(intent) } catch (_: Exception) { Toast.makeText(activity, "No app on this phone can do that", Toast.LENGTH_LONG).show() }
    }
}
