package com.gatecontrol.android.notizen

import com.gatecontrol.android.drive.DVaultDevice
import com.gatecontrol.android.drive.DVaultKeys
import com.gatecontrol.android.drive.DVaultRecovery
import com.gatecontrol.android.drive.DVaultWrap
import com.gatecontrol.android.drive.vault.DriveVaultCrypto
import com.gatecontrol.android.drive.vault.DriveVaultDeviceKey
import com.gatecontrol.android.familie.emergency.AesGcmCipher
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/** A Tresor notebook locks after a while without use, and what shows it neither keeps it open nor opens it again. */
class NotizenVaultLockTest {
    @TempDir lateinit var dir: File
    private val api = mockk<NotizenApi>(relaxed = true)
    private val cipher = AesGcmCipher { SecretKeySpec(ByteArray(32) { 9 }, "AES") }
    private val deviceKey by lazy { DriveVaultDeviceKey(File(dir, "device.key"), cipher, cipher, prefix = NotesVault.PREFIX) }
    @Volatile private var now = 1_000_000L
    private val fetched = AtomicInteger()
    private val tk = DriveVaultCrypto.newVaultKey()
    private val id = DriveVaultCrypto.newVaultId()
    private val vault = NVault(id, 5, "me", null, 1, null, false, emptyList(), 0)
    private val title = NotesVault.encryptName(tk, id, 1, "Geheim")
    private val text = NotesVault.encryptText(tk, id, 1, "Inhalt")

    private fun session(idleMs: Long = 15 * 60_000L, clock: () -> Long = { now }, during: () -> Unit = {}): NotizenVaultSession {
        val wrap = DVaultWrap(1, DriveVaultCrypto.wrapKey(tk, deviceKey.publicKey(), id, 1, prefix = NotesVault.PREFIX))
        coEvery { api.vaultKeys(id, any()) } answers { fetched.incrementAndGet(); during(); NResult.Ok(DVaultKeys(secondArg(), "approved", 1, listOf(wrap))) }
        return NotizenVaultSession(api, deviceKey, clock, idleMs, com.gatecontrol.android.drive.vault.KnownVaultKeys(java.io.File.createTempFile("known", ".bin").apply { delete() }, com.gatecontrol.android.notizen.NotesVault.PREFIX, { it }, { it }))
    }

    @Test
    fun `showing a name or a text is no use - it locks in time and stays locked`() = runBlocking {
        val s = session()
        assertEquals(NResult.Ok(NotizenVaultSession.Access.Open), s.open(vault))
        repeat(16) {
            now += 60_000
            s.name(id, title)
            s.text(id, text)
        }
        assertFalse(s.unlocked(id))
        assertNull(s.name(id, title))
        assertNull(s.text(id, text))
        // too late for a use to keep it open
        s.touch()
        assertNull(s.name(id, title))
        assertEquals(1, fetched.get())
    }

    @Test
    fun `the person uses it - it stays open`() = runBlocking {
        val s = session()
        s.open(vault)
        repeat(20) {
            now += 60_000
            s.touch()
        }
        assertEquals("Geheim", s.name(id, title))
    }

    @Test
    fun `it locks by itself, also when nothing asks for it, and says so`() = runBlocking {
        val s = session(idleMs = 150, clock = System::currentTimeMillis)
        val told = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { s.locks.first() }
        s.open(vault)
        withTimeout(10_000) { told.await() }
        assertFalse(s.unlocked(id))
    }

    @Test
    fun `the time ran out before it is opened again - the first try opens it`() = runBlocking {
        val s = session()
        s.open(vault)
        now += 16 * 60_000
        assertEquals(NResult.Ok(NotizenVaultSession.Access.Open), s.open(vault))
        assertTrue(s.unlocked(id))
    }

    @Test
    fun `it locks while it is opened with the recovery key - it stays locked and says so`() = runBlocking {
        for (at in listOf("recovery", "ask", "approve", "never")) {
            val s = session()
            val recovery = DriveVaultCrypto.randomBytes(32)
            val pair = DriveVaultCrypto.recoveryKeyPair(recovery, NotesVault.PREFIX)
            val pub = DriveVaultCrypto.b64u(pair.publicKey)
            fun here(step: String) { if (step == at) s.lock() }
            fun device(state: String) = DVaultDevice(deviceKey.deviceId(), 7, null, null, DriveVaultCrypto.b64u(deviceKey.publicKey()), state, null)
            coEvery { api.vaultRecovery(id) } answers { here("recovery"); NResult.Ok(DVaultRecovery(pub, 1, listOf(DVaultWrap(1, DriveVaultCrypto.wrapKey(tk, pair.publicKey, id, 1, prefix = NotesVault.PREFIX))))) }
            coEvery { api.vaultAsk(id, any()) } answers { here("ask"); NResult.Ok(device("pending")) }
            coEvery { api.vaultApprove(id, any(), any(), any()) } answers { here("approve"); NResult.Ok(device("approved")) }
            val r = s.recover(vault.copy(recoveryPub = pub), DriveVaultCrypto.formatRecoveryKey(recovery))
            assertEquals(if (at == "never") NResult.Ok(NotizenVaultSession.Access.Open) else NResult.Failed("locked", 0), r, at)
            assertEquals(at == "never", s.unlocked(id), at)
        }
    }

    @Test
    fun `it locks while it is being opened - it stays locked`() = runBlocking {
        lateinit var s: NotizenVaultSession
        s = session(during = { s.lock() })
        assertEquals(NResult.Failed("locked", 0), s.open(vault))
        assertFalse(s.unlocked(id))
        assertTrue(s.name(id, title) == null)
    }
}
