package com.example.universalviewer.archive

import com.example.universalviewer.ArchivePolicy
import com.example.universalviewer.archive.ArchiveException.Kind
import com.example.universalviewer.io.BytesRandomAccess
import com.example.universalviewer.zip.ZipArchive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** ZIP through the shared backend contract: same listing and limits as the original reader, failures in the shared vocabulary. */
class ZipBackendTest {
    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((n, d) in entries) { z.putNextEntry(ZipEntry(n)); z.write(d); z.closeEntry() } }
        return out.toByteArray()
    }
    private fun backend(bytes: ByteArray) = ZipBackend(ZipArchive.open(BytesRandomAccess(bytes), maxEntries = 1000, truncate = true))

    @Test fun listsAndReadsLikeTheOriginalReader() {
        backend(zip("a.txt" to "hello".toByteArray(), "dir/b.txt" to "world".toByteArray(), "dir/" to ByteArray(0))).use { b ->
            assertEquals(listOf("a.txt", "dir/b.txt", "dir/"), b.entries.map { it.name })
            assertTrue(b.entries.last().isDirectory)
            assertEquals("hello", String(b.openEntry(b.entries[0], 100).use { it.readBytes() }))
            assertEquals("ZIP", b.format)
            assertFalse("ZIP reads may overlap, as before", b.serialized)
        }
    }

    @Test fun theSizeLimitComesBackAsALimitFailure() {
        backend(zip("big.bin" to ByteArray(10_000))).use { b ->
            try { b.openEntry(b.entries[0], 100).use { it.readBytes() }; fail("limit") }
            catch (e: ArchiveException) { assertEquals(Kind.LIMIT, e.kind) }
        }
    }

    @Test fun theSharedExtractorGivesTheSameResultAsBefore() {
        backend(zip("keep/a.txt" to "A".toByteArray(), "../evil.txt" to "E".toByteArray(), "b.txt" to "B".toByteArray())).use { b ->
            val files = LinkedHashMap<String, String>()
            val sink = object : ArchiveExtractor.Sink {
                override fun directory(parts: List<String>) {}
                override fun createFile(parent: List<String>, wantedName: String): ArchiveExtractor.Target {
                    val key = (parent + wantedName).joinToString("/")
                    val out = ByteArrayOutputStream()
                    return object : ArchiveExtractor.Target {
                        override val name = wantedName
                        override val stream = object : java.io.OutputStream() {
                            override fun write(x: Int) { out.write(x) }
                            override fun close() { files[key] = String(out.toByteArray()) }
                        }
                        override fun discard() { files.remove(key) }
                    }
                }
            }
            val r = ArchiveExtractor(b, ArchivePolicy.Guard(10_000), sink, false).run(null, { false })
            assertEquals(mapOf("keep/a.txt" to "A", "b.txt" to "B"), files)
            assertEquals(1, r.skippedUnsafe)
        }
    }
}
