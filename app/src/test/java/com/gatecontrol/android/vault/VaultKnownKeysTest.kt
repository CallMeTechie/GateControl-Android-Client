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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A vault's keys this app knows: with these it writes; another one is readable, and a person is asked about it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de")
class VaultKnownKeysTest {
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
    private val family = VaultCrypto.newId().let { VVault(it, "shared", 7, VaultCrypto.encryptName(familyKey, it, "Familie"), "manage", 1, VaultCrypto.sealKey(familyKey, mine.keys.publicKey), null, false, listOf(VMember(7, "Mia", "manage"), VMember(9, "Ben", "write")), null) }

    private fun item(key: ByteArray, title: String, seq: Long, keyRev: Int = 1) = VaultCrypto.newId().let { id ->
        VItem(id, family.id, 1, keyRev, VaultCrypto.encryptItemJson(key, family.id, id, 1, EntryData("note", title).toJson()), "live", null, null, 7, null, seq)
    }
    private val wifi = item(familyKey, "WLAN", 2)
    private val ben = VaultCrypto.newKeyPair()
    private val next = VaultCrypto.newVaultKey()

    // ── the server ──
    private var vaults = listOf(own, family)
    private var items = listOf(wifi)
    private val saved = CopyOnWriteArrayList<VaultJson.SaveItem>()
    private val started = CopyOnWriteArrayList<Map<Int, String>>()
    private val api = mockk<VaultApi>(relaxed = true) {
        coEvery { account() } returns VResult.Ok(mine.record())
        coEvery { people() } answers { VResult.Ok(listOf(VPerson(7, "Mia", VaultCrypto.b64(mine.keys.publicKey)), VPerson(9, "Ben", VaultCrypto.b64(ben.publicKey)))) }
        coEvery { addMember(any(), any(), any(), any()) } answers { VResult.Ok(shared()) }
        coEvery { rekeyStart(any(), any(), any()) } answers {
            started += thirdArg<Map<Int, String>>()
            change { copy(pending = VPending(secondArg(), thirdArg<Map<Int, String>>().getValue(7))) }
            VResult.Ok(shared())
        }
        coEvery { rekeyFinish(any(), any()) } answers {
            change { copy(keyRev = pending!!.keyRev, sealedKey = pending!!.sealedKey!!, pending = null, needsRekey = false, nameEnc = secondArg()) }
            VResult.Ok(shared())
        }
    }

    private fun online() {
        coEvery { api.sync(any(), any(), any()) } answers { VResult.Ok(VSync(50, null, vaults, items, false, 50)) }
        coEvery { api.save(any(), any()) } answers {
            val l = firstArg<List<VaultJson.SaveItem>>()
            saved += l
            items = items.filter { i -> l.none { it.id == i.id } } + l.map { VItem(it.id, it.vaultId, it.baseRev + 1, it.keyRev, it.blob, "live", null, null, 7, null, 60) }
            VResult.Ok(l.map { VSaveResult(it.id, true, it.baseRev + 1, 60, null, null) })
        }
    }

    init { online() }

    private fun shared() = vaults.first { it.id == family.id }
    private fun change(f: VVault.() -> VVault) { vaults = vaults.map { if (it.id == family.id) it.f() else it } }

    /** The vault gets [key] from a holder of [before], or (null) from nobody this app can tell. */
    private fun newKey(key: ByteArray, before: ByteArray?, rev: Int = shared().keyRev + 1) = change {
        copy(keyRev = rev, sealedKey = if (before != null) VaultCrypto.sealNext(key, mine.keys.publicKey, before, id, rev) else VaultCrypto.sealKey(key, mine.keys.publicKey), nameEnc = VaultCrypto.encryptName(key, id, "Familie"))
    }

    private fun start() = VaultRepository(context, api, VaultStore(context, setup), VaultSession(context))
    private suspend fun opened(r: VaultRepository = start()) = r.also {
        if (it.state.value.account == null) it.refreshAccount()
        assertEquals(VaultRepository.Unlock.Ok, it.unlock(PASSWORD))
        it.background?.join()
    }
    private suspend fun VaultRepository.synced() = apply {
        background?.join()
        sync()
    }
    private val VaultRepository.family get() = vaultView(this@VaultKnownKeysTest.family.id)!!
    private fun VaultRepository.titles() = entries.value.filter { it.vaultId == this@VaultKnownKeysTest.family.id }.map { it.data.title }.sorted()
    private suspend fun VaultRepository.add(title: String) = save(null, this@VaultKnownKeysTest.family.id, EntryData("note", title)).also { background?.join() }
    private fun opens(key: ByteArray, s: VaultJson.SaveItem) = runCatching { VaultCrypto.decryptItemJson(key, s.vaultId, s.id, s.baseRev + 1, s.blob) }.isSuccess

