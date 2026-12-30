package com.personalserver.app.pdf

import com.personalserver.app.PName
import com.personalserver.app.PRef
import com.personalserver.app.PStream
import com.personalserver.app.PString
import com.personalserver.app.PKeyword
import com.personalserver.app.PdfByteSource
import com.personalserver.app.PdfReaderImpl
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.nio.charset.StandardCharsets

/**
 * Writes an unprotected copy of a password-protected PDF.
 *
 * The page renderer that comes with Android cannot be given a password in a way that lets it keep reading the file (and the viewer's
 * own text layer reads the file separately), so the viewer asks for the password once, and this makes one clean copy in the app's
 * private cache. That copy is what is shown, searched and printed; the original is never touched, and the copy is deleted when the
 * viewer closes.
 *
 * The copy is a plain, classic PDF: every object is read with [PdfReaderImpl] (which decrypts its strings and streams), written out
 * again in the simple syntax, and indexed by an ordinary cross-reference table. Object streams, cross-reference streams and the
 * linearisation data are not carried over (the objects that were inside object streams are written as ordinary objects), so the
 * result is larger than the original but is read the same way by every PDF reader. Compressed content stays compressed; only the
 * protection layer is removed.
 */
internal object PdfDecryptor {

    sealed class Outcome {
        /** The file has no protection; nothing was written. */
        object NotEncrypted : Outcome()
        class Done(val bytes: Long, val openedWithOwnerPassword: Boolean) : Outcome()
        object WrongPassword : Outcome()
        class Unsupported(val reason: String) : Outcome()
        class Failed(val reason: String) : Outcome()
        object Cancelled : Outcome()
    }

    /** Hard stop for a file whose object table is absurd; real documents have far fewer objects. */
    private const val MAX_OBJECTS = 2_000_000

    /** Whether [source] is a PDF that asks for a password before it can be read (a file with only an owner password is not). */
    fun needsPassword(source: PdfByteSource): Boolean = try {
        val reader = PdfReaderImpl(source)
        reader.loadStructure()
        reader.unlock(null) == PdfReaderImpl.Unlock.NEEDS_PASSWORD
    } catch (_: Exception) {
        false
    }

    /** Opens [source] with [password] and writes the unprotected copy to [target]. [target] is removed again when anything goes wrong. */
    fun decrypt(source: PdfByteSource, password: String?, target: File, cancelled: () -> Boolean = { false }): Outcome {
        val reader = PdfReaderImpl(source)
        try {
            reader.loadStructure()
            when (reader.unlock(password)) {
                PdfReaderImpl.Unlock.PLAIN -> return Outcome.NotEncrypted
                PdfReaderImpl.Unlock.NEEDS_PASSWORD -> return Outcome.WrongPassword
                PdfReaderImpl.Unlock.OPENED -> Unit
            }
        } catch (e: PdfReaderImpl.Unsupported) {
            return Outcome.Unsupported(e.message ?: "This PDF's protection isn't supported.")
        } catch (e: Exception) {
            return Outcome.Failed(e.message ?: e.javaClass.simpleName)
        }
        var finished = false
        try {
            val written = FileOutputStream(target).use { raw -> write(reader, source, BufferedOutputStream(raw, 64 * 1024), cancelled) }
            if (written < 0) return Outcome.Cancelled
            finished = true
            return Outcome.Done(written, reader.openedWithOwnerPassword)
        } catch (e: PdfReaderImpl.Unsupported) {
            return Outcome.Unsupported(e.message ?: "This PDF can't be unlocked.")
        } catch (e: Exception) {
            return Outcome.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            if (!finished) target.delete()
        }
    }

    private class Counting(private val sink: OutputStream) {
        var position = 0L
        fun bytes(b: ByteArray) { sink.write(b); position += b.size }
        fun text(s: String) = bytes(s.toByteArray(StandardCharsets.ISO_8859_1))
        fun flush() = sink.flush()
    }

