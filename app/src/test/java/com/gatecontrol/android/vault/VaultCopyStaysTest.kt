package com.gatecontrol.android.vault

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.signIn
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The server has an older state than this device: what is here stays, whatever the server does not know. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de")
class VaultCopyStaysTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val setup = SetupRepository(secure, object : LastOwner { override var owner: String? = null }).apply { save("https://one.example", "gc_one", 1) }

    private fun account(password: String) = VaultCrypto.createAccount(password, "Persönlich", VaultCrypto.newKdf(m = 19456, t = 2))
    private fun VaultCrypto.Setup.record() = body.run { VaultCrypto.Account(kdf, userKeyPw, userKeyRk, publicKey, privateKeyEnc, 1) }

    private val mine = account(PASSWORD)
    private val own = VVault(mine.body.personal.id, "personal", 7, mine.body.personal.nameEnc, "manage", 1, mine.body.personal.sealedKey, null, false, emptyList(), null)
    private val familyKey = VaultCrypto.newVaultKey()
    private val family = VaultCrypto.newId().let { VVault(it, "shared", 7, VaultCrypto.encryptName(familyKey, it, "Familie"), "manage", 1, VaultCrypto.sealKey(familyKey, mine.keys.publicKey), null, false, listOf(VMember(7, "Mia", "manage")), null) }

    private fun item(v: VVault, key: ByteArray, title: String, seq: Long) = VaultCrypto.newId().let { id ->
        VItem(id, v.id, 1, 1, VaultCrypto.encryptItemJson(key, v.id, id, 1, EntryData("note", title).toJson()), "live", null, null, 7, null, seq)
    }
    private val bank = item(own, mine.personalKey, "Bank", 1)
    private val wifi = item(family, familyKey, "WLAN", 2)
    private val unsent = VaultCrypto.newId().let { VaultJson.SaveItem(it, family.id, VaultCrypto.encryptItemJson(familyKey, family.id, it, 1, EntryData("note", "Alarmcode").toJson()), 1, 0) }

    private val api = mockk<VaultApi>(relaxed = true) {
        coEvery { account() } returns VResult.Ok(mine.record())
        coEvery { sync(any(), any(), any()) } returns VResult.Ok(VSync(50, null, listOf(own, family), emptyList(), false, 50))
        coEvery { save(any(), any()) } returns VResult.Offline
    }

    /** The app as a start makes it, with the copy of a device that has synced before. */
    private fun start() = VaultRepository(context, api, VaultStore(context, setup), VaultSession(context))

    private fun fill() = VaultStore(context, setup).save(
        VaultState(mine.record(), true, 50, listOf(own, family), listOf(bank, wifi).associateBy { it.id }, listOf(unsent), 1), setup.signIn().owner,
    )

    private fun VaultRepository.titles() = entries.value.map { it.data.title }.sorted()
    private val all = listOf("Alarmcode", "Bank", "WLAN")

    /** A whole sync of its own (unlocking starts one in the background). */
    private suspend fun VaultRepository.synced(): VaultRepository.Sync {
        while (true) sync().let { if (it != VaultRepository.Sync.Running) return it else kotlinx.coroutines.delay(5) }
    }

    private suspend fun opened() = start().also { assertEquals(VaultRepository.Unlock.Ok, it.unlock(PASSWORD)) }

    @Test
    fun `no account on the server - the copy stays and opens, also after a start, nothing is sent`() = runBlocking {
        for (at in listOf("account", "sync", "save")) {
            fill()
            coEvery { api.account() } returns VResult.Ok(null)
            coEvery { api.sync(any(), any(), any()) } returns VResult.Failed("no_account", 404)
            coEvery { api.save(any(), any()) } returns VResult.Failed("no_account", 404)
            val repo = opened()
            if (at == "account") repo.refreshAccount() else if (at == "sync") VaultStore(context, setup) else Unit
            repo.synced()
            assertEquals(at, VaultState.GONE_NONE, repo.state.value.gone)
            assertEquals(at, all, repo.titles())
            assertEquals(at, 1, repo.unsent())
            assertEquals(at, VaultRepository.Save.ReadOnly, repo.save(null, own.id, EntryData("note", "Neu")))
            assertTrue(at, repo.vaults.value.none { it.vault.canWrite })
            // the app starts anew
            val again = opened()
            again.synced()
            assertEquals(at, all, again.titles())
            assertTrue(at, again.setup("ein anderes Passwort", "Persönlich") is VResult.Failed)
            assertTrue(at, again.changePassword("noch eins") is VResult.Failed)
            assertTrue(at, again.createVault("Neu") is VResult.Failed)
        }
        coVerify(exactly = 0) { api.createAccount(any()) }
        coVerify(exactly = 0) { api.updateAccount(any()) }
        coVerify(exactly = 0) { api.createVault(any(), any(), any()) }
    }

    @Test
    fun `another account on the server - its entries do not come over the copy, the own password still opens it`() = runBlocking {
        fill()
        val other = account("das andere Passwort")
        val theirs = VVault(other.body.personal.id, "personal", 7, other.body.personal.nameEnc, "manage", 1, other.body.personal.sealedKey, null, false, emptyList(), null)
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, false, null, null, "not_found", null)))
        coEvery { api.account() } returns VResult.Ok(other.record())
        coEvery { api.sync(any(), any(), any()) } returns VResult.Ok(VSync(3, other.record(), listOf(theirs), emptyList(), false, 3))
        val repo = opened()
        repo.synced()
        assertEquals(VaultState.GONE_OTHER, repo.state.value.gone)
        val again = opened()
        again.refreshAccount()
        again.synced()
        assertEquals(all, again.titles())
        coVerify(exactly = 1) { api.save(any(), any()) }
    }

    @Test
    fun `the account is there again - all goes on, what waited is sent`() = runBlocking {
        fill()
        coEvery { api.account() } returns VResult.Ok(null)
        val repo = opened()
        repo.refreshAccount()
        coEvery { api.account() } returns VResult.Ok(mine.record())
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, true, 1, 51, null, null)))
        assertEquals(VaultRepository.Sync.Done, repo.synced())
        assertNull(repo.state.value.gone)
        assertEquals(0, repo.unsent())
        assertEquals(all, repo.titles())
        assertTrue(repo.save(null, own.id, EntryData("note", "Neu")) is VaultRepository.Save.Ok)
    }

    @Test
    fun `a shared vault the server does not know - it stays to be read, what waits is not given up, listed again it goes out`() = runBlocking {
        fill()
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, false, null, null, "not_found", null)))
        coEvery { api.sync(any(), any(), any()) } returns VResult.Ok(VSync(9, null, listOf(own), emptyList(), false, 9))
        opened().synced()
        val repo = opened()
        repo.synced()
        assertEquals(all, repo.titles())
        assertEquals(1, repo.unsent())
        assertTrue(repo.vaults.value.single { it.id == family.id }.vault.run { missing && !canWrite && !ended })
        assertTrue(repo.vaults.value.single { it.id == own.id }.vault.canWrite)
        assertEquals(VaultRepository.Save.ReadOnly, repo.save(wifi.id, family.id, EntryData("note", "Neu")))
        assertTrue(repo.purge(wifi.id) is VResult.Failed)
        // asked once, before the fetch told that the vault is missing
        coVerify(exactly = 1) { api.save(any(), any()) }

        coEvery { api.sync(any(), any(), any()) } returns VResult.Ok(VSync(60, null, listOf(own, family), emptyList(), false, 60))
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, true, 1, 61, null, null)))
        repo.synced()
        assertEquals(0, repo.unsent())
        assertEquals(all, repo.titles())
    }

    @Test
    fun `the server says that the vault ended - its entries go from the phone, only what was never sent waits to be seen`() = runBlocking {
        fill()
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, false, null, null, "not_found", null)))
        coEvery { api.sync(any(), any(), any()) } returns VResult.Ok(VSync(60, null, listOf(own), emptyList(), false, 60, ended = setOf(family.id)))
        opened().synced()
        val repo = opened()
        assertEquals(listOf("Alarmcode", "Bank"), repo.titles())
        assertFalse(java.io.File(context.filesDir, "vault").listFiles()!!.any { wifi.blob!! in it.readText() })
        assertTrue(repo.dropMissing(family.id))
        assertEquals(listOf("Bank"), opened().titles())
    }

    /** The server refuses every save on top of a revision, or into [vault], with [code]; the rest it takes. */
    private fun refuses(code: String, vault: String? = null, current: VItem? = null): MutableList<VaultJson.SaveItem> {
        val sent = java.util.concurrent.CopyOnWriteArrayList<VaultJson.SaveItem>()
        coEvery { api.save(any(), any()) } coAnswers {
            val batch = firstArg<List<VaultJson.SaveItem>>()
            sent += batch
            VResult.Ok(batch.map { if (if (vault == null) it.baseRev > 0 else it.vaultId == vault) VSaveResult(it.id, false, null, null, code, current) else VSaveResult(it.id, true, 1, 60, null, null) })
        }
        return sent
    }

    @Test
    fun `the entry was deleted for good elsewhere - what was changed here stays as a copy`() = runBlocking {
        fill()
        refuses("not_found")
        coEvery { api.sync(any(), any(), any()) } returns VResult.Offline
        val repo = opened()
        assertTrue(repo.save(bank.id, own.id, EntryData("note", "Bank neu")) is VaultRepository.Save.Ok)
        coEvery { api.sync(any(), any(), any()) } returns VResult.Ok(VSync(70, null, listOf(own, family), listOf(bank.copy(state = "purged", blob = null, seq = 70)), false, 70))
        repeat(3) { repo.synced() }
        assertEquals(0, repo.unsent())
        assertEquals(listOf("Alarmcode", "Bank neu (Konflikt)", "WLAN"), repo.titles())
        assertEquals(listOf("Alarmcode", "Bank neu (Konflikt)", "WLAN"), opened().titles())
        assertEquals(1, repo.notices.value.size)
    }

    @Test
    fun `no right to write there any more - what was written stays as a copy in the personal vault`() = runBlocking {
        fill()
        refuses("forbidden", family.id)
        val repo = opened()
        repeat(3) { repo.synced() }
        assertEquals(0, repo.unsent())
        assertEquals(own.id, repo.entries.value.single { it.data.title == "Alarmcode (Konflikt)" }.vaultId)
        assertEquals(1, repo.notices.value.size)
    }

    @Test
    fun `refused for another reason - it waits, is tried once with each sync and told once`() = runBlocking {
        for (code in listOf("limit", "something_new")) {
            fill()
            val sent = refuses(code, family.id)
            val repo = opened()
            repo.synced()
            sent.clear()
            repeat(3) { repo.synced() }
            assertEquals(code, 1, repo.unsent())
            assertEquals(code, all, repo.titles())
            assertTrue("$code: ${sent.size}", sent.size in 3..6)
            assertEquals(code, 1, repo.notices.value.size)
        }
    }

    @Test
    fun `refused again and again - never a copy of a copy, at most one id per sync`() = runBlocking {
        fill()
        // the personal vault takes nothing either
        coEvery { api.save(any(), any()) } coAnswers { VResult.Ok(firstArg<List<VaultJson.SaveItem>>().map { VSaveResult(it.id, false, null, null, "forbidden", null) }) }
        val repo = opened()
        repeat(4) { repo.synced() }
        assertEquals(1, repo.unsent())
        assertEquals(listOf("Alarmcode (Konflikt)", "Bank", "WLAN"), repo.titles())
    }

    @Test
    fun `the personal vault is missing too - no copy is made, the change waits`() = runBlocking {
        fill()
        refuses("forbidden", family.id)
        coEvery { api.sync(any(), any(), any()) } returns VResult.Ok(VSync(50, null, listOf(family), emptyList(), false, 50))
        val repo = opened()
        repeat(3) { repo.synced() }
        assertEquals(1, repo.unsent())
        assertEquals(all, repo.titles())
    }

    @Test
    fun `moved into the personal vault out of one that may only be read now - it stays as a copy`() = runBlocking {
        fill()
        coEvery { api.sync(any(), any(), any()) } returns VResult.Offline
        val repo = opened()
        assertTrue(repo.save(wifi.id, own.id, EntryData("note", "WLAN neu")) is VaultRepository.Save.Ok)
        refuses("forbidden")
        coEvery { api.sync(any(), any(), any()) } returns VResult.Ok(VSync(50, null, listOf(own, family.copy(role = "read")), emptyList(), false, 50))
        repeat(3) { repo.synced() }
        assertEquals(0, repo.unsent())
        assertEquals(listOf("Alarmcode", "Bank", "WLAN", "WLAN neu (Konflikt)"), repo.titles())
    }

    @Test
    fun `only the answer got lost - no conflict of a change with itself`() = runBlocking {
        fill()
        coEvery { api.sync(any(), any(), any()) } returns VResult.Offline
        val repo = opened()
        val there = bank.copy(rev = 2, blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, bank.id, 2, EntryData("note", "Bank neu").toJson()), seq = 55)
        assertTrue(repo.save(bank.id, own.id, EntryData("note", "Bank neu")) is VaultRepository.Save.Ok)
        refuses("conflict", current = there)
        repeat(2) { repo.synced() }
        assertEquals(0, repo.unsent())
        assertEquals(listOf("Alarmcode", "Bank neu", "WLAN"), repo.titles())
    }

    @Test
    fun `another device made the same copy in another language - there is one`() = runBlocking {
        fill()
        val sent = java.util.concurrent.CopyOnWriteArrayList<VaultJson.SaveItem>()
        coEvery { api.save(any(), any()) } coAnswers {
            val batch = firstArg<List<VaultJson.SaveItem>>()
            sent += batch
            VResult.Ok(batch.map { s ->
                if (s.vaultId == family.id) VSaveResult(s.id, false, null, null, "forbidden", null)
                else VSaveResult(s.id, false, null, null, "conflict", item(own, mine.personalKey, "x", 56).copy(id = s.id, blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, s.id, 1, EntryData("note", "Alarmcode (conflict)").toJson())))
            })
        }
        val repo = opened()
        repeat(3) { repo.synced() }
        assertEquals(0, repo.unsent())
        assertEquals(1, repo.titles().count { it.startsWith("Alarmcode (") })
        assertEquals(1, sent.filter { it.vaultId == own.id }.map { it.id }.distinct().size)
    }

    @Test
    fun `the copy itself was deleted for good elsewhere - what was written stays, under the next id`() = runBlocking {
        fill()
        val gone = java.util.concurrent.CopyOnWriteArrayList<String>()
        coEvery { api.save(any(), any()) } coAnswers {
            VResult.Ok(firstArg<List<VaultJson.SaveItem>>().map { s ->
                if (s.vaultId == family.id) VSaveResult(s.id, false, null, null, "forbidden", null)
                else if (gone.isEmpty() || s.id in gone) { gone += s.id; VSaveResult(s.id, false, null, null, "not_found", null) }
                else VSaveResult(s.id, true, 1, 60, null, null)
            })
        }
        val repo = opened()
        repeat(4) { repo.synced() }
        assertEquals(0, repo.unsent())
        val copy = repo.entries.value.single { it.data.title == "Alarmcode (Konflikt)" }
        assertEquals(VaultKeptId.next(mine.keys.userKey, gone.first()), copy.id)
    }

    @Test
    fun `changed on two devices, and both stay`() = runBlocking {
        fill()
        val long = EntryData("note", "x", notes = "y".repeat(10))
        val theirs = item(own, mine.personalKey, "Bank vom PC", 55).copy(id = bank.id, rev = 2).let { it.copy(blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, bank.id, 2, EntryData("note", "Bank vom PC").toJson())) }
        refuses("conflict", current = theirs)
        val repo = opened()
        assertTrue(repo.save(bank.id, own.id, long) is VaultRepository.Save.Ok)
        repeat(2) { repo.synced() }
        assertEquals(listOf("Alarmcode", "Bank vom PC", "WLAN", "x (Konflikt)"), repo.titles())
        assertEquals(0, repo.unsent())
    }

    @Test
    fun `the copy goes only when the person says so`() = runBlocking {
        fill()
        val repo = opened()
        assertFalse("the account is there", repo.dropCopy())
        assertFalse("the vault is there", repo.dropMissing(family.id))
        coEvery { api.account() } returns VResult.Ok(null)
        repo.refreshAccount()
        assertTrue(repo.dropCopy())
        assertNull(start().apply { ensureLoaded() }.state.value.account)
    }

    private companion object {
        const val PASSWORD = "richtig langes Passwort 1"
    }
}