    @Test
    fun `a key a holder of the one before made is used at once, also two in a row, also after a start`() = runBlocking {
        val repo = opened()
        newKey(next, familyKey)
        repo.synced()
        val third = VaultCrypto.newVaultKey()
        newKey(third, next)
        repo.synced()
        for (r in listOf(repo, opened())) {
            assertNull(r.family.check)
            saved.clear()
            assertTrue(r.add("Neu") is VaultRepository.Save.Ok)
            assertEquals(3, saved.single().keyRev)
            assertTrue(opens(third, saved.single()))
        }
    }

    @Test
    fun `another key - all stays readable, what is written waits, until a person confirms it`() = runBlocking {
        val repo = opened()
        newKey(next, null)
        items = items + item(next, "Von Ben", 3, 2)
        repo.synced()
        for (r in listOf(repo, opened())) {
            assertEquals(VaultCheck.KEY, r.family.check)
            assertEquals("Familie", r.family.name)
            assertTrue(r.titles().containsAll(listOf("Von Ben", "WLAN")))
            assertEquals(VaultRepository.KEY_CHECK, (r.renameVault(family.id, "Neu") as VResult.Failed).code)
            assertEquals(VaultRepository.KEY_CHECK, (r.addMember(family.id, VPerson(9, "Ben", VaultCrypto.b64(ben.publicKey)), "view") as VResult.Failed).code)
        }
        val last = opened()
        assertTrue(last.add("Wartet") is VaultRepository.Save.Ok)
        last.synced()
        assertTrue(saved.isEmpty())
        assertTrue("Wartet" in last.titles())
        // one that only the other key opens is not written anew with an old one
        val theirs = last.entries.value.first { it.data.title == "Von Ben" }
        assertEquals(VaultRepository.Save.KeyCheck, last.save(theirs.id, family.id, theirs.data.copy(title = "Geändert")))
        // something else than what was shown is not confirmed
        val q = last.question(family.id)
        assertFalse(last.answer(family.id, q.copy(code = "0".repeat(16))))
        assertTrue(last.answer(family.id, q))
        last.synced()
        assertNull(last.family.check)
        assertEquals(listOf(2), saved.map { it.keyRev })
        assertTrue(opens(next, saved.single()))
        assertNull(opened().family.check)
    }

    @Test
    fun `nobody made it - remembered, it stays unused, and can be confirmed after all`() = runBlocking {
        val repo = opened()
        newKey(next, null)
        repo.synced()
        assertTrue(repo.answer(family.id, repo.question(family.id), deny = true))
        val later = opened()
        assertEquals(VaultCheck.KEY to true, later.family.check to later.family.denied)
        later.add("Wartet")
        assertTrue(saved.isEmpty())
        assertTrue(later.answer(family.id, later.question(family.id)))
        later.synced()
        assertEquals(null to false, later.family.check to later.family.denied)
        assertEquals(1, saved.size)
    }

    @Test
    fun `another key under the same generation counts as a new one, one the server brought back does not`() = runBlocking {
        val repo = opened()
        newKey(next, familyKey)
        repo.synced()
        newKey(familyKey, null, rev = 1)
        repo.synced()
        assertNull(repo.family.check)
        newKey(VaultCrypto.newVaultKey(), null, rev = 1)
        repo.synced()
        assertEquals(VaultCheck.KEY, repo.family.check)
    }

    @Test
    fun `the personal vault keeps its key and its kind`() = runBlocking {
        val repo = opened()
        vaults = vaults.map { if (it.id == own.id) it.copy(keyRev = 2, sealedKey = VaultCrypto.sealKey(next, mine.keys.publicKey), members = listOf(VMember(7, "Mia", "manage"), VMember(9, "Ben", "manage"))) else it.copy(kind = "personal") }
        repo.synced()
        val v = repo.vaultView(own.id)!!
        assertEquals(listOf(1, 1, null), listOf(v.vault.keyRev, v.vault.members.size, v.check))
        assertEquals("shared", repo.family.vault.kind)
        saved.clear()
        repo.save(null, own.id, EntryData("note", "Meins"))
        repo.synced()
        assertTrue(opens(mine.personalKey, saved.single()))
    }

