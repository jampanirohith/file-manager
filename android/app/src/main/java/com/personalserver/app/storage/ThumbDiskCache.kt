package com.personalserver.app.storage

import java.io.File
import java.security.MessageDigest

/**
 * Small preview pictures kept on disk, so a folder of photos on another phone or on Drive shows its pictures straight away the
 * second time (and while that phone cannot be reached). One file per picture, named after a hash of what it shows; the oldest are
 * removed when the folder grows past [maxBytes]. Plain java.io: unit tested without Android.
 */
class ThumbDiskCache(private val dir: File, private val maxBytes: Long = 160L * 1024 * 1024) {
    /**
     * About how many bytes the folder holds, or -1 until it was measured once (the first save). The folder used to be listed and every
     * file's size read after every 40 saves, thousands of file-system calls on the very thread that was making pictures for the screen;
     * now it is only measured again when the running total says it may be over the limit.
     */
    private var approxBytes = -1L

    private fun fileFor(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        // The first 14 bytes as hex (the same names as ever, so what is saved is still found); String.format once per byte cost more than the hash.
        val hex = CharArray(HASH_BYTES * 2)
        for (i in 0 until HASH_BYTES) {
            val v = hash[i].toInt() and 0xFF
            hex[i * 2] = HEX[v ushr 4]
            hex[i * 2 + 1] = HEX[v and 0x0F]
        }
        return File(dir, String(hex) + ".img")
    }

    /** The saved picture bytes, or null. A read refreshes the file's age, so pictures in use stay. */
    fun get(key: String): ByteArray? {
        val f = fileFor(key)
        if (!f.isFile) return null
        return try {
            f.readBytes().also {
                // Touching the file on every hit is a write through Android's file layer; once in a while is enough to keep it from being the oldest.
                val now = System.currentTimeMillis()
                if (now - f.lastModified() > TOUCH_EVERY_MS) f.setLastModified(now)
            }
        } catch (_: Exception) { null }
    }

    fun has(key: String): Boolean = fileFor(key).isFile

    /** Saves [bytes]. Never throws. */
    fun put(key: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        try {
            dir.mkdirs()
            val target = fileFor(key)
            val temp = File(dir, target.name + ".tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) { target.delete(); if (!temp.renameTo(target)) temp.delete() }
            noteSaved(bytes.size)
        } catch (_: Exception) { }
    }

    @Synchronized private fun noteSaved(added: Int) {
        approxBytes = if (approxBytes < 0) size() else approxBytes + added
        if (approxBytes > maxBytes) trim()
    }

    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    @Synchronized fun clear() { dir.listFiles()?.forEach { it.delete() }; approxBytes = 0L }

    /** Removes the oldest pictures until the folder is under the limit. */
    @Synchronized fun trim() {
        val files = dir.listFiles { f -> f.name.endsWith(".img") } ?: return
        var total = files.sumOf { it.length() }
        if (total > maxBytes) {
            for (f in files.sortedBy { it.lastModified() }) {
                if (total <= maxBytes * 3 / 4) break
                total -= f.length()
                f.delete()
            }
        }
        approxBytes = total
    }

    companion object {
        private const val TOUCH_EVERY_MS = 6L * 60 * 60 * 1000
        private const val HASH_BYTES = 14
        private val HEX = "0123456789abcdef".toCharArray()

        /** The size a picture is saved and asked for at: three steps instead of every pixel size, so one saved picture serves many views. */
        fun bucket(px: Int): Int = when { px <= 160 -> 160; px <= 320 -> 320; else -> 480 }
    }
}
