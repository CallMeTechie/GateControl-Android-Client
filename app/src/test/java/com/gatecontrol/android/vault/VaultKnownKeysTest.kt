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
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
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
    fun `another key under the same generation counts as a new one`() = runBlocking {
        val repo = opened()
        newKey(next, null, rev = 1)
        repo.synced()
        assertEquals(VaultCheck.KEY, repo.family.check)
    }

    /** The vault has [next] by now, and an older state of the server is brought back. */
    private suspend fun backup(): VaultRepository {
        val repo = opened()
        newKey(next, familyKey)
        items = items + item(next, "Später", 3, 2)
        repo.synced()
        assertNull(repo.family.check)
        vaults = listOf(own, family)
        items = listOf(wifi)
        repo.synced()
        return repo
    }

    @Test
    fun `an earlier key is back - asked once, until then only read, later entries are kept and go out with it`() = runBlocking {
        val first = backup()
        for (repo in listOf(first, opened())) {
            assertEquals(VaultCheck.EARLIER, repo.family.check)
            assertEquals("Familie", repo.family.name)
            assertEquals(listOf("Später", "WLAN"), repo.titles())
            assertEquals(VaultRepository.KEY_CHECK, (repo.renameVault(family.id, "Neu") as VResult.Failed).code)
        }
        val repo = opened()
        repo.add("Wartet")
        assertTrue(saved.isEmpty())
        assertTrue(repo.answer(family.id, repo.question(family.id)))
        repo.synced()
        assertEquals(1, saved.size)
        assertTrue(opens(familyKey, saved.single()))
        // an entry from after the backup can be changed: written with the key that counts now
        saved.clear()
        val later = repo.entries.value.first { it.data.title == "Später" }
        assertTrue(repo.save(later.id, family.id, later.data.copy(title = "Geändert")) is VaultRepository.Save.Ok)
        repo.synced()
        assertTrue(saved.all { opens(familyKey, it) })
        for (r in listOf(repo, opened())) assertNull(r.family.check)
        // a change on top of it is taken without a question, the one of before the backup is not
        val third = VaultCrypto.newVaultKey()
        newKey(third, familyKey)
        repo.synced()
        assertNull(repo.family.check)
        newKey(next, null, rev = 2)
        repo.synced()
        assertEquals(true, repo.family.check != null)
    }

    @Test
    fun `an earlier key is back, and a change begins on top of it - it is asked about all the same`() = runBlocking {
        for (done in listOf(false, true)) {
            vaults = listOf(own, family)
            items = listOf(wifi)
            saved.clear()
            val repo = backup()
            val third = VaultCrypto.newVaultKey()
            if (done) newKey(third, familyKey) else change { copy(needsRekey = true, pending = VPending(2, VaultCrypto.sealNext(third, mine.keys.publicKey, familyKey, id, 2))) }
            repo.synced()
            assertEquals(if (done) VaultCheck.KEY else VaultCheck.EARLIER, repo.family.check)
            repo.add("Wartet")
            assertTrue(saved.isEmpty())
            assertTrue(repo.answer(family.id, repo.question(family.id)))
            repo.synced()
            repo.background?.join()
            assertNull(repo.family.check)
            assertEquals(0, repo.unsent())
            assertTrue(saved.isNotEmpty() && saved.all { opens(third, it) })
            File(context.filesDir, "vault").listFiles()!!.forEach { it.delete() }
        }
    }

    @Test
    fun `an earlier key is back, nobody knows why - it stays unused, and the question ends by itself when the right one is back`() = runBlocking {
        val repo = backup()
        assertTrue(repo.answer(family.id, repo.question(family.id), deny = true))
        val later = opened()
        assertEquals(VaultCheck.EARLIER to true, later.family.check to later.family.denied)
        later.add("Wartet")
        assertTrue(saved.isEmpty())
        newKey(next, familyKey)
        later.synced()
        assertEquals(null to false, later.family.check to later.family.denied)
        assertEquals(0, later.unsent())
        assertTrue(opens(next, saved.single()))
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
            // (the next round on a new phone)
            File(context.filesDir, "vault").listFiles()!!.forEach { it.delete() }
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

    @Test
    fun `a change that gets no answer, again and again - the key that counts stays known, and one that got there after all goes on`() = runBlocking {
        change { copy(needsRekey = true) }
        val repo = opened()
        assertTrue(repo.answer(family.id, repo.question(family.id)))
        repo.synced()
        assertEquals(2, shared().keyRev)
        // a new round, now without answers
        var last = emptyMap<Int, String>()
        coEvery { api.rekeyStart(any(), any(), any()) } answers { last = thirdArg(); VResult.Offline }
        change { copy(needsRekey = true) }
        repeat(60) { repo.synced() }
        assertNull(repo.family.check)
        saved.clear()
        repo.add("Neu")
        assertEquals(2, saved.single().keyRev)
        for (r in listOf(repo, opened())) {
            r.synced()
            assertNull(r.family.check)
        }
        // the last one had got there
        coEvery { api.rekeyStart(any(), any(), any()) } returns VResult.Offline
        change { copy(pending = VPending(3, last.getValue(7))) }
        repo.synced()
        assertEquals(listOf(3, null), listOf(shared().keyRev, shared().pending))
        assertNull(repo.family.check)
        assertEquals(listOf("Neu", "WLAN"), repo.titles())
    }

    @Test
    fun `the record cannot be read for a moment - reading goes on, nothing is written or learned, the next sync goes on with it`() = runBlocking {
        opened()
        val f = File(context.filesDir, "vault").listFiles()!!.single { it.name.startsWith("known-") }
        val kept = f.readBytes()
        f.delete()
        f.mkdirs()
        newKey(next, null)
        val repo = opened()
        assertEquals(listOf("WLAN"), repo.titles())
        assertNull(repo.family.check)
        assertEquals(VaultRepository.Save.OnHold, repo.save(null, family.id, EntryData("note", "Neu")))
        assertEquals(VaultRepository.ON_HOLD, (repo.renameVault(family.id, "Neu") as VResult.Failed).code)
        assertEquals(VaultRepository.ON_HOLD, (repo.createVault("Neu") as VResult.Failed).code)
        assertTrue(saved.isEmpty())
        f.delete()
        f.writeBytes(kept)
        repo.synced()
        assertEquals("the new key is asked about", VaultCheck.KEY, repo.family.check)
        assertTrue(repo.add("Neu") is VaultRepository.Save.Ok)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `an entry only a key opens that was never confirmed - it can be read, the reason is said`() = runBlocking {
        opened()
        File(context.filesDir, "vault").listFiles()!!.single { it.name.startsWith("known-") }.delete()
        val repo = opened()
        newKey(next, null)
        repo.synced()
        assertTrue(repo.answer(family.id, repo.question(family.id)))
        repo.synced()
        assertNull(repo.family.check)
        val old = repo.entries.value.first { it.data.title == "WLAN" }
        assertEquals(VaultRepository.Save.UnknownKey, repo.save(old.id, family.id, old.data.copy(title = "Geändert")))
    }

    @Test
    fun `written after a change, then an older state is back and the key is changed once more before it is answered here - all of it goes out`() = runBlocking {
        for (step in listOf("done", "under way", "done, and the app starts anew")) {
            vaults = listOf(own, family)
            items = listOf(wifi)
            saved.clear()
            online()
            val repo = opened()
            newKey(next, familyKey)
            val theirs = item(next, "Dort", 3, 2)
            items = items + theirs
            repo.synced()
            // a new entry and a change, both nowhere else yet
            coEvery { api.save(any(), any()) } returns VResult.Offline
            repo.add("Neu")
            val e = repo.entries.value.first { it.data.title == "Dort" }
            repo.save(e.id, family.id, e.data.copy(title = "Dort geändert"))
            repo.background?.join()
            assertEquals(step, 2, repo.unsent())
            // the older state is back; somebody else agreed to it and changed the key again
            val third = VaultCrypto.newVaultKey()
            vaults = listOf(own, family)
            items = listOf(wifi)
            if (step == "under way") change { copy(pending = VPending(2, VaultCrypto.sealNext(third, mine.keys.publicKey, familyKey, id, 2)), role = "write") }
            else newKey(third, familyKey)
            online()
            repo.synced()
            assertTrue(step, saved.isEmpty())
            assertTrue(step, repo.answer(family.id, repo.question(family.id)))
            val last = if (step.endsWith("anew")) opened() else repo
            last.synced()
            last.synced()
            assertNull(step, last.family.check)
            assertEquals(step, 0, last.unsent())
            assertEquals(step, 2, saved.map { it.id }.toSet().size)
            assertTrue(step, saved.all { opens(third, it) })
            File(context.filesDir, "vault").listFiles()!!.forEach { it.delete() }
        }
    }

    @Test
    fun `a key that was confirmed once, and is back after another one - it is asked about all the same`() = runBlocking {
        val repo = opened()
        newKey(next, null)
        repo.synced()
        assertTrue(repo.answer(family.id, repo.question(family.id)))
        val then = shared()
        newKey(VaultCrypto.newVaultKey(), next)
        repo.synced()
        assertNull(repo.family.check)
        change { then }
        repo.synced()
        assertEquals(VaultCheck.EARLIER, repo.family.check)
    }

    @Test
    fun `an answer from before a key change comes late - no question`() = runBlocking {
        val repo = opened()
        coEvery { api.renameVault(any(), any()) } coAnswers {
            val before = shared()
            newKey(next, familyKey)
            repo.synced()
            VResult.Ok(before.copy(nameEnc = secondArg()))
        }
        repo.renameVault(family.id, "Neu")
        assertEquals(2, repo.family.vault.keyRev)
        repo.synced()
        assertNull(repo.family.check)
    }

    @Test
    fun `opened - nothing is asked before the first sync is through, without a connection right after it`() = runBlocking {
        backup()
        val wait = CompletableDeferred<Unit>()
        coEvery { api.sync(any(), any(), any()) } coAnswers { wait.await(); VResult.Offline }
        val repo = start()
        assertEquals(VaultRepository.Unlock.Ok, repo.unlock(PASSWORD))
        assertNull(repo.family.check)
        // … but nothing is written with it either
        assertEquals(VaultRepository.KEY_CHECK, (repo.renameVault(family.id, "Neu") as VResult.Failed).code)
        wait.complete(Unit)
        repo.background?.join()
        assertEquals(VaultCheck.EARLIER, repo.family.check)
    }

    @Test
    fun `a tag or the used mark of a code is changed, and a version came in that may only be read here - it is not written anew`() = runBlocking {
        // (both are put together with the version that came in)
        for (what in listOf("tag", "code")) for (known in listOf(true, false)) {
            fun codes(a: String?, b: String?) = com.google.gson.JsonParser.parseString(
                """{"codes":[{"c":"AAAA-1111"${a?.let { ",\"used\":\"$it\"" }.orEmpty()}},{"c":"BBBB-2222"${b?.let { ",\"used\":\"$it\"" }.orEmpty()}}]}""",
            )
            vaults = listOf(own, family)
            items = listOf(wifi)
            online()
            opened()
            // the record is gone: the key of then may only be read with, the person confirms the one that came after it
            File(context.filesDir, "vault").listFiles()!!.single { it.name.startsWith("known-") }.delete()
            val repo = opened()
            newKey(next, null)
            fun data(title: String, a: String? = null, b: String? = null) = if (what == "tag") EntryData("note", title, tags = listOf("alt")) else EntryData("login", "WLAN", backup = codes(a, b))
            fun version(rev: Int, key: ByteArray, keyRev: Int, data: EntryData) =
                wifi.copy(rev = rev, keyRev = keyRev, seq = 60L + rev, blob = VaultCrypto.encryptItemJson(key, family.id, wifi.id, rev, data.toJson()))
            items = listOf(version(2, next, 2, data("WLAN")))
            repo.synced()
            assertTrue(repo.answer(family.id, repo.question(family.id)))
            repo.synced()
            val theirs = data("WLAN 2", b = "2026-12-02").let { if (known) version(3, next, 2, it) else version(3, familyKey, 1, it) }
            coEvery { api.save(any(), any()) } answers {
                saved += firstArg<List<VaultJson.SaveItem>>()
                VResult.Ok(firstArg<List<VaultJson.SaveItem>>().map { if (it.baseRev == 2) VSaveResult(it.id, false, null, null, "conflict", theirs) else VSaveResult(it.id, true, it.baseRev + 1, 80, null, null) })
            }
            saved.clear()
            if (what == "tag") repo.retag(repo.entries.value.mapNotNull { e -> VaultTags.retag(e.data, "alt", "neu")?.let { e to it } }, "alt", "neu")
            else repo.save(wifi.id, family.id, data("WLAN", a = "2026-12-01"))
            repo.synced()
            assertEquals("the first try: $what", 1, saved.count { it.baseRev == 2 })
            assertEquals("$what $known", known, saved.any { it.id == wifi.id && it.baseRev == 3 })
            assertTrue("it can be read: $what", repo.entries.value.any { it.id == wifi.id })
            repo.background?.join()
            File(context.filesDir, "vault").listFiles()!!.forEach { it.delete() }
        }
    }

    private fun mineItem(key: ByteArray, title: String) = VaultCrypto.newId().let { VItem(it, own.id, 1, 1, VaultCrypto.encryptItemJson(key, own.id, it, 1, EntryData("note", title).toJson()), "live", null, null, 7, null, 9) }

    @Test
    fun `the personal vault, its record is gone - the key that is named has to open entries here, a part of them is said`() = runBlocking {
        val bank = mineItem(mine.personalKey, "Bank")
        val damaged = mineItem(mine.personalKey, "x").let { it.copy(blob = it.blob!!.reversed()) }
        for ((how, want) in listOf(
            "right" to VaultRepository.Own(1, listOf("Bank")),
            "right, one is damaged" to VaultRepository.Own(2, listOf("Bank")),
            "another" to VaultRepository.Own(1, emptyList()),
            "another with an entry of its own" to VaultRepository.Own(2, listOf("Anderes")),
            "empty" to VaultRepository.Own(0, emptyList()),
        )) {
            vaults = listOf(own, family)
            items = when (how) { "empty" -> emptyList(); "right, one is damaged" -> listOf(bank, damaged); else -> listOf(bank) }
            opened()
            File(context.filesDir, "vault").listFiles()!!.single { it.name.startsWith("known-") }.delete()
            val repo = opened()
            // the list is there, opened while the right key was still named
            assertEquals(how, if (how == "empty") emptyList<String>() else listOf("Bank"), repo.entries.value.map { it.data.title })
            if (how.startsWith("another")) {
                vaults = vaults.map { if (it.id == own.id) it.copy(sealedKey = VaultCrypto.sealKey(next, mine.keys.publicKey)) else it }
                if (how != "another") items = items + mineItem(next, "Anderes")
                repo.synced()
            }
            val q = repo.question(own.id)
            assertEquals(how, VaultCheck.KEY to want, q.check to q.own)
            // claiming something else than what is the case does not help
            assertFalse(how, repo.answer(own.id, q.copy(own = VaultRepository.Own(1, listOf("Bank", "x")))))
            assertEquals(how, !want.none, repo.answer(own.id, q))
            assertEquals(how, want.none, repo.vaultView(own.id)!!.check != null)
            repo.background?.join()
            assertEquals("nothing is deleted: $how", items.size, repo.state.value.items.values.count { it.vaultId == own.id })
            File(context.filesDir, "vault").listFiles()!!.forEach { it.delete() }
        }
    }

    @Test
    fun `the personal vault - an entry with a change that waits counts once and only when both open, one the key does not open stays here`() = runBlocking {
        val id = VaultCrypto.newId()
        fun blob(key: ByteArray, rev: Int, title: String) = VaultCrypto.encryptItemJson(key, own.id, id, rev, EntryData("note", title).toJson())
        for (both in listOf(true, false)) {
            val item = VItem(id, own.id, 1, 1, blob(mine.personalKey, 1, "Bank"), "live", null, null, 7, null, 9)
            vaults = listOf(own)
            items = listOf(item, mineItem(mine.personalKey, "E-Mail"))
            saved.clear()
            VaultStore(context, setup).save(
                VaultState(mine.record(), true, 50, listOf(own), items.associateBy { it.id }, listOf(VaultJson.SaveItem(id, own.id, blob(if (both) mine.personalKey else next, 2, "Bank neu"), 1, 1)), 1, hadKeys = true), setup.signIn().owner,
            )
            val repo = opened()
            val q = repo.question(own.id)
            assertTrue("it waits for the question first", repo.stuck.value.isEmpty())
            assertEquals(VaultRepository.Own(2, if (both) listOf("Bank neu", "E-Mail") else listOf("E-Mail")), q.own)
            assertTrue(repo.answer(own.id, q))
            repo.synced()
            assertEquals(if (both) 1 else 0, saved.size)
            assertEquals(if (both) 0 else 1, repo.unsent())
            assertEquals(if (both) emptySet() else setOf(id), repo.stuck.value)
            // the list is drawn again: neither this one nor what could be opened is opened once more
            if (!both) {
                coEvery { api.sync(any(), any(), any()) } returns VResult.Offline
                val fine = repo.save(null, own.id, EntryData("note", "Neu")).let { repo.entries.value.single { it.data.title == "Neu" }.id }
                mockkObject(VaultCrypto)
                try {
                    repeat(3) { repo.save(null, own.id, EntryData("note", "Noch eins $it")) }
                    repo.background?.join()
                    for (x in listOf(id, fine)) io.mockk.verify(exactly = 0) { VaultCrypto.decryptItemJson(any(), own.id, x, any(), any()) }
                } finally {
                    unmockkObject(VaultCrypto)
                }
                assertEquals(setOf(id), repo.stuck.value)
                online()
                items = listOf(item, items[1])
                repo.synced()
            }
            // given up by the person: the entry shows as the server has it, nothing waits any more
            repo.dropStuck(setOf("another"))
            assertEquals(if (both) 0 else 1, repo.unsent())
            repo.dropStuck(repo.stuck.value)
            assertEquals(0 to emptySet<String>(), repo.unsent() to repo.stuck.value)
            if (!both) assertEquals(listOf("Bank", "E-Mail"), repo.entries.value.map { it.data.title }.filter { !it.startsWith("N") })
            File(context.filesDir, "vault").listFiles()!!.forEach { it.delete() }
        }
    }

    private companion object { const val PASSWORD = "das Passwort" }
}