    @Test
    fun `the record is damaged or gone - a person is asked about each vault, nothing is sent before`() = runBlocking {
        for (how in listOf("damaged", "gone")) {
            opened()
            val f = File(context.filesDir, "vault").listFiles()!!.single { it.name.startsWith("known-") }
            if (how == "gone") f.delete() else f.writeText("x")
            val repo = opened()
            assertEquals(how, VaultCheck.KEY, repo.family.check)
            assertEquals(how, listOf("WLAN"), repo.titles())
            assertTrue(how, repo.answer(family.id, repo.question(family.id)))
            assertTrue(how, repo.answer(own.id, repo.question(own.id)))
            assertNull(how, repo.family.check)
            assertNull(how, opened().family.check)
        }
    }

    @Test
    fun `the first start of this version - the keys of the copy as it was count, not what came in since`() = runBlocking {
        val store = VaultStore(context, setup)
        store.save(VaultState(mine.record(), true, 50, listOf(own, family), listOf(wifi).associateBy { it.id }, emptyList(), 1), setup.signIn().owner)
        // (as the version before wrote it)
        val f = File(File(context.filesDir, "vault"), "state-${setup.signIn().owner}.json")
        f.writeText(com.google.gson.JsonParser.parseString(f.readText()).asJsonObject.apply { remove("hadKeys") }.toString())
        newKey(next, null)
        val repo = start()
        // synced while it is still locked
        repo.sync()
        opened(repo)
        assertEquals(VaultCheck.KEY, repo.family.check)
        assertEquals(listOf("WLAN"), repo.titles())
    }

    @Test
    fun `someone left - the new key goes only to members whose number was compared, and says which key it follows`() = runBlocking {
        change { copy(needsRekey = true) }
        val repo = opened()
        assertEquals(VaultCheck.MEMBERS, repo.family.check)
        assertTrue(started.isEmpty())
        val q = repo.question(family.id)
        assertEquals(listOf("Ben" to VaultCrypto.safetyNumber(ben.publicKey)), q.members.map { it.name to it.safetyNumber })
        assertTrue(repo.answer(family.id, q))
        repo.synced()
        repo.background?.join()
        val sealed = started.single().getValue(9)
        val key = VaultCrypto.openSealed(sealed, ben.publicKey, ben.secretKey)
        assertTrue(VaultCrypto.follows(sealed, key, ben.publicKey, familyKey, family.id, 2))
        assertEquals(listOf(2, null), listOf(shared().keyRev, shared().pending))
        assertTrue(items.all { it.keyRev == 2 })
        assertNull(repo.family.check)
        assertEquals(listOf("WLAN"), repo.titles())
        // the next time nobody is asked, unless a member has another key
        change { copy(needsRekey = true) }
        repo.synced()
        assertEquals(2, started.size)
        change { copy(needsRekey = true) }
        coEvery { api.people() } returns VResult.Ok(listOf(VPerson(9, "Ben", VaultCrypto.b64(VaultCrypto.newKeyPair().publicKey))))
        repo.synced()
        assertEquals(2, started.size)
        assertTrue(repo.question(family.id).members.single().changed)
    }

    @Test
    fun `a change begun elsewhere goes on only with a key that follows the present one`() = runBlocking {
        for (ok in listOf(true, false)) {
            vaults = listOf(own, family)
            items = listOf(wifi)
            val repo = opened()
            change { copy(needsRekey = true, pending = VPending(2, if (ok) VaultCrypto.sealNext(next, mine.keys.publicKey, familyKey, id, 2) else VaultCrypto.sealKey(VaultCrypto.newVaultKey(), mine.keys.publicKey))) }
            repo.synced()
            assertEquals(ok, shared().pending == null)
            assertEquals(ok, items.single().keyRev == 2)
            if (!ok) assertEquals(VaultCheck.KEY, repo.family.check)
        }
    }

    @Test
    fun `a change to a key known from before, but not handed on by the present one - it does not go on by itself`() = runBlocking {
        val repo = opened()
        newKey(next, familyKey)
        repo.synced()
        // an older state of the server is back, and a change to the same key as then
        change { family.copy(needsRekey = true, pending = VPending(2, VaultCrypto.sealKey(next, mine.keys.publicKey))) }
        repo.synced()
        assertTrue(shared().pending != null)
        assertEquals(1, items.single().keyRev)
    }

