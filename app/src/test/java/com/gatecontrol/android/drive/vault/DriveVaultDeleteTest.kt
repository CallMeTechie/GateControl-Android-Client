package com.gatecontrol.android.drive.vault

import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultDeleted
import com.gatecontrol.android.drive.DVaultKeys
import com.gatecontrol.android.drive.DVaultMyDevice
import com.gatecontrol.android.drive.DVaultSummary
import com.gatecontrol.android.drive.DriveApi
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * "Tresor löschen" (Drive 1.35) against a faked Drive: the device's proof from the challenge, the recovery key's proof,
 * the manager's word; `local_only` names the folders; a refused proof is asked once more; after it everything of the
 * vault on this phone goes (keys, offline copies, folders kept here) and its pages learn it.
 */
class DriveVaultDeleteTest {

    private val vaultId = "Vt9bJm0n2QwErTyUiOpAsD"
    private val device = DriveVaultCrypto.newKeyPair()
    private val deviceId = DriveVaultCrypto.deviceId(device.publicKey)
    private val recoveryKey = ByteArray(32) { 9 }
    private val recovery = DriveVaultCrypto.recoveryKeyPair(recoveryKey)
    private val vault = DVault(vaultId, 3, "mine:1", null, null, 1, DriveVaultCrypto.b64u(recovery.publicKey), false, listOf(DVaultMyDevice(deviceId, "approved", null)), 0)
    private val deleted = DVaultDeleted(vaultId, 3, 2, 1, 100, "device")

    private class Env(val api: DriveApi, val delete: DriveVaultDelete, val store: DriveVaultLocalStore, val forgotten: MutableList<String>, val dropped: MutableList<String>)

    private fun env(dir: File, pair: () -> DriveVaultCrypto.KeyPair = { DriveVaultCrypto.KeyPair(device.publicKey, device.privateKey.copyOf()) }): Env {
        val api = mockk<DriveApi>(relaxed = true)
        val store = DriveVaultLocalStore(File(dir, "data"), File(dir, "keys"))
        val forgotten = mutableListOf<String>()
        val dropped = mutableListOf<String>()
        val delete = DriveVaultDelete(
            api = api,
            keys = object : DriveVaultDelete.Keys {
                override fun deviceId() = this@DriveVaultDeleteTest.deviceId
                override fun keyPair() = pair()
                override fun forget(vaultId: String) { forgotten += vaultId }
            },
            local = store,
            dropOffline = { dropped += it },
        )
        return Env(api, delete, store, forgotten, dropped)
    }

    private val secret = ByteArray(32) { (it * 7).toByte() }
    private fun challenge() = DriveVaultCrypto.sealProof(secret, device.publicKey, vaultId, deviceId)

    private fun json(s: String): JsonObject = JsonParser.parseString(s).asJsonObject

