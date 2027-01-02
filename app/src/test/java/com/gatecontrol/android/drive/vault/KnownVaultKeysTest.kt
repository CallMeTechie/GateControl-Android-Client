package com.gatecontrol.android.drive.vault

import com.gatecontrol.android.vault.VaultCheck
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Which key of a vault folder or Tresor notebook is written with, and when a person is asked. */
class KnownVaultKeysTest {
    @TempDir lateinit var dir: File
    private val file get() = File(dir, "known.bin")
    private fun xor(b: ByteArray) = ByteArray(b.size) { (b[it].toInt() xor 0x5a).toByte() }
    private val me = DriveVaultCrypto.newKeyPair()
    private val id = DriveVaultCrypto.newVaultId()

    /** The server: the vault's keys by version; [linked]: sealed by a holder of the one before. */
    private inner class Server(val prefix: String) {
        val keys = sortedMapOf<Int, KnownVaultKeys.Opened>()
        val current get() = keys.lastKey()
        fun add(linked: Boolean = true, tk: ByteArray = DriveVaultCrypto.newVaultKey()): ByteArray {
            val v = (keys.keys.maxOrNull() ?: 0) + 1
            val wrap = if (linked && v > 1) DriveVaultCrypto.wrapNext(tk, me.publicKey, keys.getValue(v - 1).tk, id, v, prefix) else DriveVaultCrypto.wrapKey(tk, me.publicKey, id, v, prefix = prefix)
            keys[v] = KnownVaultKeys.Opened(v, wrap, tk)
            return tk
        }
        /** An older state is brought back: only the versions up to [v]. */
        fun back(v: Int) = keys.keys.filter { it > v }.forEach(keys::remove)
    }

    private fun each(run: (Server, () -> KnownVaultKeys) -> Unit) {
        for (prefix in listOf(DriveVaultCrypto.PREFIX_DRIVE, DriveVaultCrypto.PREFIX_NOTES)) {
            file.delete()
            run(Server(prefix).apply { add() }) { KnownVaultKeys(file, prefix, ::xor, ::xor) }
        }
    }

    private fun KnownVaultKeys.sees(s: Server) = opened(id, s.keys.values.toList(), s.current, me.publicKey)
    private fun KnownVaultKeys.now(s: Server) = check(id, s.current, s.keys.getValue(s.current).tk)
    private fun KnownVaultKeys.writes(s: Server) = writable(id, s.current, s.keys.getValue(s.current).tk)
    private fun KnownVaultKeys.answer(s: Server, deny: Boolean = false) = s.keys.getValue(s.current).let { confirm(id, it.version, it.tk, code(it.version, it.tk), deny) }

    @Test
    fun `the vault comes to this phone, and keys that follow - no question, also two in a row, also after a start`() = each { s, start ->
        s.add()
        start().sees(s)
        s.add()
        s.add()
        val k = start()
        k.sees(s)
        assertNull(k.now(s))
        assertTrue(k.writes(s) && start().writes(s))
    }

    @Test
    fun `a key this phone cannot place - asked, confirmed or not`() = each { s, start ->
        start().sees(s)
        s.add(linked = false)
        val k = start()
        k.sees(s)
        assertEquals(VaultCheck.KEY, k.now(s))
        assertFalse(k.writes(s))
        assertTrue(k.answer(s, deny = true))
        val later = start()
        later.sees(s)
        assertEquals(VaultCheck.KEY, later.now(s))
        assertTrue(later.denied(id, s.current, s.keys.getValue(s.current).tk))
        assertFalse(later.confirm(id, s.current, s.keys.getValue(s.current).tk, "another"))
        assertTrue(later.answer(s))
        assertTrue(start().writes(s))
        // a key that only follows one nobody confirmed is not taken either
        s.add(linked = false)
        s.add()
        start().sees(s)
        assertEquals(VaultCheck.KEY, start().now(s))
    }

    @Test
    fun `an earlier key is back - asked, and a change on top of it is no exception`() = each { s, start ->
        s.add()
        start().sees(s)
        s.back(1)
        val k = start()
        k.sees(s)
        assertEquals(VaultCheck.EARLIER, k.now(s))
        s.add()
        k.sees(s)
        assertEquals(VaultCheck.KEY, k.now(s))
        assertFalse(k.writes(s))
        s.back(1)
        assertTrue(k.answer(s))
        s.add()
        k.sees(s)
        assertNull(k.now(s))
    }

    @Test
    fun `an earlier key is back for a while - the question ends when the right one is named again`() = each { s, start ->
        val second = s.add()
        start().sees(s)
        s.back(1)
        val k = start()
        k.sees(s)
        assertTrue(k.answer(s, deny = true))
        s.add(tk = second)
        k.sees(s)
        assertNull(k.now(s))
    }

    @Test
    fun `the record is damaged - asked about each vault, until it is confirmed`() = each { s, start ->
        start().sees(s)
        file.writeText("x")
        val k = start()
        k.sees(s)
        assertEquals(VaultCheck.KEY, k.now(s))
        // … also after the next start
        val again = start()
        again.sees(s)
        assertEquals(VaultCheck.KEY, again.now(s))
        assertTrue(again.answer(s))
        assertTrue(start().writes(s))
    }

    @Test
    fun `the record cannot be read for a moment - nothing is written, nothing learned`() = each { s, start ->
        start().sees(s)
        val kept = file.readBytes()
        file.delete()
        file.mkdirs()
        val k = start()
        s.add(linked = false)
        k.sees(s)
        assertTrue(k.onHold)
        assertNull(k.now(s))
        assertFalse(k.writes(s))
        file.delete()
        file.writeBytes(kept)
        k.sees(s)
        assertEquals(VaultCheck.KEY, k.now(s))
    }

    @Test
    fun `the Keystore does not answer for a moment - as if it could not be read, the record stays`() = each { s, start ->
        start().sees(s)
        val before = file.readBytes()
        for (e in listOf(java.security.ProviderException("busy"), java.security.InvalidKeyException("busy"), java.security.UnrecoverableKeyException("busy"))) {
            var busy = true
            val k = KnownVaultKeys(file, s.prefix, ::xor) { if (busy) throw e else xor(it) }
            k.sees(s)
            assertTrue(k.onHold && !k.writes(s) && k.now(s) == null)
            assertArrayEquals(before, file.readBytes())
            busy = false
            assertTrue(!k.onHold && k.writes(s))
        }
        // another checksum: damaged
        val k = KnownVaultKeys(file, s.prefix, ::xor) { throw javax.crypto.AEADBadTagException() }
        k.sees(s)
        assertEquals(VaultCheck.KEY, k.now(s))
    }

    @Test
    fun `never seen from the server - nothing is asked and nothing written, until it is`() = each { s, start ->
        val k = start()
        k.met(id, listOf("device"))
        assertNull(k.now(s))
        assertTrue(!k.writes(s) && !k.learned(id) && !k.answer(s, deny = true))
        k.sees(s)
        assertTrue(k.now(s) == null && k.writes(s) && k.learned(id))
    }

    @Test
    fun `devices and recovery keys that were compared are remembered`() = each { _, start ->
        start().met(id, listOf("a"), "pub")
        assertTrue(start().knowsDevice(id, "a") && start().knowsRecovery(id, "pub"))
        assertFalse(start().knowsDevice(id, "b") || start().knowsRecovery(id, "other"))
        start().drop(id)
        assertFalse(start().knowsDevice(id, "a"))
    }
}
