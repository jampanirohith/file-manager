package com.personalserver.app.device

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/** A malformed, truncated or oversized message. The connection that produced it is closed. */
class WireException(message: String) : Exception(message)

/**
 * One message between two devices: a type byte, a request id, a few text fields and an optional binary body.
 * The same codec carries both the file protocol and the Common Storage sync messages. It is deliberately small and strict: every length is
 * bounded before anything is allocated, so a hostile peer cannot make the other side allocate or loop without limit.
 */
class Frame(val type: Int, val id: Int = 0, val fields: Map<String, String> = emptyMap(), val body: ByteArray = Wire.EMPTY) {
    operator fun get(key: String): String? = fields[key]
    fun long(key: String, default: Long = -1L): Long = fields[key]?.toLongOrNull() ?: default
    override fun toString() = "Frame(type=$type, id=$id, fields=${fields.keys}, body=${body.size}B)"
}

object Wire {
    val EMPTY = ByteArray(0)
    const val MAX_FIELDS = 48
    const val MAX_KEY = 48
    const val MAX_VALUE = 16 * 1024
    const val MAX_BODY = 1 shl 20

    fun encode(f: Frame): ByteArray {
        require(f.type in 0..255) { "type" }
        if (f.fields.size > MAX_FIELDS) throw WireException("Too many fields")
        if (f.body.size > MAX_BODY) throw WireException("Body too large")
        val out = ByteArrayOutputStream(64 + f.body.size)
        DataOutputStream(out).use { d ->
            d.writeByte(f.type)
            d.writeInt(f.id)
            d.writeShort(f.fields.size)
            for ((k, v) in f.fields) {
                val kb = k.toByteArray(Charsets.UTF_8)
                val vb = v.toByteArray(Charsets.UTF_8)
                if (kb.isEmpty() || kb.size > MAX_KEY) throw WireException("Bad field name")
                if (vb.size > MAX_VALUE) throw WireException("Field too large")
                d.writeByte(kb.size); d.write(kb)
                d.writeShort(vb.size); d.write(vb)
            }
            d.writeInt(f.body.size)
            d.write(f.body)
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): Frame {
        try {
            val d = DataInputStream(ByteArrayInputStream(bytes))
            val type = d.readUnsignedByte()
            val id = d.readInt()
            val n = d.readUnsignedShort()
            if (n > MAX_FIELDS) throw WireException("Too many fields")
            val fields = LinkedHashMap<String, String>(n)
            repeat(n) {
                val kl = d.readUnsignedByte()
                if (kl == 0 || kl > MAX_KEY) throw WireException("Bad field name")
                val k = ByteArray(kl).also { d.readFully(it) }.toString(Charsets.UTF_8)
                val vl = d.readUnsignedShort()
                if (vl > MAX_VALUE) throw WireException("Field too large")
                val v = ByteArray(vl).also { d.readFully(it) }.toString(Charsets.UTF_8)
                if (fields.put(k, v) != null) throw WireException("Duplicate field")
            }
            val bl = d.readInt()
            if (bl < 0 || bl > MAX_BODY) throw WireException("Bad body length")
            if (d.available() != bl) throw WireException("Length mismatch")
            val body = if (bl == 0) EMPTY else ByteArray(bl).also { d.readFully(it) }
            return Frame(type, id, fields, body)
        } catch (e: EOFException) {
            throw WireException("Truncated message")
        }
    }
}