    @Test
    fun `a member's older app changes the key - asked once, also when it is confirmed in the middle of the change`() = runBlocking {
        for (middle in listOf(true, false)) {
            vaults = listOf(own, family)
            items = listOf(wifi)
            saved.clear()
            val repo = opened()
            // (an older app seals it without saying which key it follows)
            change { copy(needsRekey = true, pending = VPending(2, VaultCrypto.sealKey(next, mine.keys.publicKey)), role = "write") }
            repo.synced()
            assertEquals(VaultCheck.KEY, repo.family.check)
            repo.add("Wartet")
            assertTrue(saved.isEmpty())
            if (middle) assertTrue(repo.answer(family.id, repo.question(family.id)))
            repo.synced()
            // it goes on, and is done
            items = items.map { if (it.id == wifi.id) it.copy(rev = 2, keyRev = 2, seq = 70, blob = VaultCrypto.encryptItemJson(next, family.id, it.id, 2, EntryData("note", "WLAN").toJson())) else it }
            change { copy(keyRev = 2, sealedKey = pending!!.sealedKey!!, pending = null, needsRekey = false, nameEnc = VaultCrypto.encryptName(next, id, "Familie")) }
            repo.synced()
            assertEquals(listOf("WLAN", "Wartet"), repo.titles())
            if (!middle) {
                assertEquals(VaultCheck.KEY, repo.family.check)
                assertTrue(repo.answer(family.id, repo.question(family.id)))
                repo.synced()
            }
            assertNull("asked once", repo.family.check)
            assertEquals(listOf(2), saved.map { it.keyRev })
            assertTrue(opens(next, saved.single()))
            assertEquals(0, repo.unsent())
            // the next round begins with what the phone knew before
            File(context.filesDir, "vault").listFiles()!!.forEach { it.delete() }
        }
    }

    @Test
    fun `confirmed without a connection - it counts at once and after a start, what waits goes out later`() = runBlocking {
        val repo = opened()
        newKey(next, null)
        repo.synced()
        repo.add("Wartet")
        coEvery { api.sync(any(), any(), any()) } returns VResult.Offline
        coEvery { api.save(any(), any()) } returns VResult.Offline
        assertTrue(repo.answer(family.id, repo.question(family.id)))
        repo.background?.join()
        assertNull(repo.family.check)
        val later = opened()
        assertNull(later.family.check)
        assertEquals(listOf("WLAN", "Wartet"), later.titles())
        assertEquals(1, later.unsent())
        online()
        later.synced()
        assertEquals(0, later.unsent())
        assertTrue(opens(next, saved.single()))
    }

    @Test
    fun `nobody made it - what waits stays, and goes out when the vault gets another key that is confirmed`() = runBlocking {
        val repo = opened()
        newKey(next, null)
        repo.synced()
        repo.add("Wartet")
        assertTrue(repo.answer(family.id, repo.question(family.id), deny = true))
        val later = opened()
        later.synced()
        assertEquals(1, later.unsent())
        assertEquals(listOf("WLAN", "Wartet"), later.titles())
        assertTrue(later.add("Wartet auch") is VaultRepository.Save.Ok)
        assertTrue(saved.isEmpty())
        // a member changes the key again: this one was not refused, it is asked about anew
        val third = VaultCrypto.newVaultKey()
        newKey(third, next)
        later.synced()
        assertEquals(VaultCheck.KEY to false, later.family.check to later.family.denied)
        assertTrue(saved.isEmpty())
        assertTrue(later.answer(family.id, later.question(family.id)))
        later.synced()
        assertEquals(0, later.unsent())
        assertEquals(2, saved.size)
        assertTrue(saved.all { opens(third, it) && !opens(next, it) })
    }

    @Test
    fun `a new phone - the keys of now are taken without a question, a later one that cannot be placed is asked about`() = runBlocking {
        newKey(next, null)
        items = listOf(item(next, "WLAN", 2, 2))
        val repo = opened()
        assertNull(repo.family.check)
        assertEquals(listOf("WLAN"), repo.titles())
        repo.add("Neu")
        assertTrue(opens(next, saved.single()))
        newKey(VaultCrypto.newVaultKey(), null)
        repo.synced()
        assertEquals(VaultCheck.KEY, repo.family.check)
    }

    private companion object { const val PASSWORD = "das Passwort" }
}
