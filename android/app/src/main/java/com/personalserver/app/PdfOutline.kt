package com.personalserver.app

import com.personalserver.app.pdf.PdfDestination
import com.personalserver.app.pdf.PdfDestinationMath
import com.personalserver.app.pdf.PdfSecurity
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater

/**
 * Reads a PDF's embedded outline (bookmarks) without rendering anything.
 *
 * Neither AndroidX PDF 1.0.0-beta01 nor the platform PdfRenderer exposes the outline, so this is a
 * small read-only reader of the file structure: classic and stream cross-reference tables, object
 * streams (FlateDecode with PNG predictors), the page tree, direct and named destinations and GoTo
 * actions. It never executes anything in the file and gives up cleanly on what it cannot read
 * (exotic filters, damaged cross-reference data, protection it does not know). Password-protected files are read once opened with
 * their password (or without one, when only the owner password is set).
 *
 * Only entries that really exist in the file are returned; nothing is inferred from page text.
 */

interface PdfByteSource {
    val length: Long
    fun read(position: Long, size: Int): ByteArray
}

class ByteArrayPdfSource(private val data: ByteArray) : PdfByteSource {
    override val length: Long get() = data.size.toLong()
    override fun read(position: Long, size: Int): ByteArray {
        if (position < 0 || position >= data.size || size <= 0) return ByteArray(0)
        val end = minOf(data.size.toLong(), position + size).toInt()
        return data.copyOfRange(position.toInt(), end)
    }
}

class ChannelPdfSource(private val channel: FileChannel) : PdfByteSource {
    override val length: Long = channel.size()
    override fun read(position: Long, size: Int): ByteArray {
        if (position < 0 || position >= length || size <= 0) return ByteArray(0)
        val buffer = ByteBuffer.allocate(minOf(size.toLong(), length - position).toInt())
        var at = position
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, at)
            if (count < 0) break
            at += count
        }
        return buffer.array().copyOf(buffer.position())
    }
}

/**
 * [pageIndex] is zero-based, or -1 when the entry has no destination that could be resolved. [yFraction] is how far down that page
 * the entry points (0 = the top), when the file says so.
 */
data class PdfOutlineEntry(val title: String, val pageIndex: Int, val depth: Int, val yFraction: Float = 0f)

data class PdfDocumentInfo(val version: String?, val title: String?, val author: String?, val pageCount: Int)

sealed class PdfOutlineResult {
    /** [entries] is empty when the PDF simply has no outline. */
    data class Ready(val entries: List<PdfOutlineEntry>, val info: PdfDocumentInfo) : PdfOutlineResult()
    data class Unavailable(val reason: String) : PdfOutlineResult()
}

object PdfOutlineReader {

    fun read(source: PdfByteSource, password: String? = null): PdfOutlineResult = try {
        PdfReaderImpl(source).run(password)
    } catch (e: PdfReaderImpl.Unsupported) {
        PdfOutlineResult.Unavailable(e.message ?: "unsupported")
    } catch (e: Exception) {
        PdfOutlineResult.Unavailable("This PDF's structure could not be read (${e.javaClass.simpleName}).")
    }
}

// ---------------------------------------------------------------------------------------------------------

private class XEntry(val type: Int, val a: Long, val b: Int)

internal class PdfReaderImpl(private val src: PdfByteSource) {

    class Unsupported(message: String) : Exception(message)

