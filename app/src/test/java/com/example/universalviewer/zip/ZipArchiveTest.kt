package com.example.universalviewer.zip

import com.example.universalviewer.io.BytesRandomAccess
import com.example.universalviewer.NaturalSort
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipArchiveTest {

    private fun resource(name: String): ByteArray =
        javaClass.getResourceAsStream("/fixtures/$name")!!.use { it.readBytes() }

    private fun makeZip(vararg entries: Pair<String, ByteArray>, stored: Set<String> = emptySet()): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, data) in entries) {
                val e = ZipEntry(name)
                if (name in stored) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.compressedSize = data.size.toLong()
                    val crc = java.util.zip.CRC32(); crc.update(data); e.crc = crc.value
                }
                z.putNextEntry(e)
                z.write(data)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun listsAndReadsDeflatedAndStored() {
        val text = "hello world\n".repeat(100).toByteArray()
        val bin = ByteArray(5000) { (it * 31).toByte() }
        val zip = makeZip("a.txt" to text, "dir/b.bin" to bin, "dir/sub/ünï-文件.txt" to "unicode".toByteArray(), stored = setOf("dir/b.bin"))
        ZipArchive.open(BytesRandomAccess(zip)).use { a ->
            assertEquals(3, a.entries.size)
            assertArrayEquals(text, a.readBytes(a.find("a.txt")!!, 1 shl 20))
            assertArrayEquals(bin, a.readBytes(a.find("dir/b.bin")!!, 1 shl 20))
            assertEquals("unicode", String(a.readBytes(a.find("dir/sub/ünï-文件.txt")!!, 1000)))
            assertEquals(0, a.find("dir/b.bin")!!.method)
            assertEquals(8, a.find("a.txt")!!.method)
        }
    }

    @Test fun zip64Archive() {
        ZipArchive.open(BytesRandomAccess(resource("zip64.zip"))).use { a ->
            assertEquals(2, a.entries.size)
            val big = a.readBytes(a.find("big.txt")!!, 1 shl 20)
            assertEquals(3000, big.size)
            assertEquals("abcabc", String(big, 0, 6))
            assertEquals("small", String(a.readBytes(a.find("small.txt")!!, 100)))
        }
    }

    @Test fun rejectsNonZip() {
        try {
            ZipArchive.open(BytesRandomAccess("not a zip at all, definitely not".toByteArray()))
            fail("should throw")
        } catch (_: ZipFormatException) { }
    }

    @Test fun limitStopsOversizedEntry() {
        val zip = makeZip("big.txt" to ByteArray(10_000))
        ZipArchive.open(BytesRandomAccess(zip)).use { a ->
            try {
                a.readBytes(a.find("big.txt")!!, 1000)
                fail("should refuse")
            } catch (_: ZipLimitException) { }
        }
    }

    @Test fun zipSlipPathsAreRejected() {
        ZipArchive.open(BytesRandomAccess(resource("evil.zip"))).use { a ->
            val safe = a.entries.mapNotNull { ZipPaths.safeRelative(it.name) }
            assertEquals(listOf("ok/fine.txt"), safe)
        }
        assertNull(ZipPaths.safeRelative("a/../../b"))
        assertNull(ZipPaths.safeRelative("/etc/passwd"))
        assertNull(ZipPaths.safeRelative("..\\x"))
        assertNull(ZipPaths.safeRelative("c:/x"))
        assertEquals("a/b", ZipPaths.safeRelative("./a//b"))
    }

    @Test fun bombIsRefused() {
        ZipArchive.open(BytesRandomAccess(resource("bomb.zip"))).use { a ->
            assertNotNull(ZipSafety.extractionProblem(a))
        }
    }

    @Test fun naturalOrdering() {
        val names = listOf("page10.jpg", "page2.jpg", "Page1.jpg", "page01.jpg", "page100.jpg", "a.jpg")
        assertEquals(listOf("a.jpg", "Page1.jpg", "page01.jpg", "page2.jpg", "page10.jpg", "page100.jpg"), names.sortedWith { a, b -> NaturalSort.compare(a, b) })
    }

    @Test fun macJunkIsDetected() {
        assertTrue(ZipPaths.isHiddenJunk("__MACOSX/x/._a.jpg"))
        assertTrue(ZipPaths.isHiddenJunk("dir/.DS_Store"))
        assertFalse(ZipPaths.isHiddenJunk("dir/a.jpg"))
    }
}