    @Test
    fun `the device way - the challenge opened with the device key is the proof`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        coEvery { e.api.vaultChallenge(vaultId, deviceId) } returns DResult.Ok(challenge())
        val body = slot<JsonObject>()
        coEvery { e.api.vaultDelete(vaultId, capture(body)) } returns DResult.Ok(deleted)
        val out = e.delete.delete(vault, DVaultSummary.WAY_DEVICE)
        assertTrue(out is DriveVaultDelete.Outcome.Deleted)
        assertEquals("DELETE", body.captured.get("confirm").asString)
        assertEquals(deviceId, body.captured.get("deviceId").asString)
        assertEquals(DriveVaultCrypto.b64u(secret), body.captured.get("proof").asString)
        // after it: nothing of the vault stays here
        assertEquals(listOf(vaultId), e.forgotten)
        assertEquals(listOf(vaultId), e.dropped)
        assertTrue(e.delete.deletedHere(vaultId))
    }

    @Test
    fun `a refused proof is asked once more with a new challenge, then said`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        coEvery { e.api.vaultChallenge(vaultId, deviceId) } returns DResult.Ok(challenge())
        coEvery { e.api.vaultDelete(vaultId, any()) } returns DResult.Failed("forbidden", 403, json("""{"ok":false,"code":"forbidden","reason":"proof"}"""))
        val out = e.delete.delete(vault, DVaultSummary.WAY_DEVICE)
        assertEquals(DriveVaultDelete.Outcome.Failed(DriveVaultDeleteLogic.ERR_PROOF), out)
        coVerify(exactly = 2) { e.api.vaultChallenge(vaultId, deviceId) }
        assertTrue(e.forgotten.isEmpty())
        assertFalse(e.delete.deletedHere(vaultId))
    }

    @Test
    fun `without the person's confirmation the device key stays shut`(@TempDir dir: File) = runBlocking {
        val e = env(dir) { throw DriveVaultDeviceKey.AuthRequired() }
        coEvery { e.api.vaultChallenge(vaultId, deviceId) } returns DResult.Ok(challenge())
        val out = e.delete.delete(vault, DVaultSummary.WAY_DEVICE)
        assertEquals(DriveVaultDelete.Outcome.Failed(DriveVaultSession.CODE_AUTH), out)
        coVerify(exactly = 0) { e.api.vaultDelete(any(), any()) }
    }

    @Test
    fun `the recovery way - the key's proof, a wrong key never leaves the phone`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        val body = slot<JsonObject>()
        coEvery { e.api.vaultDelete(vaultId, capture(body)) } returns DResult.Ok(deleted.copy(via = "recovery"))
        val out = e.delete.delete(vault, DVaultSummary.WAY_RECOVERY, DriveVaultCrypto.formatRecoveryKey(recoveryKey))
        assertTrue(out is DriveVaultDelete.Outcome.Deleted)
        assertEquals(DriveVaultCrypto.recoveryAuth(recoveryKey), body.captured.get("recoveryAuth").asString)
        assertFalse(body.captured.has("proof"))

        val other = env(File(dir, "b"))
        val wrong = other.delete.delete(vault, DVaultSummary.WAY_RECOVERY, DriveVaultCrypto.formatRecoveryKey(ByteArray(32) { 1 }))
        assertEquals(DriveVaultDelete.Outcome.Failed(DriveVaultDeleteLogic.ERR_RECOVERY), wrong)
        assertEquals(DriveVaultDelete.Outcome.Failed(DriveVaultDeleteLogic.ERR_RECOVERY), other.delete.delete(vault, DVaultSummary.WAY_RECOVERY, "nonsense"))
        coVerify(exactly = 0) { other.api.vaultDelete(any(), any()) }
    }

    @Test
    fun `the manager's way sends the word only`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        val body = slot<JsonObject>()
        coEvery { e.api.vaultDelete(vaultId, capture(body)) } returns DResult.Ok(deleted.copy(via = "manage"))
        assertTrue(e.delete.delete(vault, DVaultSummary.WAY_MANAGE) is DriveVaultDelete.Outcome.Deleted)
        assertEquals(setOf("confirm"), body.captured.keySet())
    }

    @Test
    fun `Drive 1_37 - the way member sends the word only, also from a phone that is not approved`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        val body = slot<JsonObject>()
        coEvery { e.api.vaultDelete(vaultId, capture(body)) } returns DResult.Ok(deleted.copy(via = "member"))
        val o = e.delete.delete(vault.copy(myDevices = emptyList()), DVaultSummary.WAY_MEMBER)
        assertEquals("member", (o as DriveVaultDelete.Outcome.Deleted).deleted.via)
        assertEquals(setOf("confirm"), body.captured.keySet())
        // no challenge, no device key read
        coVerify(exactly = 0) { e.api.vaultChallenge(any(), any()) }
        assertEquals(listOf(vaultId), e.forgotten)
    }

    @Test
    fun `local_only names the folders and nothing is forgotten`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        coEvery { e.api.vaultDelete(vaultId, any()) } returns DResult.Failed(
            "local_only", 409,
            json("""{"ok":false,"code":"local_only","reason":"vault_delete","folders":[{"nodeId":12,"parentId":3,"deviceId":"$deviceId","deviceName":"Pixel 8","state":"local"}]}"""),
        )
        val out = e.delete.delete(vault, DVaultSummary.WAY_MANAGE) as DriveVaultDelete.Outcome.Blocked
        assertEquals(12L, out.folders.single().nodeId)
        assertEquals("Pixel 8", out.folders.single().deviceName)
        assertTrue(e.forgotten.isEmpty())
    }

    @Test
    fun `gone already - forgotten here too`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        coEvery { e.api.vaultDelete(vaultId, any()) } returns DResult.Failed("not_found", 404)
        assertEquals(DriveVaultDelete.Outcome.Failed(DriveVaultDeleteLogic.ERR_GONE), e.delete.delete(vault, DVaultSummary.WAY_MANAGE))
        assertEquals(listOf(vaultId), e.forgotten)
    }

    @Test
    fun `forget removes the folders kept here, keeps other vaults and tells the pages`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        val otherVault = "Ab9bJm0n2QwErTyUiOpAsD"
        e.store.put(DriveVaultLocalFolder("srv", vaultId, 10, 3, "mine:1", null, deviceId, DriveVaultLocalFolder.State.LOCAL, since = 1000))
        e.store.newKey(vaultId, 10, device.publicKey, null)
        e.store.put(DriveVaultLocalFolder("srv", otherVault, 20, 4, "mine:1", null, deviceId, DriveVaultLocalFolder.State.LOCAL, since = 1000))
        e.store.newKey(otherVault, 20, device.publicKey, null)
        assertTrue(File(dir, "keys/$vaultId/10.key").isFile)
        val seen = async { e.delete.gone.first() }
        yield()
        e.delete.forget(vaultId)
        assertEquals(vaultId, seen.await())
        assertNull(e.store.get(10))
        assertNull(e.store.key(10))
        assertFalse(File(dir, "data/$vaultId").exists())
        assertFalse(File(dir, "keys/$vaultId").exists())
        // another vault's folder stays
        assertEquals(otherVault, e.store.get(20)?.vaultId)
        assertTrue(File(dir, "keys/$otherVault/20.key").isFile)
        assertEquals(listOf(vaultId), e.forgotten)
        assertEquals(listOf(vaultId), e.dropped)
    }

    @Test
    fun `approved here - GET keys, else the vault's own list`(@TempDir dir: File) = runBlocking {
        val e = env(dir)
        coEvery { e.api.vaultKeys(vaultId, deviceId) } returns DResult.Ok(DVaultKeys(deviceId, "revoked", null, emptyList()))
        assertFalse(e.delete.approvedHere(vault))
        coEvery { e.api.vaultKeys(vaultId, deviceId) } returns DResult.Offline
        assertTrue(e.delete.approvedHere(vault))
        assertFalse(e.delete.approvedHere(vault.copy(myDevices = emptyList())))
    }
}

