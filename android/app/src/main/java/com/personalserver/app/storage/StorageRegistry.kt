package com.personalserver.app.storage

import java.util.concurrent.CopyOnWriteArrayList

/** The locations that exist right now, in the order Home shows them. Providers come and go (an SD card is removed, a device goes offline). */
class StorageRegistry {
    private val providers = CopyOnWriteArrayList<StorageProvider>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun all(): List<StorageProvider> = providers.toList()
    fun get(id: String): StorageProvider? = providers.firstOrNull { it.id == id }

    fun register(p: StorageProvider) {
        providers.removeAll { it.id == p.id }
        providers += p
        listeners.forEach { it() }
    }

    fun unregister(id: String) {
        if (providers.removeAll { it.id == id }) listeners.forEach { it() }
    }

    /** Replaces every provider whose id starts with [prefix] by [replacement] in one step (for example all volumes after a mount change). */
    fun replacePrefix(prefix: String, replacement: List<StorageProvider>) {
        providers.removeAll { it.id.startsWith(prefix) }
        providers.addAll(replacement)
        listeners.forEach { it() }
    }

    fun onChanged(listener: () -> Unit) { listeners += listener }

    /** The local provider whose root contains [path], preferring the deepest root. Used to map category rows back to a location. */
    fun localOwnerOf(path: String): LocalStorageProvider? =
        providers.filterIsInstance<LocalStorageProvider>().filter { it.owns(path) }.maxByOrNull { it.rootId.length }
}