    private val xref = HashMap<Int, XEntry>()
    private var trailer: Map<String, Any?>? = null
    private val objects = HashMap<Int, Any?>()
    private val objStreams = object : LinkedHashMap<Int, ObjStm?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ObjStm?>?): Boolean = size > 6
    }
    private class ObjStm(val data: ByteArray, val first: Int, val numbers: IntArray, val offsets: IntArray)

    private var catalogCache: Map<String, Any?>? = null
    /** Set by [unlock] for a password-protected file: strings and streams are then decrypted as they are read. */
    private var security: PdfSecurity? = null
    private var encryptObject = -1
    private var pageMap: HashMap<Int, Int>? = null
    private var pageCountFromTree = 0

    fun run(password: String? = null): PdfOutlineResult {
        val head = src.read(0, 1024)
        val headText = String(head, StandardCharsets.ISO_8859_1)
        if (!headText.contains("%PDF-")) throw Unsupported("This is not a PDF file.")
        val version = Regex("%PDF-(\\d\\.\\d)").find(headText)?.groupValues?.get(1)

        val start = findStartXref()
        loadXrefChain(start)
        val tr = trailer ?: throw Unsupported("This PDF has no readable cross-reference data.")
        if (unlock(password) == Unlock.NEEDS_PASSWORD) throw Unsupported("This PDF is password-protected; its contents list can't be read.")

        val catalog = asDict(resolve(tr["Root"])) ?: throw Unsupported("This PDF has no document catalog.")
        catalogCache = catalog

        val pagesRoot = asDict(resolve(catalog["Pages"]))
        val declaredCount = (resolve(pagesRoot?.get("Count")) as? Number)?.toInt() ?: 0
        val infoDict = asDict(resolve(tr["Info"]))
        val info = PdfDocumentInfo(
            version = (resolve(catalog["Version"]) as? PName)?.value ?: version,
            title = text(resolve(infoDict?.get("Title")))?.takeIf { it.isNotBlank() },
            author = text(resolve(infoDict?.get("Author")))?.takeIf { it.isNotBlank() },
            pageCount = declaredCount
        )

        val outlines = asDict(resolve(catalog["Outlines"]))
        val first = outlines?.get("First") ?: return PdfOutlineResult.Ready(emptyList(), info)
        val entries = ArrayList<PdfOutlineEntry>()
        val visited = HashSet<Int>()
        walkOutline(first, 0, entries, visited)
        val finalInfo = if (info.pageCount > 0 || pageCountFromTree == 0) info else info.copy(pageCount = pageCountFromTree)
        return PdfOutlineResult.Ready(entries, finalInfo)
    }

    // ---- page access for the text/link layer ---------------------------------------------------------------

    /** One page of the page tree with the attributes PDF lets a page inherit from its ancestors. */
    internal class PageNode(
        val objectNumber: Int,
        val dict: Map<String, Any?>,
        val mediaBox: DoubleArray?,
        val cropBox: DoubleArray?,
        val rotate: Int,
        val resources: Map<String, Any?>?
    )

    /** Opens the file structure for content access. Throws [Unsupported] for non-PDFs and encrypted files. */
    internal fun openForContent(password: String? = null) {
        loadStructure()
        val tr = trailer ?: throw Unsupported("This PDF has no readable cross-reference data.")
        if (unlock(password) == Unlock.NEEDS_PASSWORD) throw Unsupported("This PDF is password-protected.")
        catalogCache = asDict(resolve(tr["Root"])) ?: throw Unsupported("This PDF has no document catalog.")
    }

    /** Reads the cross-reference data and the trailer (nothing is decrypted yet). Throws [Unsupported] for a file that is not a PDF. */
    internal fun loadStructure() {
        val head = src.read(0, 1024)
        if (!String(head, StandardCharsets.ISO_8859_1).contains("%PDF-")) throw Unsupported("This is not a PDF file.")
        loadXrefChain(findStartXref())
        if (trailer == null) throw Unsupported("This PDF has no readable cross-reference data.")
    }

    internal enum class Unlock { PLAIN, OPENED, NEEDS_PASSWORD }

    /**
     * Prepares a password-protected file for reading. A file that is not protected is [Unlock.PLAIN]. A protected one is opened with
     * [password] (either of its two passwords), or with the empty password when none is given, which is how a PDF that is only locked
     * against printing or copying opens without asking. A wrong or missing password gives [Unlock.NEEDS_PASSWORD]; a protection scheme this
     * reader does not know throws [Unsupported].
     */
    internal fun unlock(password: String?): Unlock {
        val tr = trailer ?: throw Unsupported("This PDF has no readable cross-reference data.")
        val ref = tr["Encrypt"] ?: return Unlock.PLAIN
        if (security != null) return Unlock.OPENED
        encryptObject = (ref as? PRef)?.num ?: -1
        val encrypt = asDict(resolve(ref)) ?: throw Unsupported("This PDF's protection data can't be read.")
        val id = ((resolve(tr["ID"]) as? List<*>)?.firstOrNull()?.let { resolve(it) } as? PString)?.bytes ?: ByteArray(0)
        // No password given means the empty one, which opens a file that is only locked against printing or copying.
        return try {
            security = PdfSecurity.open(encrypt, { resolve(it) }, id, if (password.isNullOrEmpty()) emptyList() else listOf(password))
            objects.clear(); objStreams.clear(); catalogCache = null
            Unlock.OPENED
        } catch (e: PdfSecurity.WrongPassword) {
            objects.clear(); objStreams.clear()
            Unlock.NEEDS_PASSWORD
        } catch (e: PdfSecurity.Unsupported) {
            throw Unsupported(e.message ?: "This PDF's protection isn't supported.")
        }
    }

    /** Whether [unlock] succeeded with the owner password rather than the user password (for messages only). */
    internal val openedWithOwnerPassword: Boolean get() = security?.openedAs == PdfSecurity.Opened.OWNER

    // ---- for rewriting a file without its protection (see PdfDecryptor) -----------------------------------------

    internal fun trailerDict(): Map<String, Any?> = trailer ?: emptyMap()
    internal fun encryptObjectNumber(): Int = encryptObject
    internal fun objectNumbers(): List<Int> = xref.entries.filter { it.value.type != 0 }.map { it.key }.sorted()
    internal fun isCompressed(number: Int): Boolean = xref[number]?.type == 2

    /** The stream's bytes as stored in the file but decrypted, with its other filters (Flate, ...) still applied. */
    internal fun decryptedRawBytes(stream: PStream): ByteArray? = rawBytes(stream)

    internal fun catalog(): Map<String, Any?> = catalogCache ?: throw Unsupported("not opened")

    private fun box(value: Any?): DoubleArray? {
        val list = resolve(value) as? List<*> ?: return null
        if (list.size < 4) return null
        val n = DoubleArray(4) { (resolve(list[it]) as? Number)?.toDouble() ?: return null }
        return doubleArrayOf(minOf(n[0], n[2]), minOf(n[1], n[3]), maxOf(n[0], n[2]), maxOf(n[1], n[3]))
    }

    /** Pages in document order, with inherited MediaBox/CropBox/Rotate/Resources applied. */
    internal fun pageNodes(limit: Int = MAX_PAGES): List<PageNode> {
        val out = ArrayList<PageNode>()
        val root = catalogCache?.get("Pages") ?: return out
        val seen = HashSet<Int>()
        class Frame(val ref: Any?, val mb: DoubleArray?, val cb: DoubleArray?, val rot: Int, val res: Map<String, Any?>?)
        val stack = ArrayList<Frame>()
        stack.add(Frame(root, null, null, 0, null))
        while (stack.isNotEmpty() && out.size < limit) {
            val f = stack.removeAt(stack.size - 1)
            val num = (f.ref as? PRef)?.num
            if (num != null && !seen.add(num)) continue
            val node = asDict(resolve(f.ref)) ?: continue
            val mb = box(node["MediaBox"]) ?: f.mb
            val cb = box(node["CropBox"]) ?: f.cb
            val rot = (resolve(node["Rotate"]) as? Number)?.toInt() ?: f.rot
            val res = asDict(resolve(node["Resources"])) ?: f.res
            val kids = resolve(node["Kids"]) as? List<*>
            if (kids != null) {
                for (i in kids.indices.reversed()) stack.add(Frame(kids[i], mb, cb, rot, res))
            } else {
                out.add(PageNode(num ?: -1, node, mb, cb, ((rot % 360) + 360) % 360, res))
            }
        }
        return out
    }

    /** Decoded bytes of a stream object (or of an array of streams, concatenated). Null when a filter isn't supported. */
    internal fun streamBytes(value: Any?, maxBytes: Int = MAX_INFLATED_BYTES): ByteArray? {
        val resolved = resolve(value)
        if (resolved is PStream) return decode(resolved)?.takeIf { it.size <= maxBytes }
        if (resolved is List<*>) {
            val out = ByteArrayOutputStream()
            for (item in resolved) {
                val part = (resolve(item) as? PStream)?.let { decode(it) } ?: continue
                out.write(part)
                out.write(10)
                if (out.size() > maxBytes) return null
            }
            return out.toByteArray()
        }
        return null
    }

    // ---- outline ----------------------------------------------------------------------------------------

    private fun walkOutline(firstRef: Any?, depth: Int, out: MutableList<PdfOutlineEntry>, visited: MutableSet<Int>) {
        var current = firstRef
        while (current != null && out.size < MAX_OUTLINE_ENTRIES) {
            if (current is PRef && !visited.add(current.num)) return
            val item = asDict(resolve(current)) ?: return
            val title = text(resolve(item["Title"]))?.trim().orEmpty().ifBlank { "(untitled)" }
            val destination = item["Dest"] ?: run {
                val action = asDict(resolve(item["A"]))
                if (action != null && (resolve(action["S"]) as? PName)?.value == "GoTo") action["D"] else null
            }
            val target = destinationOf(destination)
            out.add(PdfOutlineEntry(title, target?.page ?: -1, depth, target?.let { fractionOf(it) } ?: 0f))
            val child = item["First"]
            if (child != null && depth < MAX_OUTLINE_DEPTH) walkOutline(child, depth + 1, out, visited)
            current = item["Next"]
        }
    }

    internal fun pageOf(rawDestination: Any?): Int = destinationOf(rawDestination)?.page ?: -1

    /**
     * Resolves a destination (an array, a name, or a dictionary holding one) to its page and, for the kinds that carry a position
     * (XYZ, FitH, FitBH, FitR), the point on that page. Null when the page cannot be found.
     */
    internal fun destinationOf(rawDestination: Any?): PdfDestination? {
        var destination = resolve(rawDestination)
        if (destination is PName || destination is PString) {
            destination = lookupNamedDestination(destination)
        }
        if (destination is Map<*, *>) destination = resolve(destination["D"])
        val array = destination as? List<*> ?: return null
        val target = array.firstOrNull() as? PRef ?: return null
        val page = pageIndexOf(target.num)
        if (page < 0) return null
        fun number(i: Int): Double? = (resolve(array.getOrNull(i)) as? Number)?.toDouble()?.takeIf { it.isFinite() }
        return when ((resolve(array.getOrNull(1)) as? PName)?.value) {
            "XYZ" -> PdfDestination(page, number(2), number(3))
            "FitH", "FitBH" -> PdfDestination(page, null, number(2))
            "FitR" -> PdfDestination(page, number(2), number(5))
            else -> PdfDestination(page, null, null)
        }
    }

    private val geometry: List<PageNode> by lazy { try { pageNodes() } catch (_: Exception) { emptyList() } }

    /** How far down its page [destination] points, 0 when the file gives no height or the page's box is unknown. */
    internal fun fractionOf(destination: PdfDestination): Float {
        if (destination.top == null) return 0f
        val node = geometry.getOrNull(destination.page) ?: return 0f
        val box = node.cropBox?.let { crop -> node.mediaBox?.let { intersectBoxes(crop, it) } ?: crop }
            ?: node.mediaBox ?: return 0f
        return PdfDestinationMath.scrollFraction(destination, box, node.rotate)
    }

    private fun intersectBoxes(a: DoubleArray, b: DoubleArray): DoubleArray? {
        val r = doubleArrayOf(maxOf(a[0], b[0]), maxOf(a[1], b[1]), minOf(a[2], b[2]), minOf(a[3], b[3]))
        return if (r[2] > r[0] && r[3] > r[1]) r else null
    }

    private fun keyOf(value: Any?): String? = when (value) {
        is PName -> value.value
        is PString -> String(value.bytes, StandardCharsets.ISO_8859_1)
        else -> null
    }

    private fun lookupNamedDestination(name: Any?): Any? {
        val key = keyOf(name) ?: return null
        val catalog = catalogCache ?: return null
        // PDF 1.1 style: /Dests dictionary in the catalog.
        asDict(resolve(catalog["Dests"]))?.let { dests ->
            if (dests.containsKey(key)) return resolve(dests[key])
        }
        // PDF 1.2+: /Names /Dests name tree.
        val names = asDict(resolve(catalog["Names"])) ?: return null
        val tree = asDict(resolve(names["Dests"])) ?: return null
        return searchNameTree(tree, key, 0)
    }

    private fun searchNameTree(node: Map<String, Any?>, key: String, depth: Int): Any? {
        if (depth > 16) return null
        val leaf = resolve(node["Names"]) as? List<*>
        if (leaf != null) {
            var i = 0
            while (i + 1 < leaf.size) {
                if (keyOf(resolve(leaf[i])) == key) return resolve(leaf[i + 1])
                i += 2
            }
        }
        val kids = resolve(node["Kids"]) as? List<*> ?: return null
        for (kidRef in kids) {
            val kid = asDict(resolve(kidRef)) ?: continue
            val limits = resolve(kid["Limits"]) as? List<*>
            if (limits != null && limits.size >= 2) {
                val low = keyOf(resolve(limits[0]))
                val high = keyOf(resolve(limits[1]))
                if (low != null && key < low) continue
                if (high != null && key > high) continue
            }
            searchNameTree(kid, key, depth + 1)?.let { return it }
        }
        return null
    }

    internal fun pageIndexOf(objectNumber: Int): Int {
        val map = pageMap ?: buildPageMap().also { pageMap = it }
        return map[objectNumber] ?: -1
    }

    internal fun buildPageMap(): HashMap<Int, Int> {
        val map = HashMap<Int, Int>()
        val root = catalogCache?.get("Pages") ?: return map
        val seen = HashSet<Int>()
        val stack = ArrayList<Any?>()
        stack.add(root)
        var index = 0
        while (stack.isNotEmpty() && index < MAX_PAGES) {
            val ref = stack.removeAt(stack.size - 1)
            val num = (ref as? PRef)?.num
            if (num != null && !seen.add(num)) continue
            val node = asDict(resolve(ref)) ?: continue
            val kids = resolve(node["Kids"]) as? List<*>
            if (kids != null) {
                for (i in kids.indices.reversed()) stack.add(kids[i])
            } else if (num != null) {
                map[num] = index++
            }
        }
        pageCountFromTree = index
        return map
    }

    // ---- cross-reference data ---------------------------------------------------------------------------

    private fun findStartXref(): Long {
        val size = minOf(src.length, 2048L).toInt()
        val tail = String(src.read(src.length - size, size), StandardCharsets.ISO_8859_1)
        val at = tail.lastIndexOf("startxref")
        if (at < 0) throw Unsupported("This PDF has no startxref marker.")
        val number = Regex("\\d+").find(tail, at + 9)?.value?.toLongOrNull()
            ?: throw Unsupported("This PDF's startxref is unreadable.")
        if (number <= 0 || number >= src.length) throw Unsupported("This PDF's startxref is out of range.")
        return number
    }

    private fun loadXrefChain(start: Long) {
        val seen = HashSet<Long>()
        var next: Long? = start
        var sections = 0
        while (next != null && seen.add(next) && sections++ < 4096) {
            val sectionTrailer = readXrefSection(next)
            if (trailer == null) trailer = sectionTrailer
            (sectionTrailer["XRefStm"] as? Number)?.toLong()?.let { stm ->
                if (seen.add(stm)) readXrefSection(stm)
            }
            next = (sectionTrailer["Prev"] as? Number)?.toLong()
        }
    }

    private fun <T> withWindow(offset: Long, initial: Int, block: (PdfLexer) -> T): T {
        var size = initial
        while (true) {
            val bytes = src.read(offset, size)
            val coversEnd = offset + bytes.size >= src.length
            try {
                return block(PdfLexer(bytes))
            } catch (e: Exception) {
                // A cut-off window can surface as PdfIncomplete or as a garbled token; retry with more bytes
                // unless the window already reaches the end of the file.
                if (e !is PdfIncomplete && e !is PdfSyntax) throw e
                if (coversEnd || size >= MAX_WINDOW) throw PdfSyntax("Unreadable structure at offset $offset")
                size = minOf(size.toLong() * 4, MAX_WINDOW.toLong()).toInt()
            }
        }
    }

    private fun readXrefSection(offset: Long): Map<String, Any?> {
        val isTable = withWindow(offset, 64) { lex ->
            lex.skipWs()
            lex.startsWith("xref")
        }
        if (!isTable) return readXrefStream(offset)
        return withWindow(offset, 64 * 1024) { lex ->
            lex.skipWs()
            lex.pos += 4
            while (true) {
                lex.skipWs()
                if (lex.startsWith("trailer")) {
                    lex.pos += 7
                    break
                }
                val firstObject = lex.readLong().toInt()
                val count = lex.readLong().toInt()
                for (i in 0 until count) {
                    val position = lex.readLong()
                    val generation = lex.readLong().toInt()
                    val flag = lex.readKeyword()
                    val objectNumber = firstObject + i
                    if (!xref.containsKey(objectNumber)) {
                        xref[objectNumber] = if (flag == "n") XEntry(1, position, generation) else XEntry(0, 0, 0)
                    }
                }
            }
            asDict(lex.parseValue()) ?: throw PdfSyntax("Bad trailer")
        }
    }

    private fun readXrefStream(offset: Long): Map<String, Any?> {
        val (_, value) = readIndirectAt(offset) ?: throw Unsupported("Unreadable cross-reference stream.")
        val stream = value as? PStream ?: throw Unsupported("Unreadable cross-reference stream.")
        val dict = stream.dict
        val data = decode(stream) ?: throw Unsupported("This PDF uses a cross-reference compression this reader does not support.")
        val w = (dict["W"] as? List<*>)?.map { (it as? Number)?.toInt() ?: 0 } ?: throw PdfSyntax("No /W in xref stream")
        if (w.size < 3) throw PdfSyntax("Bad /W")
        val size = (dict["Size"] as? Number)?.toInt() ?: 0
        val index = (dict["Index"] as? List<*>)?.map { (it as? Number)?.toInt() ?: 0 } ?: listOf(0, size)
        val rowLength = w[0] + w[1] + w[2]
        if (rowLength <= 0) throw PdfSyntax("Bad /W")
        var cursor = 0
        var pair = 0
        while (pair + 1 < index.size) {
            val firstObject = index[pair]
            val count = index[pair + 1]
            for (i in 0 until count) {
                if (cursor + rowLength > data.size) break
                val type = if (w[0] == 0) 1 else field(data, cursor, w[0]).toInt()
                val f2 = field(data, cursor + w[0], w[1])
                val f3 = field(data, cursor + w[0] + w[1], w[2])
                cursor += rowLength
                val objectNumber = firstObject + i
                if (!xref.containsKey(objectNumber)) {
                    xref[objectNumber] = when (type) {
                        1 -> XEntry(1, f2, f3.toInt())
                        2 -> XEntry(2, f2, f3.toInt())
                        else -> XEntry(0, 0, 0)
                    }
                }
            }
            pair += 2
        }
        return dict
    }

    private fun field(data: ByteArray, at: Int, width: Int): Long {
        var value = 0L
        for (i in 0 until width) value = (value shl 8) or (data[at + i].toLong() and 0xFF)
        return value
    }

    // ---- objects ---------------------------------------------------------------------------------------

    private fun readIndirectAt(offset: Long): Pair<Int, Any?>? {
        if (offset < 0 || offset >= src.length) return null
        return try {
            withWindow(offset, 8 * 1024) { lex ->
                val number = lex.readLong().toInt()
                val generation = lex.readLong().toInt()
                if (lex.readKeyword() != "obj") throw PdfSyntax("Expected obj")
                val value = lex.parseValue()
                if (value is Map<*, *>) {
                    lex.skipWs()
                    if (lex.startsWith("stream")) {
                        lex.pos += 6
                        if (lex.peekByte() == 13) {
                            lex.pos++
                            if (lex.peekByte() == 10) lex.pos++
                        } else if (lex.peekByte() == 10) {
                            lex.pos++
                        }
                        @Suppress("UNCHECKED_CAST")
                        return@withWindow number to PStream(value as Map<String, Any?>, offset + lex.pos, number, generation)
                    }
                }
                number to value
            }
        } catch (_: PdfSyntax) {
            null
        }
    }

    internal fun getObject(number: Int): Any? {
        if (objects.containsKey(number)) return objects[number]
        val entry = xref[number] ?: return null
        val value: Any? = when (entry.type) {
            1 -> readIndirectAt(entry.a)?.takeIf { it.first == number }?.second?.let { v ->
                val sec = security
                if (sec == null || number == encryptObject) v else decryptValue(sec, v, number, entry.b)
            }
            2 -> objectFromStream(entry.a.toInt(), number) // what is inside an object stream is protected by the stream, not string by string
            else -> null
        }
        if (objects.size > 40_000) objects.clear()
        objects[number] = value
        return value
    }

    private fun objectFromStream(streamNumber: Int, objectNumber: Int): Any? {
        val stm = if (objStreams.containsKey(streamNumber)) objStreams[streamNumber] else loadObjStm(streamNumber).also { objStreams[streamNumber] = it }
        stm ?: return null
        var slot = -1
        for (i in stm.numbers.indices) if (stm.numbers[i] == objectNumber) { slot = i; break }
        if (slot < 0) return null
        val lexer = PdfLexer(stm.data, stm.first + stm.offsets[slot])
        return try { lexer.parseValue() } catch (_: Exception) { null }
    }

    private fun loadObjStm(streamNumber: Int): ObjStm? {
        val stream = getObject(streamNumber) as? PStream ?: return null
        val data = decode(stream) ?: return null
        val count = (resolve(stream.dict["N"]) as? Number)?.toInt() ?: return null
        val first = (resolve(stream.dict["First"]) as? Number)?.toInt() ?: return null
        if (count < 0 || count > 1_000_000) return null
        val lexer = PdfLexer(data)
        val numbers = IntArray(count)
        val offsets = IntArray(count)
        return try {
            for (i in 0 until count) {
                numbers[i] = lexer.readLong().toInt()
                offsets[i] = lexer.readLong().toInt()
            }
            ObjStm(data, first, numbers, offsets)
        } catch (_: Exception) {
            null
        }
    }

    internal fun resolve(value: Any?): Any? {
        var current = value
        var hops = 0
        while (current is PRef && hops++ < 32) current = getObject(current.num)
        return if (current is PRef) null else current
    }

    @Suppress("UNCHECKED_CAST")
    internal fun asDict(value: Any?): Map<String, Any?>? = when (value) {
        is PStream -> value.dict
        is Map<*, *> -> value as Map<String, Any?>
        else -> null
    }

    // ---- streams ---------------------------------------------------------------------------------------

    private fun rawBytes(stream: PStream): ByteArray? {
        val bytes = rawBytesStored(stream) ?: return null
        return decryptStreamBytes(stream, bytes)
    }

    private fun decryptValue(sec: PdfSecurity, v: Any?, number: Int, generation: Int): Any? = when (v) {
        is PString -> PString(sec.decryptString(v.bytes, number, generation))
        is List<*> -> v.map { decryptValue(sec, it, number, generation) }
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            // A signature's /Contents is the signature itself; it is never encrypted.
            val signature = v.containsKey("ByteRange") || (v["Type"] as? PName)?.value == "Sig"
            for ((k, x) in v) out[k as String] = if (signature && k == "Contents") x else decryptValue(sec, x, number, generation)
            out
        }
        is PStream -> {
            @Suppress("UNCHECKED_CAST")
            PStream(decryptValue(sec, v.dict, number, generation) as Map<String, Any?>, v.dataStart, v.objNum, v.objGen)
        }
        else -> v
    }

    /** Decrypts a stream's stored bytes unless it is one that is never encrypted (cross-reference streams, or one with an Identity crypt filter). */
    private fun decryptStreamBytes(stream: PStream, bytes: ByteArray): ByteArray {
        val sec = security ?: return bytes
        if (stream.objNum < 0 || stream.objNum == encryptObject) return bytes
        val type = (resolve(stream.dict["Type"]) as? PName)?.value
        if (type == "XRef") return bytes
        if (type == "Metadata" && !sec.encryptMetadata) return bytes
        var method = sec.defaultStreamMethod
        val filterValue = resolve(stream.dict["Filter"] ?: stream.dict["F"])
        val first = when (filterValue) { is PName -> filterValue.value; is List<*> -> (resolve(filterValue.firstOrNull()) as? PName)?.value; else -> null }
        if (first == "Crypt") {
            val parmValue = resolve(stream.dict["DecodeParms"] ?: stream.dict["DP"])
            val parms = asDict(if (parmValue is List<*>) resolve(parmValue.firstOrNull()) else parmValue)
            method = sec.methodNamed((resolve(parms?.get("Name")) as? PName)?.value) ?: PdfSecurity.Method.NONE
        }
        return sec.decryptStream(bytes, stream.objNum, stream.objGen, method)
    }

    private fun rawBytesStored(stream: PStream): ByteArray? {
        val declared = (resolve(stream.dict["Length"]) as? Number)?.toLong()
        if (declared != null && declared in 0..MAX_STREAM_BYTES) {
            val bytes = src.read(stream.dataStart, declared.toInt())
            if (bytes.size.toLong() == declared) return bytes
        }
        // Missing or wrong /Length: look for the endstream marker.
        val output = ByteArrayOutputStream()
        var position = stream.dataStart
        val marker = "endstream".toByteArray(StandardCharsets.ISO_8859_1)
        while (position < src.length && output.size() < MAX_STREAM_BYTES) {
            val chunk = src.read(position, 256 * 1024)
            if (chunk.isEmpty()) break
            output.write(chunk)
            val all = output.toByteArray()
            val at = indexOf(all, marker)
            if (at >= 0) {
                var end = at
                if (end > 0 && all[end - 1] == 10.toByte()) end--
                if (end > 0 && all[end - 1] == 13.toByte()) end--
                return all.copyOf(end)
            }
            position += chunk.size
        }
        return null
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /** FlateDecode (with PNG predictors) or no filter. Anything else returns null. */
    internal fun decode(stream: PStream): ByteArray? {
        var data = rawBytes(stream) ?: return null
        val filterValue = resolve(stream.dict["Filter"] ?: stream.dict["F"])
        val filters = when (filterValue) {
            null -> emptyList()
            is PName -> listOf(filterValue.value)
            is List<*> -> filterValue.map { (resolve(it) as? PName)?.value ?: return null }
            else -> return null
        }
        val parmValue = resolve(stream.dict["DecodeParms"] ?: stream.dict["DP"])
        for ((i, filter) in filters.withIndex()) {
            if (filter == "Crypt") continue // handled when the bytes were read
            if (filter != "FlateDecode" && filter != "Fl") return null
            data = inflate(data) ?: return null
            val parms = when (parmValue) {
                is List<*> -> asDict(resolve(parmValue.getOrNull(i)))
                else -> asDict(parmValue)
            }
            data = applyPredictor(data, parms) ?: return null
        }
        return data
    }

    private fun inflate(input: ByteArray): ByteArray? {
        val inflater = Inflater()
        try {
            inflater.setInput(input)
            val output = ByteArrayOutputStream(maxOf(1024, input.size * 3))
            val buffer = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val count = try {
                    inflater.inflate(buffer)
                } catch (_: java.util.zip.DataFormatException) {
                    break
                }
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                output.write(buffer, 0, count)
                if (output.size() > MAX_INFLATED_BYTES) return null
            }
            return if (output.size() == 0 && input.isNotEmpty()) null else output.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun applyPredictor(data: ByteArray, parms: Map<String, Any?>?): ByteArray? {
        val predictor = (resolve(parms?.get("Predictor")) as? Number)?.toInt() ?: 1
        if (predictor <= 1) return data
        if (predictor < 10) return null // TIFF predictor is not supported
        val columns = (resolve(parms?.get("Columns")) as? Number)?.toInt() ?: 1
        val colors = (resolve(parms?.get("Colors")) as? Number)?.toInt() ?: 1
        val bits = (resolve(parms?.get("BitsPerComponent")) as? Number)?.toInt() ?: 8
        val rowBytes = (colors * bits * columns + 7) / 8
        val bpp = maxOf(1, (colors * bits + 7) / 8)
        if (rowBytes <= 0) return null
        val rows = data.size / (rowBytes + 1)
        val output = ByteArray(rows * rowBytes)
        var previous = ByteArray(rowBytes)
        var line = ByteArray(rowBytes)
        for (r in 0 until rows) {
            val base = r * (rowBytes + 1)
            val filter = data[base].toInt()
            System.arraycopy(data, base + 1, line, 0, rowBytes)
            when (filter) {
                0 -> Unit
                1 -> for (i in bpp until rowBytes) line[i] = (line[i] + line[i - bpp]).toByte()
                2 -> for (i in 0 until rowBytes) line[i] = (line[i] + previous[i]).toByte()
                3 -> for (i in 0 until rowBytes) {
                    val left = if (i >= bpp) line[i - bpp].toInt() and 0xFF else 0
                    line[i] = (line[i] + ((left + (previous[i].toInt() and 0xFF)) / 2)).toByte()
                }
                4 -> for (i in 0 until rowBytes) {
                    val a = if (i >= bpp) line[i - bpp].toInt() and 0xFF else 0
                    val b = previous[i].toInt() and 0xFF
                    val c = if (i >= bpp) previous[i - bpp].toInt() and 0xFF else 0
                    val p = a + b - c
                    val pa = Math.abs(p - a)
                    val pb = Math.abs(p - b)
                    val pc = Math.abs(p - c)
                    val predicted = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                    line[i] = (line[i] + predicted).toByte()
                }
                else -> return null
            }
            System.arraycopy(line, 0, output, r * rowBytes, rowBytes)
            val swap = previous
            previous = line
            line = swap
        }
        return output
    }

    // ---- text strings ----------------------------------------------------------------------------------

    internal fun text(value: Any?): String? {
        val bytes = (value as? PString)?.bytes ?: return null
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        val builder = StringBuilder(bytes.size)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            builder.append(if (v in 0x80..0xA0) PDF_DOC_HIGH[v - 0x80] else v.toChar())
        }
        return builder.toString()
    }

    private companion object {
        const val MAX_OUTLINE_ENTRIES = 20_000
        const val MAX_OUTLINE_DEPTH = 24
        const val MAX_PAGES = 200_000
        const val MAX_WINDOW = 16 * 1024 * 1024
        const val MAX_STREAM_BYTES = 64L * 1024 * 1024
        const val MAX_INFLATED_BYTES = 256 * 1024 * 1024

        /** PDFDocEncoding 0x80..0xA0 (the rest of the range matches Latin-1). */
        val PDF_DOC_HIGH = charArrayOf(
            '•', '†', '‡', '…', '—', '–', 'ƒ', '⁄',
            '‹', '›', '−', '‰', '„', '“', '”', '‘',
            '’', '‚', '™', 'ﬁ', 'ﬂ', 'Ł', 'Œ', 'Š',
            'Ÿ', 'Ž', 'ı', 'ł', 'œ', 'š', 'ž', '�',
            '€'
        )
    }
}
