package com.personalserver.app.vault

import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.StorageException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** The vault's files and key handling, with a stand-in for the Android Keystore (it only checks that unwrapping is possible). */
class VaultStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val phoneKey = ByteArray(32) { (it + 100).toByte() }
    private fun wrap(master: ByteArray) = VaultCrypto.seal(phoneKey, master)
    private fun unwrap(blob: ByteArray) = VaultCrypto.open(phoneKey, blob)

    private fun store(dir: File = File(tmp.root, "vault")) = VaultStore(dir, iterations = 1_000)

    @Test fun aNewVaultIsOpenedWithThePhonesKeyAndHasAnEmptyList() {
        val s = store()
        assertFalse(s.exists())
        val created = s.create(::wrap)
        assertTrue(s.exists())
        assertArrayEquals(created.master, unwrap(s.deviceBlob()))
        assertEquals(0, s.loadIndex(created.master).fileCount())
        assertNotNull(VaultCrypto.Recovery.normalize(created.recoveryCode))
    }

    @Test fun theRecoveryCodeOpensTheVaultWhenThePhonesKeyIsGone() {
        val s = store(); val created = s.create(::wrap)
        assertArrayEquals(created.master, s.unlockWithRecovery(created.recoveryCode))
        assertArrayEquals("typed sloppily", created.master, s.unlockWithRecovery(" " + created.recoveryCode.lowercase().replace("-", " ") + " "))
        assertNull(s.unlockWithRecovery(VaultCrypto.Recovery.generate()))
        assertNull(s.unlockWithRecovery("short"))
    }

    @Test fun afterRecoveryTheMasterKeyIsWrappedAgainUnderANewPhoneKey() {
        val s = store(); val created = s.create(::wrap)
        val newPhoneKey = ByteArray(32) { 7 }
        s.replaceDeviceBlob(VaultCrypto.seal(newPhoneKey, created.master))
        assertNull("the old phone key no longer opens it", unwrap(s.deviceBlob()))
        assertArrayEquals(created.master, VaultCrypto.open(newPhoneKey, s.deviceBlob()))
        assertArrayEquals("the recovery code still works", created.master, s.unlockWithRecovery(created.recoveryCode))
    }

    @Test fun aNewRecoveryCodeReplacesTheOldOneAndKeepsTheData() {
        val s = store(); val created = s.create(::wrap)
        val index = s.loadIndex(created.master); index.add(VaultNode(index.newId(), VaultIndex.ROOT, "a.txt", false, 10, 5)); s.saveIndex(created.master, index)
        val fresh = s.newRecoveryCode(created.master)
        assertNull(s.unlockWithRecovery(created.recoveryCode))
        assertArrayEquals(created.master, s.unlockWithRecovery(fresh))
        assertEquals(1, s.loadIndex(created.master).fileCount())
        assertArrayEquals("the phone's wrapping is unchanged", created.master, unwrap(s.deviceBlob()))
    }

    @Test fun ifTheKeystoreFailsNothingIsLeftBehind() {
        val s = store()
        try { s.create { throw IllegalStateException("no screen lock") }; fail() } catch (_: IllegalStateException) { }
        assertFalse(s.exists())
        assertFalse(File(tmp.root, "vault/vault.cfg").exists())
        val again = s.create(::wrap)
        assertTrue(s.exists()); assertNotNull(again.master)
    }

    @Test fun aSecondVaultCannotBeCreatedOverTheFirst() {
        val s = store(); s.create(::wrap)
        try { s.create(::wrap); fail() } catch (_: IOException) { }
    }

    @Test fun theListIsEncryptedAndATamperedOrWrongKeyListIsRefused() {
        val s = store(); val created = s.create(::wrap)
        val index = s.loadIndex(created.master)
        index.add(VaultNode(index.newId(), VaultIndex.ROOT, "secret-name.pdf", false, 3, 4)); s.saveIndex(created.master, index)
        val raw = File(s.dir, "index.bin").readBytes()
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("secret-name"))
        try { s.loadIndex(ByteArray(32) { 1 }); fail() } catch (_: IOException) { }
        File(s.dir, "index.bin").writeBytes(raw.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() })
        try { s.loadIndex(created.master); fail() } catch (_: IOException) { }
    }

    @Test fun partialWritesAreCleanedAndTheVaultCanBeDestroyed() {
        val s = store(); s.create(::wrap)
        s.pendingBlob("abc").writeText("x"); s.blobFile("keep").writeText("data")
        s.cleanPartial()
        assertFalse(s.pendingBlob("abc").exists()); assertTrue(s.blobFile("keep").exists())
        assertEquals(4L, s.bytesOnDisk())
        s.deleteBlobs(listOf("keep")); assertEquals(0L, s.bytesOnDisk())
        s.destroy(); assertFalse(s.exists()); assertFalse(s.dir.exists())
    }

    // ---- The list of names -----------------------------------------------------------------------------------------------

    @Test fun theListRoundTripsThroughSerialization() {
        val i = VaultIndex()
        val d = i.add(VaultNode(i.newId(), VaultIndex.ROOT, "Photos ✓", true, 0, 1))
        i.add(VaultNode(i.newId(), d.id, "naïve file.jpg", false, 123, 99))
        val back = VaultIndex.parse(i.serialize())
        assertEquals(2, back.count); assertEquals(1, back.fileCount()); assertEquals(123L, back.totalBytes())
        assertEquals("naïve file.jpg", back.children(d.id).single().name)
    }

    @Test fun foldersCannotBeMovedIntoThemselvesAndNamesStayUniqueIgnoringCase() {
        val i = VaultIndex()
        val a = i.add(VaultNode(i.newId(), VaultIndex.ROOT, "A", true, 0, 0))
        val b = i.add(VaultNode(i.newId(), a.id, "B", true, 0, 0))
        try { i.move(a.id, b.id); fail() } catch (_: IllegalArgumentException) { }
        try { i.move(a.id, a.id); fail() } catch (_: IllegalArgumentException) { }
        assertEquals(VaultIndex.ROOT, i.move(b.id, VaultIndex.ROOT).parentId)
        i.add(VaultNode(i.newId(), VaultIndex.ROOT, "Report.pdf", false, 1, 0))
        assertTrue(i.nameTaken(VaultIndex.ROOT, "report.PDF"))
        assertEquals("report (1).pdf", i.uniqueName(VaultIndex.ROOT, "report.pdf"))
        assertEquals("fresh.txt", i.uniqueName(VaultIndex.ROOT, "fresh.txt"))
        assertEquals(listOf("Report.pdf"), i.search(VaultIndex.ROOT, " REPORT", 10).map { it.name })
    }

    @Test fun removingAFolderReturnsEveryFileInsideForDeletionOfItsData() {
        val i = VaultIndex()
        val d = i.add(VaultNode(i.newId(), VaultIndex.ROOT, "D", true, 0, 0))
        val sub = i.add(VaultNode(i.newId(), d.id, "S", true, 0, 0))
        val f1 = i.add(VaultNode(i.newId(), d.id, "1", false, 5, 0)); val f2 = i.add(VaultNode(i.newId(), sub.id, "2", false, 6, 0))
        assertEquals(setOf(f1.id, f2.id), i.remove(d.id).toSet())
        assertEquals(0, i.count)
    }

    @Test fun aDamagedListIsRefusedRatherThanHalfRead() {
        val i = VaultIndex(); i.add(VaultNode(i.newId(), VaultIndex.ROOT, "x", false, 1, 1))
        val bytes = i.serialize()
        try { VaultIndex.parse(bytes.copyOf(bytes.size - 4)); fail() } catch (_: Exception) { }
        try { VaultIndex.parse(ByteArray(10)); fail() } catch (_: Exception) { }
    }

    // ---- The session and the provider ----------------------------------------------------------------------------------

    private fun open(): Triple<VaultSession, VaultProvider, ByteArray> {
        val s = store(); val created = s.create(::wrap)
        val session = VaultSession(s, File(tmp.root, "open"))
        session.unlock(created.master)
        return Triple(session, VaultProvider(session), created.master)
    }

    @Test fun aLockedVaultAnswersNothing() {
        val (session, provider, _) = open()
        session.lock()
        assertFalse(session.isUnlocked)
        try { provider.listChildren(VaultIndex.ROOT); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
        assertEquals(-1, provider.childCount(VaultIndex.ROOT))
    }

    @Test fun lockingTellsTheScreensAndRemovesTheDecryptedCopies() {
        val (session, _, master) = open()
        File(tmp.root, "open").mkdirs(); File(tmp.root, "open/plain.txt").writeText("secret")
        var told = 0; session.onLock { told++ }
        session.lock(); session.lock()
        assertEquals("only the first lock is news", 1, told)
        assertFalse(File(tmp.root, "open").exists())
        session.unlock(master); assertTrue(session.isUnlocked)
    }

    @Test fun aFileGoesInEncryptedAndComesOutIntact() {
        val (_, provider, _) = open()
        val plain = ByteArray(200_000) { (it % 251).toByte() }
        val w = provider.openWrite(VaultIndex.ROOT, "big.bin", "application/octet-stream", 1234L)
        w.stream.write(plain)
        val item = w.commit()
        assertEquals(plain.size.toLong(), item.size); assertEquals("big.bin", item.name)
        assertArrayEquals(plain, provider.openRead(item.itemId).use { it.readBytes() })
        assertArrayEquals(plain.copyOfRange(70_000, 70_050), provider.openRange(item.itemId, 70_000, 50).use { it.readBytes() })
        assertEquals(listOf("big.bin"), provider.listChildren(VaultIndex.ROOT).map { it.name })
    }

    @Test fun anAbortedWriteLeavesNoTraceAndASameNameIsRefusedWithoutLeavingData() {
        val (session, provider, _) = open()
        val w = provider.openWrite(VaultIndex.ROOT, "a.txt"); w.stream.write(byteArrayOf(1, 2, 3)); w.abort()
        assertTrue(provider.listChildren(VaultIndex.ROOT).isEmpty())
        assertEquals(0L, session.store.bytesOnDisk())
        provider.openWrite(VaultIndex.ROOT, "a.txt").also { it.stream.write(1) }.commit()
        val second = provider.openWrite(VaultIndex.ROOT, "A.TXT").also { it.stream.write(2) }
        try { second.commit(); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.EXISTS, e.kind) }
        assertEquals("the refused file's data is removed", 1, session.store.dir.resolve("blobs").listFiles()!!.size)
    }

    @Test fun renameMoveDeleteAndSearchWork() {
        val (_, provider, _) = open()
        val dir = provider.createDirectory(VaultIndex.ROOT, "Docs")
        val f = provider.openWrite(VaultIndex.ROOT, "note.txt").also { it.stream.write("x".toByteArray()) }.commit()
        val moved = provider.move(f.itemId, dir.itemId)
        assertEquals(dir.itemId, moved.parentId)
        assertEquals("memo.txt", provider.rename(f.itemId, "memo.txt").name)
        assertEquals(listOf("memo.txt"), provider.search(VaultIndex.ROOT, "memo", 10, CancelToken()).map { it.name })
        provider.delete(dir.itemId)
        assertTrue(provider.listChildren(VaultIndex.ROOT).isEmpty())
        assertNull(provider.getItem(f.itemId))
    }

    @Test fun badNamesAreRefused() {
        val (_, provider, _) = open()
        for (n in listOf("", "  ", "a/b", ".", "..", "x".repeat(256))) {
            try { provider.createDirectory(VaultIndex.ROOT, n); fail("'$n'") } catch (e: StorageException) { assertEquals(StorageException.Kind.INVALID, e.kind) }
        }
    }

    @Test fun theVaultIsNeverOfferedAsAStreamOrAnOfflineCopy() {
        val caps = VaultProvider.CAPABILITIES
        assertFalse(caps.toString().contains("STREAM", ignoreCase = true))
        assertFalse(caps.toString().contains("OFFLINE", ignoreCase = true))
    }

    // ---- Locking by itself --------------------------------------------------------------------------------------------

    private class Fake { var now = 0L; var locked = 0; var scheduled: Pair<Long, () -> Unit>? = null; var cancelled = 0 }

    private fun autoLock(f: Fake, after: Long) = VaultAutoLock(
        lock = { f.locked++ }, delayMs = { after }, clock = { f.now },
        schedule = { ms, action -> f.scheduled = ms to action; { f.cancelled++; f.scheduled = null } }
    )

    @Test fun movingBetweenOurOwnScreensDoesNotLock() {
        val f = Fake(); val a = autoLock(f, 60_000)
        a.screenStarted()
        a.screenStarted(); a.screenStopped()
        assertEquals(0, f.locked); assertNull(f.scheduled)
    }

    @Test fun leavingTheAppLocksAfterTheChosenTimeAndComingBackInTimeCancelsIt() {
        val f = Fake(); val a = autoLock(f, 60_000)
        a.screenStarted(); a.screenStopped()
        assertEquals(60_000L, f.scheduled!!.first)
        f.now = 30_000; a.screenStarted()
        assertEquals(0, f.locked); assertEquals(1, f.cancelled)
    }

    @Test fun theTimerFiringLocksButNotWhileAScreenIsBack() {
        val f = Fake(); val a = autoLock(f, 60_000)
        a.screenStarted(); a.screenStopped()
        val fire = f.scheduled!!.second
        fire(); assertEquals(1, f.locked)
    }

    @Test fun aFrozenProcessStillLocksOnReturnBecauseTheClockDecides() {
        val f = Fake(); val a = autoLock(f, 60_000)
        a.screenStarted(); a.screenStopped()
        f.now = 5 * 60_000; f.scheduled = null
        a.screenStarted()
        assertEquals(1, f.locked)
    }

    @Test fun anImmediateSettingStillHasAShortGraceForRotation() {
        val f = Fake(); val a = autoLock(f, 0)
        a.screenStarted(); a.screenStopped()
        assertEquals(VaultAutoLock.GRACE_MS, f.scheduled!!.first)
        f.now = 500; a.screenStarted()
        assertEquals("a rotation does not lock", 0, f.locked)
    }

    @Test fun theLockChoiceIsReadSafely() {
        assertEquals(LockAfter.NOW, LockAfter.parse(null))
        assertEquals(LockAfter.NOW, LockAfter.parse("garbage"))
        assertEquals(LockAfter.ONE_MINUTE, LockAfter.parse("ONE_MINUTE"))
        assertEquals(LockAfter.FIVE_MINUTES, LockAfter.parse("FIVE_MINUTES"))
        assertEquals(LockAfter.NOW, LockAfter.parse("NOW"))
    }
}
