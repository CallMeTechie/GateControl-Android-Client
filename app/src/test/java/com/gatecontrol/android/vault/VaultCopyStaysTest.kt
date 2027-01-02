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
import kotlinx.coroutines.async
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

    /** The answer to a fetch of [vault] (null: of all): the server does not know a vault it does not list. */
    private fun VSync.asked(vault: String?): VResult<VSync> = if (vault != null && vaults.none { it.id == vault }) VResult.Failed("not_found", 404) else VResult.Ok(this)

    private val api = mockk<VaultApi>(relaxed = true) {
        coEvery { account() } returns VResult.Ok(mine.record())
        coEvery { sync(any(), any(), any()) } answers { VSync(50, null, listOf(own, family), emptyList(), false, 50).asked(secondArg()) }
        coEvery { save(any(), any()) } returns VResult.Offline
    }

    /** The app as a start makes it, with the copy of a device that has synced before. */
    private fun start() = VaultRepository(context, api, VaultStore(context, setup), VaultSession(context))

    private fun fill() = VaultStore(context, setup).save(
        VaultState(mine.record(), true, 50, listOf(own, family), listOf(bank, wifi).associateBy { it.id }, listOf(unsent), 1), setup.signIn().owner,
    )

    private fun VaultRepository.titles() = entries.value.map { it.data.title }.sorted()
    private val all = listOf("Alarmcode", "Bank", "WLAN")

    /** A whole sync of its own, after the one that unlocking or a save started in the background. */
    private suspend fun VaultRepository.synced(): VaultRepository.Sync {
        background?.join()
        return sync()
    }

    /** Unlocked, and the sync this started is over: the answers of the server can be changed. */
    private suspend fun opened() = start().also {
        assertEquals(VaultRepository.Unlock.Ok, it.unlock(PASSWORD))
        it.background?.join()
    }

    /** [VaultRepository.save], and the sync it started is over. */
    private suspend fun VaultRepository.saved(id: String?, vaultId: String, data: EntryData) = save(id, vaultId, data).also { background?.join() }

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
            assertEquals(at, VaultRepository.Save.ReadOnly, repo.saved(null, own.id, EntryData("note", "Neu")))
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
        coEvery { api.sync(any(), any(), any()) } answers { VSync(3, other.record(), listOf(theirs), emptyList(), false, 3).asked(secondArg()) }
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
        assertTrue(repo.saved(null, own.id, EntryData("note", "Neu")) is VaultRepository.Save.Ok)
    }

    @Test
    fun `a shared vault the server does not know - it stays to be read, what waits is not given up, listed again it goes out`() = runBlocking {
        fill()
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, false, null, null, "not_found", null)))
        coEvery { api.sync(any(), any(), any()) } answers { VSync(9, null, listOf(own), emptyList(), false, 9).asked(secondArg()) }
        opened().synced()
        val repo = opened()
        repo.synced()
        assertEquals(all, repo.titles())
        assertEquals(1, repo.unsent())
        assertTrue(repo.vaults.value.single { it.id == family.id }.vault.run { missing && !canWrite && !ended })
        assertTrue(repo.vaults.value.single { it.id == own.id }.vault.canWrite)
        assertEquals(VaultRepository.Save.ReadOnly, repo.saved(wifi.id, family.id, EntryData("note", "Neu")))
        assertTrue(repo.purge(wifi.id) is VResult.Failed)
        // asked once, before the fetch told that the vault is missing
        coVerify(exactly = 1) { api.save(any(), any()) }

        coEvery { api.sync(any(), any(), any()) } answers { VSync(60, null, listOf(own, family), emptyList(), false, 60).asked(secondArg()) }
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, true, 1, 61, null, null)))
        repo.synced()
        assertEquals(0, repo.unsent())
        assertEquals(all, repo.titles())
    }

    @Test
    fun `the server says that the vault ended - its entries go from the phone, only what was never sent waits to be seen`() = runBlocking {
        fill()
        coEvery { api.save(any(), any()) } returns VResult.Ok(listOf(VSaveResult(unsent.id, false, null, null, "not_found", null)))
        coEvery { api.sync(any(), any(), any()) } answers { VSync(60, null, listOf(own), emptyList(), false, 60, ended = setOf(family.id)).asked(secondArg()) }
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
        assertTrue(repo.saved(bank.id, own.id, EntryData("note", "Bank neu")) is VaultRepository.Save.Ok)
        coEvery { api.sync(any(), any(), any()) } answers { VSync(70, null, listOf(own, family), listOf(bank.copy(state = "purged", blob = null, seq = 70)), false, 70).asked(secondArg()) }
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
            assertEquals(code, 3, sent.size)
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
        coEvery { api.sync(any(), any(), any()) } answers { VSync(50, null, listOf(family), emptyList(), false, 50).asked(secondArg()) }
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
        assertTrue(repo.saved(wifi.id, own.id, EntryData("note", "WLAN neu")) is VaultRepository.Save.Ok)
        refuses("forbidden")
        coEvery { api.sync(any(), any(), any()) } answers { VSync(50, null, listOf(own, family.copy(role = "read")), emptyList(), false, 50).asked(secondArg()) }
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
        assertTrue(repo.saved(bank.id, own.id, EntryData("note", "Bank neu")) is VaultRepository.Save.Ok)
        refuses("conflict", current = there)
        coEvery { api.sync(any(), any(), any()) } answers { VSync(55, null, listOf(own, family), listOf(there), false, 55).asked(secondArg()) }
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
    fun `the server lost the vault and the answer to the save says so first - nothing is moved or renamed`() = runBlocking {
        fill()
        refuses("not_found", family.id)
        coEvery { api.sync(any(), any(), any()) } answers { VSync(50, null, listOf(own), emptyList(), false, 50).asked(secondArg()) }
        val repo = opened()
        repeat(3) { repo.synced() }
        assertEquals(all, repo.titles())
        assertEquals(unsent.id, repo.entries.value.single { it.pending }.id)
        assertEquals(0, repo.notices.value.size)
    }

    @Test
    fun `the server finds a conflict in everything - one copy per sync, never a chain`() = runBlocking {
        fill()
        val sent = java.util.concurrent.CopyOnWriteArrayList<VaultJson.SaveItem>()
        coEvery { api.save(any(), any()) } coAnswers {
            val batch = firstArg<List<VaultJson.SaveItem>>()
            sent += batch
            VResult.Ok(batch.map { s -> VSaveResult(s.id, false, null, null, "conflict", item(family, familyKey, "x", 57).copy(id = s.id, blob = VaultCrypto.encryptItemJson(familyKey, family.id, s.id, 1, EntryData("note", "Von anderswo").toJson()))) })
        }
        val repo = opened()
        repo.synced()
        sent.clear()
        repo.synced()
        assertTrue("${sent.size}", sent.map { it.id }.distinct().size <= 3)
        assertEquals(1, repo.unsent())
        assertEquals(1, repo.entries.value.count { it.data.title == "Alarmcode (Konflikt)" })
    }

    @Test
    fun `while a vault is missing the others go on - what is new there shows, and every sync ends well`() = runBlocking {
        fill()
        coEvery { api.save(any(), any()) } returns VResult.Ok(emptyList())
        coEvery { api.sync(any(), any(), any()) } answers { VSync(50, null, listOf(own), emptyList(), false, 50).asked(secondArg()) }
        val repo = opened()
        repo.synced()
        val fresh = item(own, mine.personalKey, "Neu vom PC", 58)
        coEvery { api.sync(any(), any(), any()) } answers { VSync(58, null, listOf(own), listOf(fresh), false, 58).asked(secondArg()) }
        repeat(2) { assertEquals(VaultRepository.Sync.Done, repo.synced()) }
        assertEquals((all + "Neu vom PC").sorted(), repo.titles())
        val again = opened()
        assertEquals(VaultRepository.Sync.Done, again.synced())
        // ended: shown at once
        coEvery { api.sync(any(), any(), any()) } answers { VSync(59, null, listOf(own), emptyList(), false, 59, ended = setOf(family.id)).asked(secondArg()) }
        assertEquals(VaultRepository.Sync.Done, again.synced())
        assertTrue(again.vaults.value.single { it.id == family.id }.vault.ended)
    }

    @Test
    fun `no vault listed for a while - what changed meanwhile is fetched once they are back`() = runBlocking {
        fill()
        coEvery { api.save(any(), any()) } returns VResult.Ok(emptyList())
        coEvery { api.sync(any(), any(), any()) } answers { VSync(60, null, emptyList(), emptyList(), false, 60).asked(secondArg()) }
        val repo = opened()
        repeat(2) { repo.synced() }
        val fresh = item(own, mine.personalKey, "Inzwischen", 55)
        coEvery { api.sync(any(), any(), any()) } answers {
            VSync(60, null, listOf(own, family), if (secondArg<String?>() == own.id) listOf(fresh) else emptyList(), false, 60).asked(secondArg())
        }
        assertEquals(VaultRepository.Sync.Done, repo.synced())
        assertEquals((all + "Inzwischen").sorted(), repo.titles())
    }

    @Test
    fun `the connection breaks before a newly shared vault was fetched - it is fetched with the next sync, also after a start`() = runBlocking {
        VaultStore(context, setup).save(VaultState(mine.record(), true, 50, listOf(own), mapOf(bank.id to bank), emptyList(), 1), setup.signIn().owner)
        var online = false
        coEvery { api.sync(any(), any(), any()) } answers {
            when (secondArg<String?>()) {
                null -> VSync(50, null, listOf(own, family), emptyList(), false, 50).asked(null)
                else -> if (online) VSync(50, null, listOf(own, family), listOf(wifi), false, 50).asked(secondArg()) else VResult.Offline
            }
        }
        assertEquals(VaultRepository.Sync.Offline, opened().synced())
        online = true
        val repo = opened()
        assertEquals(listOf("Bank", "WLAN"), repo.titles())
        // … and then no more
        online = false
        assertEquals(VaultRepository.Sync.Done, repo.synced())
    }

    @Test
    fun `a copy of an earlier version is fetched whole once`() = runBlocking {
        fill()
        val file = java.io.File(context.filesDir, "vault").listFiles()!!.single { it.name.endsWith(".json") }
        file.writeText(com.google.gson.JsonParser.parseString(file.readText()).asJsonObject.apply { remove("toFetch") }.toString())
        coEvery { api.save(any(), any()) } returns VResult.Ok(emptyList())
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        coEvery { api.sync(any(), any(), any()) } answers {
            secondArg<String?>()?.let { asked += it }
            VSync(50, null, listOf(own, family), emptyList(), false, 50).asked(secondArg())
        }
        val repo = opened()
        repeat(2) { repo.synced() }
        opened().synced()
        assertEquals(listOf(own.id, family.id).sorted(), asked.sorted())
        assertEquals(all, repo.titles())
    }

    @Test
    fun `fetched whole again and it breaks off in the middle - what waits and what the server lost stay`() = runBlocking {
        // „Verein“ is missing on the server, with an entry and a change of its own; „Familie“ has a change that waits
        val clubKey = VaultCrypto.newVaultKey()
        val club = VaultCrypto.newId().let { VVault(it, "shared", 7, VaultCrypto.encryptName(clubKey, it, "Verein"), "manage", 1, VaultCrypto.sealKey(clubKey, mine.keys.publicKey), null, false, emptyList(), null, missing = true) }
        val kasse = item(club, clubKey, "Kasse", 3)
        val beitrag = VaultCrypto.newId().let { VaultJson.SaveItem(it, club.id, VaultCrypto.encryptItemJson(clubKey, club.id, it, 1, EntryData("note", "Beitrag").toJson()), 1, 0) }
        VaultStore(context, setup).save(
            VaultState(mine.record(), true, 50, listOf(own, family, club), listOf(bank, wifi, kasse).associateBy { it.id }, listOf(unsent, beitrag), 1), setup.signIn().owner,
        )
        val file = java.io.File(context.filesDir, "vault").listFiles()!!.single { it.name.endsWith(".json") }
        file.writeText(com.google.gson.JsonParser.parseString(file.readText()).asJsonObject.apply { remove("toFetch") }.toString())
        coEvery { api.save(any(), any()) } returns VResult.Ok(emptyList())
        val late = item(family, familyKey, "Später", 40)
        // the first page of „Familie“ comes, the second does not
        var online = false
        coEvery { api.sync(any(), any(), any()) } answers {
            val since = firstArg<Long>()
            when {
                secondArg<String?>() != family.id -> VSync(50, null, listOf(own, family), emptyList(), false, 50).asked(secondArg())
                since == 0L -> VSync(50, null, listOf(own, family), listOf(wifi), true, 20).asked(secondArg())
                online -> VSync(50, null, listOf(own, family), listOf(late), false, 50).asked(secondArg())
                else -> VResult.Offline
            }
        }
        val before = listOf("Alarmcode", "Bank", "Beitrag", "Kasse", "WLAN")
        for (at in 1..2) {
            val repo = opened()
            assertEquals(VaultRepository.Sync.Offline, repo.synced())
            assertEquals(before, repo.titles())
            assertEquals(2, repo.unsent())
            assertTrue(repo.vaults.value.single { it.id == club.id }.vault.missing)
        }
        online = true
        val repo = opened()
        assertEquals(VaultRepository.Sync.Done, repo.synced())
        assertEquals((before + "Später").sorted(), repo.titles())
        assertEquals(2, repo.unsent())
    }

    @Test
    fun `two ask for the copy at the same moment - both see what waits`() = runBlocking {
        repeat(30) {
            fill()
            val repo = start()
            val seen = (1..4).map { async(kotlinx.coroutines.Dispatchers.IO) { repo.unsent() } }.map { it.await() }
            assertEquals(listOf(1, 1, 1, 1), seen)
        }
    }

    /** [VaultRepository.retag] as „Tags verwalten“ calls it: with the entries as the list showed them. */
    private suspend fun VaultRepository.renameTag(shown: List<Entry> = entries.value) =
        retag(shown.mapNotNull { e -> VaultTags.retag(e.data, "alt", "neu")?.let { e to it } }, "alt", "neu").also { background?.join() }

    @Test
    fun `a tag is renamed while a change waits - whatever the server says, what was written stays`() = runBlocking {
        val tagged = bank.copy(blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, bank.id, 1, EntryData("note", "Bank", tags = listOf("alt")).toJson()))
        for (code in listOf("limit", "forbidden", "not_found", "conflict")) for (order in listOf("new", "change first", "tag first")) {
            val at = "$code, $order"
            VaultStore(context, setup).save(VaultState(mine.record(), true, 50, listOf(own, family), mapOf(tagged.id to tagged), emptyList(), 1), setup.signIn().owner)
            coEvery { api.save(any(), any()) } returns VResult.Offline
            coEvery { api.sync(any(), any(), any()) } returns VResult.Offline
            val repo = opened()
            val id = bank.id.takeIf { order != "new" }
            val shown = repo.entries.value
            if (order == "tag first") assertEquals(at, 1, repo.renameTag())
            assertTrue(at, repo.saved(id, own.id, EntryData("note", "Eigenes", notes = "nur hier", tags = listOf(if (order == "tag first") "neu" else "alt"))) is VaultRepository.Save.Ok)
            // (the list may be older than the change)
            if (order != "tag first") repo.renameTag(if (order == "new") repo.entries.value else shown)
            val newest = tagged.copy(rev = 2, blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, bank.id, 2, EntryData("note", "Vom PC").toJson()), seq = 61)
            coEvery { api.save(any(), any()) } coAnswers {
                VResult.Ok(firstArg<List<VaultJson.SaveItem>>().map { s ->
                    val mineNew = s.baseRev == 0 && order != "new"
                    if (mineNew) VSaveResult(s.id, true, 1, 62, null, null)
                    else VSaveResult(s.id, false, null, null, code, if (code == "conflict") newest.copy(id = s.id, blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, s.id, 2, EntryData("note", "Vom PC").toJson())) else null)
                })
            }
            coEvery { api.sync(any(), any(), any()) } answers { VSync(61, null, listOf(own, family), emptyList(), false, 61).asked(secondArg()) }
            repeat(3) { repo.synced() }
            val kept = repo.entries.value.filter { it.data.notes == "nur hier" }
            assertEquals(at, 1, kept.size)
            assertEquals(at, listOf("neu"), kept.single().data.tags)
            assertTrue(at, kept.single().data.title.startsWith("Eigenes"))
        }
    }

    @Test
    fun `only the tag waits - a refusal leaves the entry as it was and is told`() = runBlocking {
        val tagged = bank.copy(blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, bank.id, 1, EntryData("note", "Bank", tags = listOf("alt")).toJson()))
        VaultStore(context, setup).save(VaultState(mine.record(), true, 50, listOf(own, family), mapOf(tagged.id to tagged), emptyList(), 1), setup.signIn().owner)
        refuses("limit")
        val repo = opened()
        assertEquals(1, repo.renameTag())
        repeat(2) { repo.synced() }
        assertEquals(0, repo.unsent())
        assertEquals(listOf("alt"), repo.entries.value.single().data.tags)
        assertEquals(1, repo.notices.value.size)
    }

    @Test
    fun `a new key while a change on top of an older version waits - the version in between is not overwritten`() = runBlocking {
        fill()
        val newKey = VaultCrypto.newVaultKey()
        val changing = family.copy(pending = VPending(2, VaultCrypto.sealNext(newKey, mine.keys.publicKey, familyKey, family.id, 2)))
        fun there(key: ByteArray, rev: Int, keyRev: Int, title: String, seq: Long) =
            wifi.copy(rev = rev, keyRev = keyRev, blob = VaultCrypto.encryptItemJson(key, family.id, wifi.id, rev, EntryData("note", title).toJson()), seq = seq)
        // what the server holds of the entry: changed on the PC meanwhile
        var held = there(familyKey, 2, 1, "WLAN vom PC", 52)
        var full = true
        coEvery { api.save(any(), any()) } coAnswers {
            VResult.Ok(firstArg<List<VaultJson.SaveItem>>().map { s ->
                when {
                    s.id != wifi.id -> VSaveResult(s.id, true, 1, 60, null, null)
                    // this person's change is refused for now, the key change's save is not
                    s.baseRev != held.rev && full -> VSaveResult(s.id, false, null, null, "limit", null)
                    s.baseRev != held.rev -> VSaveResult(s.id, false, null, null, "conflict", held)
                    else -> { held = held.copy(rev = s.baseRev + 1, keyRev = s.keyRev, blob = s.blob, seq = held.seq + 1); VSaveResult(s.id, true, held.rev, held.seq, null, null) }
                }
            })
        }
        coEvery { api.sync(any(), any(), any()) } returns VResult.Offline
        val repo = opened()
        assertTrue(repo.saved(wifi.id, family.id, EntryData("note", "WLAN von hier")) is VaultRepository.Save.Ok)
        coEvery { api.rekeyFinish(any(), any()) } returns VResult.Failed("busy", 409)
        coEvery { api.sync(any(), any(), any()) } answers { VSync(held.seq, null, listOf(own, changing), listOf(held), false, held.seq).asked(secondArg()) }
        repo.synced()
        assertEquals("the key change went through", 2, held.keyRev)
        full = false
        repeat(2) { repo.synced() }
        assertEquals("WLAN vom PC", EntryData.fromJson(VaultCrypto.decryptItemJson(newKey, family.id, wifi.id, held.rev, held.blob!!))!!.title)
        assertEquals(listOf("WLAN vom PC", "WLAN von hier (Konflikt)"), repo.titles().filter { it.startsWith("WLAN") })
        assertEquals(0, repo.unsent())
    }

    @Test
    fun `changed on two devices, and both stay`() = runBlocking {
        fill()
        val long = EntryData("note", "x", notes = "y".repeat(10))
        val theirs = item(own, mine.personalKey, "Bank vom PC", 55).copy(id = bank.id, rev = 2).let { it.copy(blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, bank.id, 2, EntryData("note", "Bank vom PC").toJson())) }
        refuses("conflict", current = theirs)
        val repo = opened()
        assertTrue(repo.saved(bank.id, own.id, long) is VaultRepository.Save.Ok)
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

    /** The entry as it was read, then changed elsewhere and fetched. */
    private suspend fun VaultRepository.meanwhile(change: EntryData?, state: String = "live"): Entry {
        val read = entry(bank.id)!!
        val next = if (change == null) bank.copy(rev = 2, state = state, seq = 80) else bank.copy(rev = 2, state = state, seq = 80, blob = VaultCrypto.encryptItemJson(mine.personalKey, own.id, bank.id, 2, change.toJson()))
        coEvery { api.sync(any(), any(), any()) } answers { VSync(80, null, listOf(own, family), listOf(next), false, 80).asked(secondArg()) }
        coEvery { api.save(any(), any()) } returns VResult.Ok(emptyList())
        synced()
        coEvery { api.save(any(), any()) } returns VResult.Offline
        return read
    }

    private val form = EntryData("note", "Bank", notes = "von hier")

    @Test
    fun `a form is saved on top of what changed meanwhile - different parts come together`() = runBlocking {
        fill()
        val repo = opened()
        val read = repo.meanwhile(EntryData("note", "Bank neu", tags = listOf("x")))
        val r = repo.saveOnTop(read, own.id, form) as VaultRepository.Save.Ok
        repo.background?.join()
        assertEquals(listOf("tags", "title"), r.kept.sorted())
        repo.entry(bank.id)!!.data.run { assertEquals(listOf("Bank neu", "von hier", listOf("x")), listOf(title, notes, tags)) }
        assertEquals(2, repo.state.value.outbox.single { it.id == bank.id }.baseRev)
    }

    @Test
    fun `the same part changed on both sides - nothing is saved before the person decides`() = runBlocking {
        fill()
        val repo = opened()
        val read = repo.meanwhile(EntryData("note", "Bank", notes = "vom PC", tags = listOf("x")))
        val r = repo.saveOnTop(read, own.id, form) as VaultRepository.Save.Changed
        assertEquals(listOf("notes"), r.parts)
        assertEquals("vom PC", repo.entry(bank.id)!!.data.notes)
        // mine, but what was shown is not what is there any more: asked again
        assertTrue(repo.saveOnTop(read, own.id, form, VaultRepository.Keep.MINE, r.now!!.copy(data = EntryData("note", "Bank", notes = "älter"))) is VaultRepository.Save.Changed)
        assertTrue(repo.saveOnTop(read, own.id, form, VaultRepository.Keep.MINE, r.now) is VaultRepository.Save.Ok)
        repo.background?.join()
        repo.entry(bank.id)!!.data.run { assertEquals("von hier" to listOf("x"), notes to tags) }
    }

    @Test
    fun `both are kept - the entry stays, the input is a copy`() = runBlocking {
        fill()
        val repo = opened()
        val read = repo.meanwhile(EntryData("note", "Bank", notes = "vom PC"))
        assertTrue(repo.saveOnTop(read, own.id, form, VaultRepository.Keep.COPY) is VaultRepository.Save.Ok)
        repo.background?.join()
        assertEquals(listOf("Bank" to "vom PC", "Bank (Konflikt)" to "von hier"), repo.entries.value.filter { it.vaultId == own.id }.map { it.data.title to it.data.notes })
    }

    @Test
    fun `in the trash or deleted meanwhile - it is not saved there unseen`() = runBlocking {
        for (state in listOf("trash", "purged")) {
            fill()
            val repo = opened()
            val read = repo.meanwhile(null, state)
            assertEquals(state, VaultRepository.Save.Changed(emptyList(), null, trashed = state == "trash"), repo.saveOnTop(read, own.id, form))
            assertEquals(1, repo.unsent())
        }
    }

    @Test
    fun `only the revision changed - saved without a question`() = runBlocking {
        fill()
        val repo = opened()
        val read = repo.meanwhile(EntryData("note", "Bank"))
        assertEquals(VaultRepository.Save.Ok(bank.id), repo.saveOnTop(read, own.id, form))
        Unit
    }
}
