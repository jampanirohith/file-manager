package com.personalserver.app.fm

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.personalserver.app.ViewerOpenCoordinator
import com.personalserver.app.storage.FmSettings
import java.io.File

/**
 * A file pinned to the home screen (or listed in the Quick access widget) opens straight in its viewer.
 *
 * Until now every pin started the Personal Server screen first (all of Home and Browse were built), and only then did the file open on top of
 * it, so the person watched Personal Server appear before the document did. A pinned file of this phone or of an SD card needs none of that:
 * [PinOpenActivity] checks the signature of the pin, starts the viewer and goes away, without a window of its own. Folders, storages and
 * files of Drive or of another phone still open Personal Server, because showing a place is the point of those.
 */
object PinOpen {
    /** Set on a pin that went through [PinOpenActivity] and still needs Personal Server (the file is gone, the pin is not ours), so it is not handed over again. */
    const val EXTRA_HANDLED = "com.personalserver.app.extra.PIN_HANDLED"

    /** True for a pin of a file that is on this phone or on an SD card: the only kind that opens with no Personal Server screen. Pure; unit tested. */
    fun opensDirectly(pin: Pin): Boolean =
        pin.kind == PinKind.FILE && (pin.storageId == VolumeCatalog.PHONE_ID || pin.storageId.startsWith("vol:"))

    /**
     * Called first thing by Personal Server when a pin arrives (an icon made before pins had their own entry, or the widget): a pin that opens
     * directly is passed to [PinOpenActivity] and true is returned, so no screen is built for it. False for everything else.
     */
    fun handOver(activity: Activity, intent: Intent): Boolean {
        if (!PinActions.isPinIntent(intent) || intent.getBooleanExtra(EXTRA_HANDLED, false)) return false
        val pin = PinActions.verified(activity, intent) ?: return false
        if (!opensDirectly(pin)) return false
        intent.action = Intent.ACTION_MAIN       // handled once: turning the screen must not open the file again
        activity.startActivity(Intent(activity, PinOpenActivity::class.java).setAction(PinActions.ACTION_OPEN_PIN).putExtras(intent))
        return true
    }
}

/**
 * The step between a pin and the viewer of its file: no window of its own, no screen of Personal Server. It is a translucent activity that
 * lives only until the viewer has started (the home screen stays visible below it meanwhile).
 */
class PinOpenActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { finish(); return }       // recreated after the process was lost: never open the file a second time
        val pin = PinActions.verified(this, intent)
        val file: File? = pin?.takeIf { PinOpen.opensDirectly(it) }?.let { File(it.itemId) }?.takeIf { it.isFile }
        if (file == null) { handOn(); return }
        // The viewer's own start ends this step; the timer only makes sure an invisible screen is never left behind.
        handler.postDelayed({ if (!isFinishing) finish() }, SAFETY_MS)
        val systemChoice = FmSettings(PrefsStore(getSharedPreferences("personal_server", Context.MODE_PRIVATE))).openWithSystemChoice
        ViewerOpenCoordinator.openLocal(this, listOf(file), 0, { message -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }, systemChoice) { finish() }
    }

    /** The pin is not for this step after all (the file is gone, the signature is not ours): Personal Server shows what is wrong. */
    private fun handOn() {
        startActivity(Intent(intent).setClass(this, PersonalServerActivity::class.java).addFlags(PinActions.OPEN_FLAGS).putExtra(PinOpen.EXTRA_HANDLED, true))
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private companion object {
        const val SAFETY_MS = 20_000L
    }
}
