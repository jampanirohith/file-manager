package com.personalserver.app.hub

import com.personalserver.app.device.Frame
import com.personalserver.app.device.PeerIdentity
import com.personalserver.app.device.RequestHandler
import com.personalserver.app.device.TrustStore
import com.personalserver.app.storage.StorageException

/**
 * The small "something changed here" message one paired device sends another. It replaces checking on a timer: a device that changed
 * something tells the others once, and only then do they look. The message carries no file names or contents, only which kind of change
 * it was, so a paired device learns nothing from it that it could not learn by asking.
 *
 * The numbers continue after the files requests (16 to 53) and Common Storage requests (64 to 73). A device that is older than this
 * message answers "Unknown request"; the sender then falls back to syncing with it directly.
 */
object Notice {
    const val CHANGED = 80
    const val CHANGED_R = 81
    const val FIELD_KIND = "kind"
    /** Common Storage changed on the sender: sync with it. */
    const val KIND_COMMON = "cs"
    /** Files the sender shares changed: offline copies of them may be out of date. */
    const val KIND_FILES = "files"
}

/**
 * Receives [Notice] messages. Only a paired device may send one, and only one that takes part in Common Storage may say Common Storage
 * changed. [onNotice] must return at once (it only queues the work); the answer goes back immediately.
 */
class NoticeHandler(private val trust: TrustStore, private val onNotice: (deviceId: String, kind: String) -> Unit) : RequestHandler {
    override fun handles(type: Int) = type == Notice.CHANGED

    override fun handle(request: Frame, peer: PeerIdentity): Frame {
        val device = trust.get(peer.deviceId) ?: throw StorageException(StorageException.Kind.DENIED, "Not a paired device")
        val kind = request[Notice.FIELD_KIND]
        when (kind) {
            Notice.KIND_COMMON -> if (!device.commonStorage) throw StorageException(StorageException.Kind.DENIED, "Not part of Common Storage")
            Notice.KIND_FILES -> Unit
            else -> throw StorageException(StorageException.Kind.INVALID, "Unknown notice")
        }
        onNotice(peer.deviceId, kind)
        return Frame(Notice.CHANGED_R)
    }
}

/** Who a notice reached: the devices that took it, the ones that are too old to understand it (to be synced directly) and the ones not reachable now. */
class Announced(val told: List<String>, val notUnderstood: List<String>, val unreachable: List<String>)

/**
 * When this phone keeps Common Storage and other devices' files in step (Settings, Sync).
 * [ALWAYS]: it listens in the background, so a notice from another device is acted on at once. [ON_OPEN]: nothing runs in the background;
 * a device is synced when the person opens it (or taps Sync now), and notices are acted on while the app is open.
 */
enum class SyncMode(val label: String, val detail: String) {
    ALWAYS("All the time", "Stays in step in the background. Uses a little more battery and memory."),
    ON_OPEN("Only when I open a device", "Nothing runs in the background. A device is synced when you open it.");

    companion object {
        const val KEY = "fm.sync_mode"
        fun parse(value: String?): SyncMode = values().firstOrNull { it.name == value } ?: ALWAYS
    }
}