/** The pure rules of "Tresor löschen": which way, what is typed, when the button works, the codes of the refusals. */
class DriveVaultDeleteLogicTest {

    private fun summary(ways: Set<String>, keyless: Boolean = false, local: Int = 0) = DVaultSummary(
        "Vt9bJm0n2QwErTyUiOpAsD", 3, "mine:1", "mine", 1, 0, 10, 1, 1, keyless, true, ways,
        List(local) { com.gatecontrol.android.drive.DVaultBlocking(10L + it, 3, null, 1, null, null, null, "local") },
    )

    @Test
    fun `the way - this device first, then the manager, then the recovery key`() {
        val all = setOf("device", "recovery", "manage")
        assertEquals("device", DriveVaultDeleteLogic.way(summary(all), approvedHere = true, canUnlock = true))
        // approved, but another device of the person, or no screen lock here
        assertEquals("manage", DriveVaultDeleteLogic.way(summary(all), approvedHere = false, canUnlock = true))
        assertEquals("manage", DriveVaultDeleteLogic.way(summary(all), approvedHere = true, canUnlock = false))
        assertEquals("recovery", DriveVaultDeleteLogic.way(summary(setOf("device", "recovery")), approvedHere = false, canUnlock = true))
        assertNull(DriveVaultDeleteLogic.way(summary(setOf("device")), approvedHere = false, canUnlock = true))
        assertNull(DriveVaultDeleteLogic.way(summary(emptySet()), approvedHere = true, canUnlock = true))
    }

    @Test
    fun `Drive 1_37 - member after this device, before the manager and the recovery key`() {
        val all = setOf("device", "member", "recovery", "manage")
        assertEquals("device", DriveVaultDeleteLogic.way(summary(all), approvedHere = true, canUnlock = true))
        // this phone not approved (or no screen lock): one of the person's devices is enough
        assertEquals("member", DriveVaultDeleteLogic.way(summary(all), approvedHere = false, canUnlock = true))
        assertEquals("member", DriveVaultDeleteLogic.way(summary(all), approvedHere = true, canUnlock = false))
        assertEquals("member", DriveVaultDeleteLogic.way(summary(setOf("member", "recovery")), approvedHere = false, canUnlock = false))
        // a manager while devices are approved (Drive 1.37): from ways alone
        assertEquals("manage", DriveVaultDeleteLogic.way(summary(setOf("manage", "recovery"), keyless = false), approvedHere = false, canUnlock = true))
    }

