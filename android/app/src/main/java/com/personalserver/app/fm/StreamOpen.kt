package com.personalserver.app.fm

import android.app.Activity
import android.content.Intent
import com.personalserver.app.CollectionPolicy
import com.personalserver.app.FileClassifier
import com.personalserver.app.FileType
import com.personalserver.app.ViewerRouter
import com.personalserver.app.hub.Diag
import com.personalserver.app.io.StreamProbe
import com.personalserver.app.io.StreamSource
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider

/**
 * Plays a video or a song that lives on a paired phone or in Drive without copying it first. Each file is handed to the local
 * [com.personalserver.app.io.StreamServer], which answers the player's byte-range requests by reading just those bytes from the
 * other side, so playback starts after the first few hundred kilobytes and seeking asks for the new position only.
 * Everything else (a PDF, a document, a picture) is small enough to be copied first and opens from the copy.
 */
object StreamOpen {

    /** Whether [item] should be played as a stream: a video or audio file of known length on a paired phone or in Drive. */
    fun canStream(provider: StorageProvider, item: StorageItem): Boolean {
        if (item.isDirectory || item.size <= 0 || !item.capabilities.has(Capability.STREAM)) return false
        if (provider.kind != LocationKind.DEVICE && provider.kind != LocationKind.DRIVE) return false
        if (provider.localFile(item.itemId) != null) return false
        val type = FileClassifier.byName(item.name)
        return type == FileType.VIDEO || type == FileType.AUDIO
    }

    fun sourceFor(provider: StorageProvider, item: StorageItem) = StreamSource(
        name = item.name, mime = item.mime?.takeIf { it.startsWith("video/") || it.startsWith("audio/") } ?: FileClassifier.mimeForName(item.name),
        size = item.size
    ) { offset, length -> provider.openRange(item.itemId, offset, length) }

    /**
     * Opens [chosen] in the video or music player as a stream. Videos next to it in [neighbours] join as a queue (at most
     * [CollectionPolicy.MAX_ITEMS]). Runs the work on a thread of its own and starts the player on the main thread; [onFailure] gets a short message.
     */
    fun open(activity: Activity, services: AppServices, provider: StorageProvider, neighbours: List<StorageItem>, chosen: StorageItem, onFailure: (String) -> Unit) {
        Thread({
            try {
                val type = FileClassifier.byName(chosen.name) ?: FileType.VIDEO
                // Read the first bytes now: if the other device cannot deliver them, say why instead of opening a player that spins on black.
                StreamProbe.check(provider.label) { provider.openRange(chosen.itemId, 0, minOf(chosen.size, 4096L)) }?.let { why ->
                    Diag.log("stream", "not opened: $why")
                    activity.runOnUiThread { onFailure(why) }
                    return@Thread
                }
                val same = if (type == FileType.VIDEO) neighbours.filter { canStream(provider, it) && FileClassifier.byName(it.name) == FileType.VIDEO } else listOf(chosen)
                val at = same.indexOfFirst { it.itemId == chosen.itemId }.coerceAtLeast(0)
                val from = if (same.size <= CollectionPolicy.MAX_ITEMS) 0 else (at - CollectionPolicy.MAX_ITEMS / 2).coerceIn(0, same.size - CollectionPolicy.MAX_ITEMS)
                val group = same.subList(from, minOf(same.size, from + CollectionPolicy.MAX_ITEMS))
                val uris = group.map { android.net.Uri.parse(services.streams.register(sourceFor(provider, it))) }
                val index = group.indexOfFirst { it.itemId == chosen.itemId }.coerceAtLeast(0)
                val intent: Intent = if (uris.size > 1) ViewerRouter.forwardCollectionIntent(activity, uris, index, type)
                else ViewerRouter.forwardIntent(activity, uris[0], chosen.name, type)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    try { activity.startActivity(intent) } catch (e: Exception) { Diag.log("stream", "the player could not be started", e); onFailure("Couldn't open this file") }
                }
            } catch (e: Exception) {
                Diag.log("stream", "could not set up playback of a ${provider.kind} file", e)
                activity.runOnUiThread { onFailure("Couldn't play this file") }
            }
        }, "uv-stream-open").start()
    }
}