    /** Returns the file's size, or -1 when [cancelled] asked to stop. */
    private fun write(reader: PdfReaderImpl, source: PdfByteSource, sink: OutputStream, cancelled: () -> Boolean): Long {
        val out = Counting(sink)
        val head = String(source.read(0, 32), StandardCharsets.ISO_8859_1)
        val version = Regex("%PDF-(\\d\\.\\d)").find(head)?.groupValues?.get(1) ?: "1.7"
        out.text("%PDF-$version\n%\u00e2\u00e3\u00cf\u00d3\n")

        val numbers = reader.objectNumbers()
        if (numbers.size > MAX_OBJECTS) throw PdfReaderImpl.Unsupported("This PDF has too many objects to unlock here.")
        val encrypt = reader.encryptObjectNumber()
        val offsets = HashMap<Int, Long>(numbers.size * 2)
        var written = 0
        for (number in numbers) {
            if (number == 0 || number == encrypt) continue
            if ((written++ and 0xFF) == 0 && cancelled()) return -1
            val value = reader.getObject(number) ?: continue
            if (value is Map<*, *> && value.containsKey("Linearized")) continue
            val type = (reader.resolve((value as? PStream)?.dict?.get("Type")) as? PName)?.value
            if (value is PStream && (type == "XRef" || type == "ObjStm")) continue

            offsets[number] = out.position
            out.text("$number 0 obj\n")
            if (value is PStream) writeStream(reader, value, out) else { writeValue(out, value); out.text("\n") }
            out.text("endobj\n")
        }

        val root = reader.trailerDict()["Root"] as? PRef ?: throw PdfReaderImpl.Unsupported("This PDF has no document catalog.")
        if (!offsets.containsKey(root.num)) throw PdfReaderImpl.Unsupported("This PDF's document catalog can't be read.")

        val size = (offsets.keys.maxOrNull() ?: 0) + 1
        val xrefAt = out.position
        out.text("xref\n0 $size\n")
        // Unused numbers form the usual chain of free entries, starting at object 0 and ending back at it.
        val free = (1 until size).filter { !offsets.containsKey(it) }
        var nextFree = 0
        val freeNext = HashMap<Int, Int>()
        for (i in free.indices.reversed()) { freeNext[free[i]] = nextFree; nextFree = free[i] }
        out.text(String.format("%010d 65535 f \n", nextFree))
        for (n in 1 until size) {
            val at = offsets[n]
            if (at != null) out.text(String.format("%010d 00000 n \n", at))
            else out.text(String.format("%010d 00001 f \n", freeNext[n] ?: 0))
        }

        val trailer = reader.trailerDict()
        val entries = LinkedHashMap<String, Any?>()
        entries["Size"] = size.toLong()
        entries["Root"] = PRef(root.num, 0)
        (trailer["Info"] as? PRef)?.takeIf { offsets.containsKey(it.num) }?.let { entries["Info"] = PRef(it.num, 0) }
        (reader.resolve(trailer["ID"]) as? List<*>)?.let { ids ->
            val strings = ids.mapNotNull { reader.resolve(it) as? PString }
            if (strings.isNotEmpty()) entries["ID"] = strings
        }
        out.text("trailer\n")
        writeValue(out, entries)
        out.text("\nstartxref\n$xrefAt\n%%EOF\n")
        out.flush()
        return out.position
    }

    private fun writeStream(reader: PdfReaderImpl, stream: PStream, out: Counting) {
        val data = reader.decryptedRawBytes(stream) ?: throw PdfReaderImpl.Unsupported("A part of this PDF can't be read.")
        val dict = LinkedHashMap(withoutCryptFilter(reader, stream.dict))
        dict["Length"] = data.size.toLong()
        writeValue(out, dict)
        out.text("\nstream\n")
        out.bytes(data)
        out.text("\nendstream\n")
    }

    /** A stream that names the Crypt filter (to be left alone or decrypted by name) no longer needs it: the bytes are plain now. */
    private fun withoutCryptFilter(reader: PdfReaderImpl, dict: Map<String, Any?>): Map<String, Any?> {
        val filter = reader.resolve(dict["Filter"])
        val names = when (filter) {
            is PName -> listOf(filter.value)
            is List<*> -> filter.map { (reader.resolve(it) as? PName)?.value ?: "" }
            else -> return dict
        }
        if ("Crypt" !in names) return dict
        val keep = names.indices.filter { names[it] != "Crypt" }
        val out = LinkedHashMap(dict)
        if (keep.isEmpty()) {
            out.remove("Filter"); out.remove("DecodeParms")
            return out
        }
        out["Filter"] = keep.map { PName(names[it]) }
        val parms = reader.resolve(dict["DecodeParms"])
        if (parms is List<*>) out["DecodeParms"] = keep.map { reader.resolve(parms.getOrNull(it)) }
        return out
    }

    private fun writeValue(out: Counting, value: Any?) {
        when (value) {
            null -> out.text("null")
            is Boolean -> out.text(if (value) "true" else "false")
            is Int, is Long -> out.text(value.toString())
            is Double -> out.text(if (value.isNaN() || value.isInfinite()) "0" else BigDecimal(value).setScale(6, java.math.RoundingMode.HALF_EVEN).stripTrailingZeros().toPlainString())
            is Number -> out.text(value.toString())
            is PRef -> out.text("${value.num} 0 R")
            is PName -> out.text(nameText(value.value))
            is PString -> {
                val hex = StringBuilder(value.bytes.size * 2 + 2).append('<')
                for (b in value.bytes) { val v = b.toInt() and 0xFF; hex.append(HEX[v shr 4]).append(HEX[v and 15]) }
                out.text(hex.append('>').toString())
            }
            is PKeyword -> out.text(value.word)
            is List<*> -> {
                out.text("[")
                for ((i, item) in value.withIndex()) { if (i > 0) out.text(" "); writeValue(out, item) }
                out.text("]")
            }
            is Map<*, *> -> {
                out.text("<<")
                for ((k, v) in value) { out.text(nameText(k as String)); out.text(" "); writeValue(out, v); out.text("\n") }
                out.text(">>")
            }
            is PStream -> writeValue(out, value.dict)
            else -> out.text("null")
        }
    }

    private const val HEX = "0123456789ABCDEF"

    private fun nameText(name: String): String {
        val sb = StringBuilder(name.length + 1).append('/')
        for (c in name) {
            val code = c.code and 0xFF
            val plain = code in 0x21..0x7E && c != '#' && c != '/' && c != '%' && c != '(' && c != ')' && c != '<' && c != '>' &&
                c != '[' && c != ']' && c != '{' && c != '}'
            if (plain) sb.append(c) else sb.append('#').append(HEX[code shr 4]).append(HEX[code and 15])
        }
        return sb.toString()
    }
}
