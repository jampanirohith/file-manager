package com.example.universalviewer.archive

import com.example.universalviewer.ArchivePolicy
import com.example.universalviewer.archive.ArchiveException.Kind
import com.example.universalviewer.io.BytesRandomAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** The shared extraction rules, exercised against an in-memory destination so "nothing escapes, nothing is overwritten" is *tested*. */
class ArchiveExtractorTest {

    // ---- fakes --------------------------------------------------------------------------------------------

    private class FakeBackend(val items: List<Pair<ArchiveEntryInfo, ByteArray>>, override val serialized: Boolean = false) : ArchiveBackend {
        override val format = "fake"
        override val entries = items.map { it.first }
        override val truncated = false
        override val hasPassword = false
        override fun usePassword(password: CharArray) {}
        override fun close() {}
        var opened = 0
        override fun openEntry(entry: ArchiveEntryInfo, maxBytes: Long, cancelled: () -> Boolean): InputStream {
            opened++
            val data = items.first { it.first === entry }.second
            return object : InputStream() {
                private val inner = ByteArrayInputStream(data)
                private var total = 0L
                override fun read(): Int = inner.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = inner.read(b, off, len)
                    if (n > 0) { total += n; if (total > maxBytes) throw ArchiveException(Kind.LIMIT, "limit") }
                    return n
                }
            }
        }
    }

    private class MemorySink : ArchiveExtractor.Sink {
        val folders = LinkedHashSet<String>()
        val files = LinkedHashMap<String, ByteArray>()
        val discarded = ArrayList<String>()
        /** Names that already exist in the destination before extraction, to prove nothing is overwritten. */
        val preexisting = HashSet<String>()

        override fun directory(parts: List<String>) { for (i in 1..parts.size) folders.add(parts.take(i).joinToString("/")) }
        override fun createFile(parent: List<String>, wantedName: String): ArchiveExtractor.Target {
            var name = wantedName
            var n = 1
            fun path() = (parent + name).joinToString("/")
            while (path() in files || path() in preexisting) { n++; name = wantedName.substringBeforeLast('.') + " ($n)." + wantedName.substringAfterLast('.', "") }
            val key = path()
            val out = ByteArrayOutputStream()
            files[key] = ByteArray(0)
            return object : ArchiveExtractor.Target {
                override val name = name
                override val stream: OutputStream = object : OutputStream() {
                    override fun write(b: Int) { out.write(b) }
                    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
                    override fun close() { files[key] = out.toByteArray() }
                }
                override fun discard() { files.remove(key); discarded.add(key) }
            }
        }
    }

    private fun file(name: String, data: String = "data of $name", encrypted: Boolean = false) =
        ArchiveEntryInfo(name, data.length.toLong(), false, encrypted) to data.toByteArray()
    private fun dir(name: String) = ArchiveEntryInfo(name, -1, true) to ByteArray(0)

    private fun run(vararg items: Pair<ArchiveEntryInfo, ByteArray>, selection: Set<String>? = null, guard: ArchivePolicy.Guard = ArchivePolicy.Guard(1_000_000),
                    sink: MemorySink = MemorySink(), cancelled: () -> Boolean = { false }): Pair<ArchiveExtractor.Result, MemorySink> {
        val backend = FakeBackend(items.toList())
        return ArchiveExtractor(backend, guard, sink, passwordsSupported = false).run(selection, cancelled) to sink
    }

    // ---- tests --------------------------------------------------------------------------------------------

    @Test fun unsafePathsAreSkippedAndNothingEscapesTheDestination() {
        val (r, sink) = run(
            file("../evil.txt"), file("a/../../evil2.txt"), file("/abs/passwd"), file("C:/windows/x.txt"), file("c:\\temp\\y.txt"),
            file("ok/../../x.txt"), file("a\u0000b.txt"), file("safe/fine.txt")
        )
        assertEquals(7, r.skippedUnsafe)
        assertEquals(setOf("safe/fine.txt"), sink.files.keys)
        assertTrue(sink.files.keys.none { it.contains("..") || it.startsWith("/") || it.contains(':') })
        assertEquals(1, r.files)
    }

    @Test fun duplicateNamesGetUniqueNamesInsteadOfOverwriting() {
        val sink = MemorySink().apply { preexisting.add("keep.txt") }
        val (r, s) = run(file("dup.txt", "one"), file("dup.txt", "two"), file("keep.txt", "new"), sink = sink)
        assertEquals(3, r.files)
        assertEquals(3, s.files.size)
        assertEquals(setOf("one", "two"), s.files.filterKeys { it.startsWith("dup") }.values.map { String(it) }.toSet())
        assertFalse("an existing file is never replaced", s.files.containsKey("keep.txt"))
    }

    @Test fun selectedFoldersIncludeTheirContentAndSelectedFilesOnlyThemselves() {
        val items = arrayOf(dir("docs/"), file("docs/a.txt"), file("docs/sub/b.txt"), file("other/c.txt"), file("docs2/d.txt"), file("e.txt"))
        val (r, s) = run(*items, selection = setOf("docs/", "e.txt"))
        assertEquals(setOf("docs/a.txt", "docs/sub/b.txt", "e.txt"), s.files.keys)
        assertEquals(3, r.files)
        assertFalse("a folder named like a prefix must not be pulled in (docs2 is not docs)", s.files.keys.any { it.startsWith("docs2") })
    }

    @Test fun foldersAreCreatedIncludingEmptyOnesWithoutEscaping() {
        val (_, s) = run(dir("empty/"), file("a/b/c.txt"))
        assertTrue(s.folders.containsAll(listOf("empty", "a", "a/b")))
    }

    @Test fun skippedEntriesAreNeverRead() {
        val backend = FakeBackend(listOf(file("a.txt"), file("b.txt"), file("../x.txt")))
        ArchiveExtractor(backend, ArchivePolicy.Guard(1000), MemorySink(), false).run(setOf("a.txt"), { false })
        assertEquals("only the selected, safe file costs a read", 1, backend.opened)
    }

    @Test fun anOversizedDeclaredEntryStopsTheRunBeforeReading() {
        val guard = ArchivePolicy.Guard(1000, maxEntryBytes = 10)
        val big = ArchiveEntryInfo("big.bin", 11, false) to ByteArray(11)
        try { run(file("small.txt", "x"), big, guard = guard); fail("limit") } catch (e: ArchivePolicy.LimitException) { assertTrue(e.reason.contains("larger")) }
    }

    @Test fun actuallyDecodedBytesAreCountedNotTheDeclaredSize() {
        // The header claims 5 bytes, the data is 5000: the guard counts what is written and stops.
        val liar = ArchiveEntryInfo("liar.bin", 5, false) to ByteArray(5000)
        val guard = ArchivePolicy.Guard(1_000_000, maxEntryBytes = 100)
        val sink = MemorySink()
        try { run(liar, guard = guard, sink = sink); fail("limit") }
        catch (_: ArchivePolicy.LimitException) { } catch (_: ArchiveException) { }
        assertFalse("the half-written file is discarded", sink.files.containsKey("liar.bin"))
        assertEquals(listOf("liar.bin"), sink.discarded)
    }

    @Test fun theEntryCountLimitIsEnforced() {
        val guard = ArchivePolicy.Guard(1_000_000, maxEntries = 5)
        try { run(*Array(10) { file("f$it.txt") }, guard = guard); fail("limit") } catch (e: ArchivePolicy.LimitException) { assertTrue(e.reason.contains("entries")) }
    }

    @Test fun anExpansionBombIsStoppedByTheRatioCheck() {
        // Declared small, huge in fact: > 256 MB out of a 10 KB archive.
        val guard = ArchivePolicy.Guard(10_000)
        guard.startEntry(-1)
        try { guard.addBytes(300L * 1024 * 1024); fail("ratio") } catch (e: ArchivePolicy.LimitException) { assertTrue(e.reason.contains("bomb")) }
    }

    @Test fun cancellationDiscardsTheFileInProgressAndKeepsTheFinishedOnes() {
        var chunks = 0
        val big = ArchiveEntryInfo("big.bin", 500_000, false) to ByteArray(500_000)
        val sink = MemorySink()
        val backend = FakeBackend(listOf(file("first.txt", "done"), big, file("never.txt")))
        val r = ArchiveExtractor(backend, ArchivePolicy.Guard(10_000_000), sink, false).run(null, { chunks > 3 }) { _, _, _ -> chunks++ }
        assertTrue(r.cancelled)
        assertEquals(setOf("first.txt"), sink.files.keys)
        assertEquals(listOf("big.bin"), sink.discarded)
    }

    @Test fun encryptedZipEntriesAreCountedAndSkippedWhenPasswordsAreNotSupported() {
        val (r, s) = run(file("secret.txt", encrypted = true), file("plain.txt"))
        assertEquals(1, r.skippedEncrypted)
        assertEquals(setOf("plain.txt"), s.files.keys)
    }

    @Test fun anEntryThatNeedsAPasswordTheBackendLacksIsSkippedNotFatal() {
        val items = listOf(file("a.txt"), file("b.txt"))
        val backend = object : ArchiveBackend by FakeBackend(items) {
            override val entries = items.map { it.first }
            override fun openEntry(entry: ArchiveEntryInfo, maxBytes: Long, cancelled: () -> Boolean): InputStream =
                if (entry.name == "a.txt") throw ArchiveException(Kind.PASSWORD_REQUIRED, "pw") else ByteArrayInputStream("ok".toByteArray())
        }
        val sink = MemorySink()
        val r = ArchiveExtractor(backend, ArchivePolicy.Guard(1000), sink, passwordsSupported = true).run(null, { false })
        assertEquals(1, r.skippedEncrypted)
        assertEquals(setOf("b.txt"), sink.files.keys)
    }

    @Test fun nestedArchivesAndSymlinkLikeFilesAreJustFiles() {
        val link = ArchiveEntryInfo("link.txt", 8, false, isSymlink = true) to "real.txt".toByteArray()
        val (r, s) = run(file("inner.zip", "PK"), file("inner.7z", "7z"), link)
        assertEquals(3, r.files)
        assertEquals("real.txt", String(s.files["link.txt"]!!))   // link text written as a plain file; no link is created
    }

    // ---- real 7z archives through the same pipeline --------------------------------------------------------

    private fun sevenZ(name: String, password: String? = null): SevenZBackend {
        val data = javaClass.getResourceAsStream("/seven_z/$name")!!.use { it.readBytes() }
        return SevenZBackend.open(BytesRandomAccess(data), name, password?.toCharArray(), ArchivePolicy.MAX_LISTING_ENTRIES)
    }

    @Test fun aRealHostileSevenZArchiveExtractsOnlyItsSafeFile() {
        sevenZ("hostile_paths.7z").use { b ->
            val sink = MemorySink()
            val r = ArchiveExtractor(b, ArchivePolicy.Guard(1000), sink, true).run(null, { false })
            assertEquals(1, r.files)
            assertTrue(sink.files.keys.none { it.contains("..") || it.startsWith("/") })
            assertTrue("traversal and absolute entries were counted as skipped", r.skippedUnsafe >= 2)
            assertEquals("fine", String(sink.files["fine.txt"]!!).trim())
        }
    }

    @Test fun aRealSevenZExtractsEverythingWithDuplicatesKeptApart() {
        sevenZ("hostile_names.7z").use { b ->
            val sink = MemorySink()
            ArchiveExtractor(b, ArchivePolicy.Guard(1000), sink, true).run(null, { false })
            assertEquals("both dup.txt entries survive under different names", 2, sink.files.keys.count { it.startsWith("dup") })
            assertTrue(sink.files.keys.none { it.contains("..") })
        }
    }

    @Test fun anEncryptedSevenZExtractsOnceThePasswordIsKnownAndSkipsWithoutIt() {
        sevenZ("enc_content.7z").use { b ->
            val without = MemorySink()
            val r1 = ArchiveExtractor(b, ArchivePolicy.Guard(100_000), without, true).run(null, { false })
            assertTrue(r1.skippedEncrypted >= 1)
            assertTrue(without.files.isEmpty() || without.files.values.all { it.isEmpty() })
            b.usePassword("secret".toCharArray())
            val with = MemorySink()
            val r2 = ArchiveExtractor(b, ArchivePolicy.Guard(100_000), with, true).run(null, { false })
            assertEquals(0, r2.skippedEncrypted)
            assertTrue(with.files.containsKey("docs/readme.txt"))
        }
    }

    @Test fun theZeroBombIsCappedByTheGuardBeforeItFillsTheDisk() {
        sevenZ("zeros64m.7z").use { b ->
            val sink = MemorySink()
            val guard = ArchivePolicy.Guard(archiveSizeBytes = 10_028, maxEntryBytes = 1_000_000)
            try { ArchiveExtractor(b, guard, sink, true).run(null, { false }); fail("per-entry limit") } catch (_: ArchivePolicy.LimitException) { }
            assertTrue("nothing beyond the limit was kept", sink.files.values.all { it.size <= 1_000_000 + 65_536 })
        }
    }
}
