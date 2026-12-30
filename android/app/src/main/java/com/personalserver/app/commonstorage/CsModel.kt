package com.personalserver.app.commonstorage

import com.personalserver.app.device.Crypto
import com.personalserver.app.device.WireException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** How two histories of one file relate. */
enum class Order { EQUAL, BEFORE, AFTER, CONCURRENT }

/**
 * A version vector: for every device that ever changed the file, how many changes it made. One vector is "after" another when it has seen
 * every change the other has; when each has changes the other has not seen they are concurrent, which is a conflict. Unlike timestamps
 * this does not depend on the phones' clocks being right.
 */
class VersionVector private constructor(private val counters: Map<String, Long>) {

    fun bump(deviceId: String) = VersionVector(counters + (deviceId to (counters[deviceId] ?: 0L) + 1))

    fun merge(o: VersionVector): VersionVector {
        val out = HashMap(counters)
        for ((k, v) in o.counters) out[k] = maxOf(out[k] ?: 0L, v)
        return VersionVector(out)
    }

    fun compare(o: VersionVector): Order {
        var greater = false; var less = false
        for (k in counters.keys + o.counters.keys) {
            val a = counters[k] ?: 0L; val b = o.counters[k] ?: 0L
            if (a > b) greater = true else if (a < b) less = true
        }
        return when {
            greater && less -> Order.CONCURRENT
            greater -> Order.AFTER
            less -> Order.BEFORE
            else -> Order.EQUAL
        }
    }

    fun count(deviceId: String) = counters[deviceId] ?: 0L
    val size: Int get() = counters.size

    fun encode(): String = counters.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
    override fun equals(other: Any?) = other is VersionVector && compare(other) == Order.EQUAL
    override fun hashCode() = encode().hashCode()
    override fun toString() = "VV(${encode()})"

    companion object {
        val EMPTY = VersionVector(emptyMap())
        fun decode(text: String): VersionVector {
            if (text.isBlank()) return EMPTY
            val m = HashMap<String, Long>()
            for (part in text.split(',')) {
                val i = part.lastIndexOf(':')
                if (i <= 0) throw WireException("Bad version vector")
                val n = part.substring(i + 1).toLongOrNull() ?: throw WireException("Bad version vector")
                if (n < 0) throw WireException("Bad version vector")
                m[part.substring(0, i)] = n
            }
            if (m.size > 64) throw WireException("Too many devices in a version vector")
            return VersionVector(m)
        }
    }
}

/**
 * What is known about one path of Common Storage: its content (size, mtime, SHA-256), its history ([vv]), who last changed it
 * ([author], a display name used in conflict copies) and, for a deleted path, when it was deleted. [syncedWith] is local bookkeeping
 * (the devices known to hold exactly this version) and is never sent.
 */
data class CsEntry(
    val path: String,
    val isDir: Boolean,
    val deleted: Boolean,
    val size: Long,
    val mtime: Long,
    val hash: String,
    val vv: VersionVector,
    val author: String,
    val deletedAt: Long = 0L,
    val syncedWith: Set<String> = emptySet()
) {
    val isFile: Boolean get() = !isDir && !deleted
    val name: String get() = path.substringAfterLast('/')
    fun sameContentAs(o: CsEntry) = isDir == o.isDir && deleted == o.deleted && (isDir || deleted || (size == o.size && hash == o.hash))
}

object CsCodec {
    /** The entries as sent to a peer (bounded: at most [MAX_ENTRIES] per message). */
    fun encode(entries: List<CsEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(entries.size)
            for (e in entries) {
                d.writeByte((if (e.isDir) 1 else 0) or (if (e.deleted) 2 else 0))
                d.writeLong(e.size); d.writeLong(e.mtime); d.writeLong(e.deletedAt)
                writeStr(d, e.path); writeStr(d, e.hash); writeStr(d, e.vv.encode()); writeStr(d, e.author)
            }
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): List<CsEntry> {
        try {
            val d = DataInputStream(ByteArrayInputStream(bytes))
            val n = d.readInt()
            if (n < 0 || n > MAX_ENTRIES) throw WireException("Bad entry count")
            val out = ArrayList<CsEntry>(n)
            repeat(n) {
                val flags = d.readUnsignedByte()
                val size = d.readLong(); val mtime = d.readLong(); val deletedAt = d.readLong()
                val path = readStr(d); val hash = readStr(d); val vv = VersionVector.decode(readStr(d)); val author = readStr(d)
                out += CsEntry(path, flags and 1 != 0, flags and 2 != 0, size, mtime, hash, vv, author, deletedAt)
            }
            return out
        } catch (e: java.io.EOFException) { throw WireException("Truncated manifest") }
    }

    const val MAX_ENTRIES = 4000

    private fun writeStr(d: DataOutputStream, s: String) { val b = s.toByteArray(); d.writeShort(b.size); d.write(b) }
    private fun readStr(d: DataInputStream): String = ByteArray(d.readUnsignedShort()).also { d.readFully(it) }.toString(Charsets.UTF_8)
}

/** Where the entries live between runs. A crash leaves the previous complete state, never half of a new one. */
interface CsMetaStore {
    fun load(): List<CsEntry>
    fun save(entries: Collection<CsEntry>)
}

class MemoryMetaStore : CsMetaStore {
    private var saved: List<CsEntry> = emptyList()
    var saves = 0
    override fun load() = saved
    override fun save(entries: Collection<CsEntry>) { saved = entries.toList(); saves++ }
}

/** One text file written to a temporary name and renamed over the old one. */
class FileMetaStore(private val file: File) : CsMetaStore {
    override fun load(): List<CsEntry> {
        if (!file.isFile) return emptyList()
        return file.readLines().mapNotNull { line ->
            try {
                val p = line.split('\t')
                if (p.size < 11) return@mapNotNull null
                CsEntry(
                    path = String(Crypto.unb64(p[0])), isDir = p[1] == "1", deleted = p[2] == "1", size = p[3].toLong(), mtime = p[4].toLong(),
                    hash = p[5], vv = VersionVector.decode(p[6]), author = String(Crypto.unb64(p[7])), deletedAt = p[8].toLong(),
                    syncedWith = p[9].split(',').filter { it.isNotBlank() }.toSet()
                )
            } catch (_: Exception) { null }
        }
    }

    override fun save(entries: Collection<CsEntry>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.bufferedWriter().use { w ->
            for (e in entries) {
                w.write(listOf(
                    Crypto.b64(e.path.toByteArray()), if (e.isDir) "1" else "0", if (e.deleted) "1" else "0", e.size.toString(), e.mtime.toString(), e.hash,
                    e.vv.encode(), Crypto.b64(e.author.toByteArray()), e.deletedAt.toString(), e.syncedWith.joinToString(","), "."
                ).joinToString("\t"))
                w.newLine()
            }
        }
        java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }
}