    @Test
    fun `Drive 1_37 - member types the name when this phone can read it, else LOESCHEN`() {
        assertEquals("Alte Unterlagen", DriveVaultDeleteLogic.confirmWord("member", "Alte Unterlagen", "LÖSCHEN"))
        assertEquals("LÖSCHEN", DriveVaultDeleteLogic.confirmWord("member", null, "LÖSCHEN"))
        assertTrue(DriveVaultDeleteLogic.byName("member"))
        assertFalse(DriveVaultDeleteLogic.byName("manage"))
        assertTrue(DriveVaultDeleteLogic.ready("member", "LÖSCHEN", "LÖSCHEN", ""))
    }

    @Test
    fun `the manager's way comes from ways alone - also a family vault without devices`() {
        val family = summary(setOf("manage"), keyless = true).copy(scope = "family", areaId = "family:1")
        assertEquals("manage", DriveVaultDeleteLogic.way(family, approvedHere = false, canUnlock = true))
        assertEquals("LÖSCHEN", DriveVaultDeleteLogic.confirmWord("manage", null, "LÖSCHEN"))
    }

    @Test
    fun `folders kept on one device stop it - not without devices`() {
        assertTrue(DriveVaultDeleteLogic.blocked(summary(setOf("device"), local = 2)))
        assertFalse(DriveVaultDeleteLogic.blocked(summary(setOf("manage"), keyless = true, local = 2)))
        assertFalse(DriveVaultDeleteLogic.blocked(summary(setOf("device"))))
    }

    @Test
    fun `the word - the name with the key, else LOESCHEN`() {
        assertEquals("Alte Unterlagen", DriveVaultDeleteLogic.confirmWord("device", "Alte Unterlagen", "LÖSCHEN"))
        assertEquals("LÖSCHEN", DriveVaultDeleteLogic.confirmWord("device", null, "LÖSCHEN"))
        assertEquals("LÖSCHEN", DriveVaultDeleteLogic.confirmWord("recovery", "Alte Unterlagen", "LÖSCHEN"))
        assertEquals("DELETE", DriveVaultDeleteLogic.confirmWord("manage", null, "DELETE"))
    }

    @Test
    fun `the button works only once it fits`() {
        assertFalse(DriveVaultDeleteLogic.ready("device", "Auswei", "Ausweise", ""))
        assertTrue(DriveVaultDeleteLogic.ready("device", " Ausweise ", "Ausweise", ""))
        assertFalse(DriveVaultDeleteLogic.ready("device", "ausweise", "Ausweise", ""))
        // the same letters in another Unicode form
        assertTrue(DriveVaultDeleteLogic.ready("device", "Löschen", "Löschen", ""))
        assertFalse(DriveVaultDeleteLogic.ready("recovery", "LÖSCHEN", "LÖSCHEN", " "))
        assertTrue(DriveVaultDeleteLogic.ready("recovery", "LÖSCHEN", "LÖSCHEN", "R30W-5GY4"))
        assertFalse(DriveVaultDeleteLogic.ready("manage", "", "", ""))
    }

    @Test
    fun `the refusals as codes`() {
        fun f(code: String, http: Int, body: String? = null) = DResult.Failed(code, http, body?.let { JsonParser.parseString(it).asJsonObject })
        assertEquals(DriveVaultDeleteLogic.ERR_DEVICE, DriveVaultDeleteLogic.errorCode(f("forbidden", 403, """{"reason":"device"}""")))
        assertEquals(DriveVaultDeleteLogic.ERR_PROOF, DriveVaultDeleteLogic.errorCode(f("forbidden", 403, """{"reason":"proof"}""")))
        assertEquals(DriveVaultDeleteLogic.ERR_RECOVERY, DriveVaultDeleteLogic.errorCode(f("forbidden", 403, """{"reason":"recovery_auth"}""")))
        assertEquals(DriveVaultDeleteLogic.ERR_MANAGE, DriveVaultDeleteLogic.errorCode(f("forbidden", 403, """{"reason":"manage"}""")))
        assertEquals(DriveVaultDeleteLogic.ERR_FORBIDDEN, DriveVaultDeleteLogic.errorCode(f("forbidden", 403)))
        assertEquals(DriveVaultDeleteLogic.ERR_GONE, DriveVaultDeleteLogic.errorCode(f("not_found", 404)))
        assertEquals(DriveVaultDeleteLogic.ERR_CONFIRM, DriveVaultDeleteLogic.errorCode(f("invalid", 400, """{"field":"confirm"}""")))
        assertEquals(DriveVaultDeleteLogic.ERR_RECOVERY, DriveVaultDeleteLogic.errorCode(f("recovery_key", 0)))
        assertEquals("offline", DriveVaultDeleteLogic.errorCode(DResult.Offline))
        assertEquals("http_500", DriveVaultDeleteLogic.errorCode(f("http_500", 500)))
    }
}
