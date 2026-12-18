package com.filemanager.app.storage

import java.io.File
import java.security.MessageDigest

/**
 * Small preview pictures kept on disk, so a folder of photos on another phone or on Drive shows its pictures straight away the
 * second time (and while that phone cannot be reached). One file per picture, named after a hash of what it shows; the oldest are
 * removed when the folder grows past [maxBytes]. Plain java.io: unit tested without Android.
 */
class ThumbDiskCache(private val dir: File, private val maxBytes: Long = 160L * 1024 * 1024) {
    private var puts = 0

    private fun fileFor(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(14).joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.img")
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
            if (++puts % 40 == 0) trim()
        } catch (_: Exception) { }
    }

    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clear() { dir.listFiles()?.forEach { it.delete() } }

    /** Removes the oldest pictures until the folder is under the limit. */
    fun trim() {
        val files = dir.listFiles { f -> f.name.endsWith(".img") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes * 3 / 4) break
            total -= f.length()
            f.delete()
        }
    }

    companion object {
        private const val TOUCH_EVERY_MS = 6L * 60 * 60 * 1000

        /** The size a picture is saved and asked for at: three steps instead of every pixel size, so one saved picture serves many views. */
        fun bucket(px: Int): Int = when { px <= 160 -> 160; px <= 320 -> 320; else -> 480 }
    }
}
