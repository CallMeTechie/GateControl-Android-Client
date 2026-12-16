package com.gatecontrol.android.drive.vault

import android.net.Uri
import com.gatecontrol.android.drive.DResult
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * Drive 1.37 (`vaultPurge`): a folder kept only here has no trash any more — a delete there is at once and for good
 * (the entry and everything below it out of the index, the files overwritten and deleted), and what an older version
 * put into its trash goes for good at the next start. Removing a whole folder overwrites its files and its sealed key.
 */
class DriveVaultLocalPurgeTest {

    private val vaultId = "Vt9bJm0n2QwErTyUiOpAsD"
    private val device = DriveVaultCrypto.newKeyPair()
    private val bytes = ByteArray(5000) { (it % 251).toByte() }
    private val uri = mockk<Uri>()
    private var now = 5000L

    private fun setup(dir: File, nodeId: Long = 10): Pair<DriveVaultLocalStore, DriveVaultLocalEdit> {
        val store = DriveVaultLocalStore(File(dir, "data"), File(dir, "keys"))
        store.put(DriveVaultLocalFolder("srv", vaultId, nodeId, 1, "mine:1", null, "dev", DriveVaultLocalFolder.State.LOCAL, since = 1000, changedAt = 1000))
        store.newKey(vaultId, nodeId, device.publicKey, null)
        val opener = object : DriveVaultLocalEdit.Opener {
            override fun describe(uri: Uri) = "Scan.pdf" to bytes.size.toLong()
            override fun open(uri: Uri): InputStream = ByteArrayInputStream(bytes)
        }
        return store to DriveVaultLocalEdit(store, opener) { now }
    }

    private fun gcdv(dir: File) = File(dir, "data").walkTopDown().count { it.name.endsWith(".gcdv") }

    @Test
    fun `a delete is at once and for good - the entry, what is below it and their files, no trash`(@TempDir dir: File) {
        val (store, edit) = setup(dir)
        val sub = (edit.newFolder(10, 10, "Belege") as DResult.Ok).value
        val a = (runBlocking { edit.add(10, sub, uri, "Quittung.pdf") } as DResult.Ok).value
        val b = (runBlocking { edit.add(10, 10, uri, "Brief.pdf") } as DResult.Ok).value
        val fileA = store.fileOf(store.get(10)!!, a)!!
        assertTrue(fileA.isFile)
        assertTrue(edit.purgeNow(10, sub) is DResult.Ok)
        val f = store.get(10)!!
        assertEquals(listOf(b), f.items.map { it.id })
        assertTrue(f.trash.isEmpty())
        assertFalse(fileA.exists())
        assertEquals(1, gcdv(dir))
        assertTrue(f.changedAt > 1000)
        // written so: a new store reads the same
        val again = DriveVaultLocalStore(File(dir, "data"), File(dir, "keys"))
        assertEquals(listOf(b), again.get(10)!!.items.map { it.id })
        // not an entry (any more): nothing changes
        assertTrue(edit.purgeNow(10, sub) is DResult.Failed)
    }

    @Test
    fun `a locked folder takes no delete`(@TempDir dir: File) {
        val (store, edit) = setup(dir)
        val a = (runBlocking { edit.add(10, 10, uri, "A.pdf") } as DResult.Ok).value
        store.setRevoked(vaultId, true)
        assertEquals("local_locked", (edit.purgeNow(10, a) as DResult.Failed).code)
        assertEquals(1, store.get(10)!!.items.size)
    }

    @Test
    fun `what lies in the trash of an older version goes for good, in every folder`(@TempDir dir: File) {
        val (store, edit) = setup(dir)
        val a = (runBlocking { edit.add(10, 10, uri, "A.pdf") } as DResult.Ok).value
        val b = (runBlocking { edit.add(10, 10, uri, "B.pdf") } as DResult.Ok).value
        edit.delete(10, a)
        edit.delete(10, b)
        assertEquals(2, store.get(10)!!.trash.size)
        assertEquals(2, gcdv(dir))
        assertEquals(2, store.purgeTrashAll())
        assertTrue(store.get(10)!!.trash.isEmpty())
        assertEquals(0, gcdv(dir))
        // nothing left: a second run does nothing
        assertEquals(0, store.purgeTrashAll())
    }

    @Test
    fun `wipe overwrites before it deletes`(@TempDir dir: File) {
        val (store, _) = setup(dir)
        val f = File(dir, "x.bin").apply { writeBytes(ByteArray(200_000) { 7 }) }
        store.wipe(f)
        assertFalse(f.exists())
        // a missing file is no error
        store.wipe(File(dir, "missing"))
    }

    @Test
    fun `removing a folder takes its files and its sealed key`(@TempDir dir: File) {
        val (store, edit) = setup(dir)
        runBlocking { edit.add(10, 10, uri, "A.pdf") }
        assertTrue(File(dir, "keys").walkTopDown().any { it.isFile && it.name.endsWith(".key") })
        store.remove(10)
        assertNull(store.get(10))
        assertEquals(0, gcdv(dir))
        assertFalse(File(dir, "keys").walkTopDown().any { it.isFile && it.name.endsWith(".key") })
    }
}
