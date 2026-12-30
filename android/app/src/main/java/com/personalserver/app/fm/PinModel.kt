package com.personalserver.app.fm

import com.personalserver.app.storage.KeyValueStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What a pinned entry points at. */
enum class PinKind { FILE, FOLDER, STORAGE }

/**
 * Something the person put on the home screen or in the Quick access widget: a file, a folder or a whole storage. Pure data (no Android
 * types), so the encoding, the signature and the list that keeps these are unit tested.
 *
 * A storage is [storageId] with an empty [itemId]; a folder or a file is the storage plus the item's own id inside it. [name] is only what is
 * shown (the label of the icon); opening goes by the ids, so renaming a pinned folder by hand does not break the pin until it is moved.
 */
data class Pin(val kind: PinKind, val storageId: String, val itemId: String, val name: String) {

    /** The identity of what is pinned (the name is not part of it): the same folder pinned twice is one entry. */
    val key: String get() = "${kind.name}|$storageId|$itemId"

    /** The id the launcher keeps the shortcut under: the same thing pinned twice is one icon, two things never share one. */
    val shortcutId: String get() = "pin_" + MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).take(10).joinToString("") { "%02x".format(it) }

    /** One line of text with no tab or line break in it: four base64 fields separated by tabs. */
    fun encode(): String = listOf(kind.name, storageId, itemId, name).joinToString("\t") { b64(it) }

    companion object {
        private fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))
        private fun unb64(s: String) = String(Base64.getUrlDecoder().decode(s), Charsets.UTF_8)

        /** The pin in [text], or null for anything that is not exactly what [encode] writes. */
        fun decode(text: String?): Pin? {
            if (text.isNullOrEmpty() || text.length > MAX_ENCODED) return null
            val parts = text.split('\t')
            if (parts.size != 4) return null
            return try {
                val kind = PinKind.valueOf(unb64(parts[0]))
                val storage = unb64(parts[1])
                val item = unb64(parts[2])
                val name = unb64(parts[3])
                if (storage.isEmpty()) return null
                if (kind == PinKind.STORAGE && item.isNotEmpty()) return null
                if (kind != PinKind.STORAGE && item.isEmpty()) return null
                Pin(kind, storage, item, name)
            } catch (e: IllegalArgumentException) { null }
        }

        const val MAX_ENCODED = 16 * 1024
    }
}

/**
 * Signs the pins this app hands to the launcher and to the widget, and checks them when one comes back. The pin's screen is exported (it is the
 * launcher activity), so without a check any other app could send it a pin and have a file of this phone opened on the screen. The secret is
 * random, made on first use and kept only in this app's private preferences.
 */
class PinSigner(private val secret: ByteArray) {

    fun sign(pin: Pin): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val out = mac.doFinal(pin.encode().toByteArray(Charsets.UTF_8))
        return out.take(16).joinToString("") { "%02x".format(it) }
    }

    /** Constant-time comparison, so a wrong signature does not leak how much of it was right. */
    fun verify(pin: Pin, signature: String?): Boolean {
        if (signature == null || signature.length != 32) return false
        return MessageDigest.isEqual(sign(pin).toByteArray(Charsets.US_ASCII), signature.toByteArray(Charsets.US_ASCII))
    }

    companion object {
        private const val KEY = "pin.secret"

        /** The signer of this install: the secret is read from [store] or, the first time, made and saved there. */
        fun forStore(store: KeyValueStore): PinSigner {
            val saved = store.getString(KEY, null)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            if (saved != null && saved.size >= 16) return PinSigner(saved)
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            store.putString(KEY, Base64.getEncoder().encodeToString(fresh))
            return PinSigner(fresh)
        }
    }
}

/**
 * The entries of the Quick access widget, in the order they were added. Kept as one line per entry in a small preferences file of its own
 * (a widget reads it from a process that may have just started, and this must not wait for the app's other settings).
 */
class QuickAccess(private val store: KeyValueStore, private val max: Int = MAX) {

    @Synchronized fun all(): List<Pin> {
        val text = store.getString(KEY, null).orEmpty()
        if (text.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Pin>()
        for (line in text.split('\n')) {
            val pin = Pin.decode(line) ?: continue
            if (seen.add(pin.key)) out += pin
        }
        return out
    }

    @Synchronized fun contains(key: String) = all().any { it.key == key }

    /** Adds [pin] at the end. Adding what is already there only refreshes its name. Returns false when the list is full. */
    @Synchronized fun add(pin: Pin): Boolean {
        val list = all().toMutableList()
        val at = list.indexOfFirst { it.key == pin.key }
        if (at >= 0) { list[at] = pin; save(list); return true }
        if (list.size >= max) return false
        list += pin
        save(list)
        return true
    }

    /** How many of [pins] fit: a number from 0 to the size of the list. Adds those that do. */
    @Synchronized fun addAll(pins: List<Pin>): Int {
        var added = 0
        for (p in pins) if (add(p)) added++
        return added
    }

    @Synchronized fun remove(key: String): Boolean {
        val list = all().toMutableList()
        val changed = list.removeAll { it.key == key }
        if (changed) save(list)
        return changed
    }

    @Synchronized fun clear() { store.putString(KEY, null) }

    val size: Int get() = all().size

    private fun save(list: List<Pin>) { store.putString(KEY, list.joinToString("\n") { it.encode() }) }

    companion object {
        const val MAX = 24
        private const val KEY = "quick.pins"
    }
}

/** Which picture stands for a storage, worked out from its id alone (a widget has no registry to ask). */
enum class StorageGlyph { PHONE, SD_CARD, COMMON, DRIVE, DEVICE, GENERIC }

fun storageGlyphOf(storageId: String): StorageGlyph = when {
    storageId == "phone" -> StorageGlyph.PHONE
    storageId.startsWith("vol:") -> StorageGlyph.SD_CARD
    storageId == "common" -> StorageGlyph.COMMON
    storageId.startsWith("drive:") -> StorageGlyph.DRIVE
    storageId.startsWith("dev:") -> StorageGlyph.DEVICE
    else -> StorageGlyph.GENERIC
}

/** The words shown next to a pin (in the widget and in the manage list): what it is and where. Pure so it can be tested. */
object PinText {
    /** Where a pin lives, in words, from the storage id alone (the label shown under a file or folder in the widget). */
    fun where(storageId: String): String? = when (storageGlyphOf(storageId)) {
        StorageGlyph.PHONE -> "This phone"
        StorageGlyph.SD_CARD -> "SD card"
        StorageGlyph.COMMON -> "Common Storage"
        StorageGlyph.DRIVE -> "Google Drive"
        StorageGlyph.DEVICE -> "Other device"
        StorageGlyph.GENERIC -> null
    }

    fun kindLabel(kind: PinKind) = when (kind) { PinKind.FILE -> "File"; PinKind.FOLDER -> "Folder"; PinKind.STORAGE -> "Storage" }

    fun subtitle(pin: Pin, storageLabel: String?): String = when (pin.kind) {
        PinKind.STORAGE -> "Storage"
        else -> if (storageLabel.isNullOrBlank()) kindLabel(pin.kind) else "${kindLabel(pin.kind)} · $storageLabel"
    }

    /** What the icon on the home screen says: the name, shortened so the launcher does not have to cut it in the middle of a word. */
    fun shortLabel(name: String, limit: Int = 24): String {
        val t = name.trim().ifEmpty { "Personal Server" }
        return if (t.length <= limit) t else t.take(limit - 1).trimEnd() + "…"
    }
}
