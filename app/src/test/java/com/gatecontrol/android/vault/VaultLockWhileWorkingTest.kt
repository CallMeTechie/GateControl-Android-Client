package com.gatecontrol.android.vault

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.signIn
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Vault locks (by hand, or when the app goes to the background) while something is being worked on with its keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VaultLockWhileWorkingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val setup = SetupRepository(secure, object : LastOwner { override var owner: String? = null }).apply { save("https://one.example", "gc_one", 1) }

    private val mine = VaultCrypto.createAccount("das Passwort", "Persönlich", VaultCrypto.newKdf(m = 19456, t = 2))
    private val userKey = mine.keys.userKey.copyOf()
    private val account = mine.body.run { VaultCrypto.Account(kdf, userKeyPw, userKeyRk, publicKey, privateKeyEnc, 1) }
    private val own = VVault(mine.body.personal.id, "personal", 7, mine.body.personal.nameEnc, "manage", 1, mine.body.personal.sealedKey, null, false, emptyList(), null)
    private val note = VaultCrypto.newId().let { VItem(it, own.id, 1, 1, VaultCrypto.encryptItemJson(mine.personalKey, own.id, it, 1, EntryData("note", "Geheim").toJson()), "live", null, null, 7, null, 1) }

    private val sent = CopyOnWriteArrayList<VaultCrypto.AccountUpdate>()
    private val api = mockk<VaultApi>(relaxed = true) {
        coEvery { account() } returns VResult.Ok(account)
        coEvery { sync(any(), any(), any()) } returns VResult.Ok(VSync(50, null, listOf(own), emptyList(), false, 50))
        coEvery { updateAccount(any()) } answers {
            val u = firstArg<VaultCrypto.AccountUpdate>()
            sent += u
            VResult.Ok(account.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk ?: account.userKeyRk, rev = 2))
        }
    }
    private val session = VaultSession(context)
    private val repo = VaultRepository(context, api, VaultStore(context, setup), session)

    private suspend fun opened() {
        VaultStore(context, setup).save(VaultState(account, true, 50, listOf(own), mapOf(note.id to note), emptyList(), 1), setup.signIn().owner)
        assertEquals(VaultRepository.Unlock.Ok, repo.unlock("das Passwort"))
        repo.background?.join()
    }

    /** Locks right after the new password was worked out, before anything is wrapped with it. */
    private fun lockInBetween() {
        mockkObject(VaultCrypto)
        every { VaultCrypto.masterKey(any(), any()) } answers { callOriginal().also { session.lock() } }
    }

    @After
    fun tidy() = unmockkObject(VaultCrypto)

    @Test
    fun `the password is changed - the new one opens the account, or nothing was sent`() = runBlocking {
        opened()
        lockInBetween()
        val r = repo.changePassword("das neue Passwort")
        unmockkObject(VaultCrypto)
        assertEquals(r is VResult.Ok, sent.isNotEmpty())
        for (u in sent) assertArrayEquals(userKey, VaultCrypto.unlock(account.copy(kdf = u.kdf, userKeyPw = u.userKeyPw), "das neue Passwort").userKey)
        assertNull("locked stays locked", session.keys())
    }

    @Test
    fun `after a recovery - the new password and the new recovery key open the account, or nothing was sent`() = runBlocking {
        opened()
        lockInBetween()
        val r = repo.prepareRecovery("das neue Passwort") as VResult.Ok
        val key = r.value.recoveryKey
        unmockkObject(VaultCrypto)
        assertTrue("nothing holds before the person kept the key", sent.isEmpty())
        assertEquals(VResult.Ok(Unit), repo.commit(r.value))
        assertEquals(1, sent.size)
        for (u in sent) {
            val now = account.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk!!)
            assertArrayEquals(userKey, VaultCrypto.unlock(now, "das neue Passwort").userKey)
            assertArrayEquals(userKey, VaultCrypto.unlockWithRecovery(now, key).userKey)
        }
    }

    @Test
    fun `opened with the fingerprint - the key stays when the prompt's own copy is overwritten`() = runBlocking {
        VaultStore(context, setup).save(VaultState(account, true, 50, listOf(own), mapOf(note.id to note), emptyList(), 1), setup.signIn().owner)
        val fromPrompt = userKey.copyOf()
        assertEquals(VaultRepository.Unlock.Ok, repo.unlockWithUserKey(fromPrompt))
        fromPrompt.fill(0)
        repo.background?.join()
        assertArrayEquals(userKey, session.keys()!!.userKey)
        assertTrue(repo.changePassword("das neue Passwort") is VResult.Ok)
        val u = sent.single()
        assertArrayEquals(userKey, VaultCrypto.unlock(account.copy(kdf = u.kdf, userKeyPw = u.userKeyPw), "das neue Passwort").userKey)
    }

    @Test
    fun `an account that would not open again is never sent`() = runBlocking {
        opened()
        mockkObject(VaultCrypto)
        // the user key is wrapped wrongly, whatever the reason
        every { VaultCrypto.wrap(any(), match { it.contentEquals(userKey) }, any(), any()) } answers { VaultCrypto.wrap(firstArg(), ByteArray(32) { 5 }, thirdArg()) }
        assertEquals(VResult.Failed("verify", 0), repo.changePassword("das neue Passwort"))
        assertEquals(VResult.Failed("verify", 0), repo.prepareRecovery("das neue Passwort"))
        assertTrue(runCatching { VaultCrypto.changePassword(account, VaultCrypto.Keys(userKey, mine.keys.publicKey, mine.keys.secretKey), "neu", account.kdf) }.isFailure)
        unmockkObject(VaultCrypto)
        assertTrue(sent.isEmpty())
        assertEquals(VaultRepository.Unlock.Ok, repo.unlock("das Passwort"))
    }

    @Test
    fun `it locks while the list is being decrypted - nothing of it shows afterwards`() = runBlocking {
        VaultStore(context, setup).save(VaultState(account, true, 50, listOf(own), mapOf(note.id to note), emptyList(), 1), setup.signIn().owner)
        mockkObject(VaultCrypto)
        every { VaultCrypto.decryptItemJson(any(), any(), any(), any(), any()) } answers { callOriginal().also { repo.lock() } }
        repo.unlock("das Passwort")
        repo.background?.join()
        unmockkObject(VaultCrypto)
        assertTrue(repo.entries.value.isEmpty())
        assertTrue(repo.vaults.value.isEmpty())
    }

    @Test
    fun `what somebody works with is not overwritten by locking`() = runBlocking {
        opened()
        val keys = session.keys()!!
        val vault = session.keysOf(own)
        session.lock()
        assertArrayEquals(userKey, keys.userKey)
        assertArrayEquals(mine.personalKey, vault[1])
        assertNull(session.keys())
        assertTrue(session.keysOf(own).isEmpty())
    }

    @Test
    fun `locking by itself empties the list as well`() = runBlocking {
        opened()
        assertEquals(1, repo.entries.value.size)
        session.lock()
        withTimeout(5_000) { repo.entries.first { it.isEmpty() } }
        withTimeout(5_000) { repo.vaults.first { it.isEmpty() } }
        Unit
    }

    @Test
    fun `an empty key is never used`() {
        val zero = ByteArray(32)
        fun refused(what: String, block: () -> Unit) = assertTrue(what, runCatching(block).exceptionOrNull() is VaultCrypto.VaultCryptoException)
        refused("an entry") { VaultCrypto.encryptItemJson(zero, own.id, note.id, 1, "{}") }
        refused("a name") { VaultCrypto.encryptName(zero, own.id, "x") }
        refused("a vault key for a member") { VaultCrypto.sealKey(zero, mine.keys.publicKey) }
        val wiped = VaultCrypto.Keys(zero, mine.keys.publicKey, zero)
        refused("a password") { VaultCrypto.changePassword(account, wiped, "neu", account.kdf) }
        refused("a recovery") { VaultCrypto.recover(account, wiped, "neu", account.kdf) }
        refused("a trusted person") { VaultCrypto.sealForEmergency(wiped, mine.keys.publicKey) }
    }

    // ── a new recovery key holds only after the person kept it ──

    /** As the server does it: it compares only the revision. Answers, or what was sent, may be lost. */
    private inner class Server {
        var now: VaultCrypto.Account? = account
        /** What is sent gets there. */
        var takes = true
        var answers = true
        /** Instead of taking it. */
        var refuses: VResult<Nothing>? = null
        /** Right before it takes something. */
        var before: suspend () -> Unit = {}
        /** As the real one: the account only when it changed since. */
        private var told: VaultCrypto.Account? = account

        init {
            sent.clear()
            coEvery { api.account() } answers { VResult.Ok(now) }
            coEvery { api.updateAccount(any()) } coAnswers {
                val u = firstArg<VaultCrypto.AccountUpdate>()
                sent += u
                before()
                refuses ?: if (takes) arrive(u).let { if (answers) it else VResult.Offline } else VResult.Offline
            }
            coEvery { api.sync(any(), any(), any()) } answers {
                VResult.Ok(VSync(60, now.takeIf { it != told }.also { told = now }, listOf(own), emptyList(), false, 60))
            }
        }

        fun arrive(u: VaultCrypto.AccountUpdate): VResult<VaultCrypto.Account> {
            val n = now!!
            if (u.rev != n.rev) return VResult.Failed("conflict", 409, com.google.gson.JsonObject().apply { add("account", VaultJson.accountJson(n)) })
            return VResult.Ok(n.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk ?: n.userKeyRk, rev = n.rev + 1).also { now = it })
        }
    }

    private suspend fun prepared(password: String = "das neue Passwort"): VaultRepository.Recovery {
        opened()
        return (repo.prepareRecovery(password) as VResult.Ok).value
    }

    /** The app as it starts anew. */
    private fun restarted() = VaultRepository(context, api, VaultStore(context, setup), VaultSession(context)).also { it.ensureLoaded() }

    private fun said() = repo.recoveryOpen.value
    private fun VaultCrypto.Account.opens(password: String) = runCatching { VaultCrypto.unlock(this, password) }.isSuccess

    @Test
    fun `broken off before it is done - nothing was sent, the old ones hold, and the lock screen says so until it is opened`() = runBlocking {
        val server = Server()
        prepared()
        assertTrue(sent.isEmpty())
        val later = restarted()
        assertEquals(VaultRepository.RECOVERY_OPEN, later.recoveryOpen.value)
        assertEquals(VaultRepository.Unlock.Wrong, later.unlock("das neue Passwort"))
        assertEquals(VaultRepository.RECOVERY_OPEN, later.recoveryOpen.value)
        assertEquals(VaultRepository.Unlock.Ok, later.unlock("das Passwort"))
        assertNull(later.recoveryOpen.value)
        assertNull(restarted().recoveryOpen.value)
        assertEquals(account, server.now)
    }

    @Test
    fun `a fingerprint does not prove which password holds - it is still said, until it was read`() = runBlocking {
        Server()
        prepared()
        val finger = session.keys()!!.userKey.copyOf()
        val later = restarted()
        assertEquals(VaultRepository.Unlock.Ok, later.unlockWithUserKey(finger))
        later.background?.join()
        assertEquals(VaultRepository.RECOVERY_OPEN, later.recoveryOpen.value)
        later.recoverySeen()
        assertNull(restarted().recoveryOpen.value)
    }

    @Test
    fun `without a connection before anything is sent - the old ones hold for certain`() = runBlocking {
        Server()
        val r = prepared()
        coEvery { api.account() } returns VResult.Offline
        assertEquals(VResult.Offline, repo.commit(r))
        assertTrue(sent.isEmpty())
        assertEquals(VaultRepository.RECOVERY_OPEN, said())
    }

    @Test
    fun `only the answer is lost - it says that it is open, and done once more settles it, also when it locked meanwhile`() = runBlocking {
        val r = prepared()
        val server = Server().apply { answers = false }
        assertEquals(VResult.Offline, repo.commit(r))
        assertEquals(VaultRepository.RECOVERY_SENT, said())
        session.lock()
        assertEquals(VResult.Ok(Unit), repo.commit(r))
        assertNull(said())
        assertEquals("sent once, taken once", 1 to 2, sent.size to server.now!!.rev)
        assertEquals("it names its account", account.publicKey, sent.single().publicKey)
        assertEquals(VaultRepository.Unlock.Ok, repo.unlock("das neue Passwort"))
    }

    @Test
    fun `the answer is lost, the second try does not get there, it locks, the app ends - the same one, and never that the old ones hold`() = runBlocking {
        for (arrived in listOf(false, true)) {
            val r = prepared()
            val server = Server().apply { takes = arrived; answers = false }
            repo.commit(r)
            if (arrived) coEvery { api.account() } returns VResult.Offline
            server.takes = false
            repo.commit(r)
            session.lock()
            repo.commit(r)
            assertEquals("the same one each time", 1, sent.map { it.userKeyPw to it.userKeyRk }.toSet().size)
            assertEquals(VaultRepository.RECOVERY_SENT, said())
            val later = restarted()
            assertEquals(VaultRepository.RECOVERY_SENT, later.recoveryOpen.value)
            later.recoverySeen()
            assertEquals("not waved away before it is known", VaultRepository.RECOVERY_SENT, later.recoveryOpen.value)
            coEvery { api.account() } answers { VResult.Ok(server.now) }
            later.sync()
            assertEquals(if (arrived) null else VaultRepository.RECOVERY_NOT, later.recoveryOpen.value)
            assertEquals(VaultRepository.Unlock.Ok, later.unlock(if (arrived) "das neue Passwort" else "das Passwort"))
            later.background?.join()
            session.lock()
        }
    }

    @Test
    fun `it never got there - a sync, or only asking for the account, settles it`() = runBlocking {
        for (ask in listOf<suspend (VaultRepository) -> Unit>({ it.sync() }, { it.refreshAccount() })) {
            val r = prepared()
            Server().apply { takes = false }
            repo.commit(r)
            val later = restarted()
            ask(later)
            assertEquals(VaultRepository.RECOVERY_NOT, later.recoveryOpen.value)
            later.recoverySeen()
            ask(later)
            assertNull("read once is enough", later.recoveryOpen.value)
            session.lock()
        }
    }

    @Test
    fun `it arrives late, after it was said that it does not hold - then that is said, also when it was read`() = runBlocking {
        for (read in listOf(false, true)) {
            val r = prepared()
            val server = Server().apply { takes = false }
            repo.commit(r)
            repo.sync()
            assertEquals(VaultRepository.RECOVERY_NOT, said())
            if (read) repo.recoverySeen()
            server.arrive(sent.single())
            val later = restarted()
            later.sync()
            assertEquals(VaultRepository.RECOVERY_NOW, later.recoveryOpen.value)
            assertTrue(later.state.value.account!!.opens("das neue Passwort"))
            later.recoverySeen()
            assertNull(restarted().recoveryOpen.value)
            // … for the next round
            VaultStore(context, setup).save(VaultState(account, true, 50, listOf(own), emptyMap(), emptyList(), 1), setup.signIn().owner)
            session.lock()
        }
    }

    @Test
    fun `it can no longer arrive - it is forgotten`() = runBlocking {
        val r = prepared()
        val server = Server().apply { takes = false }
        repo.commit(r)
        server.now = account.copy(rev = 2)
        repo.sync()
        assertEquals(VaultRepository.RECOVERY_NOT, said())
        repo.recoverySeen()
        // the same one in the account now would be another device's doing: nothing is said any more
        server.now = account.copy(userKeyRk = r.update.userKeyRk!!, rev = 3)
        repo.sync()
        assertNull(said())
    }

    @Test
    fun `begun anew after a lost answer - the first one is not forgotten`() = runBlocking {
        val first = prepared()
        val server = Server().apply { answers = false }
        repo.commit(first)
        // the page was closed, and another new key made: that one does not get there
        server.takes = false
        val second = (repo.prepareRecovery("noch ein Passwort") as VResult.Ok).value
        assertEquals(VaultRepository.RECOVERY_SENT, said())
        repo.commit(second)
        assertEquals(VaultRepository.RECOVERY_SENT, said())
        // the server has the first one: neither the last one nor the old ones hold
        val later = restarted()
        later.sync()
        assertEquals(VaultRepository.RECOVERY_UNSURE, later.recoveryOpen.value)
        assertEquals(VaultRepository.Unlock.Ok, later.unlock("das neue Passwort"))
        assertEquals("said until it was read", VaultRepository.RECOVERY_UNSURE, later.recoveryOpen.value)
        later.recoverySeen()
        assertNull(restarted().recoveryOpen.value)
    }

    @Test
    fun `refused by the server - as of now it does not hold, after a fault of its own that is open, and it can be tried again`() = runBlocking {
        val r = prepared()
        val server = Server()
        for ((http, how) in listOf(400 to VaultRepository.RECOVERY_NOT, 503 to VaultRepository.RECOVERY_SENT)) {
            server.refuses = VResult.Failed("x", http)
            assertEquals(VResult.Failed("x", http), repo.commit(r))
            assertEquals(how, said())
        }
        server.refuses = null
        assertEquals(VResult.Ok(Unit), repo.commit(r))
        assertNull(said())
    }

    @Test
    fun `changed on another device meanwhile - on top of it`() = changedElsewhere(late = false)

    @Test
    fun `changed on another device at the very moment - on top of it`() = changedElsewhere(late = true)

    private fun changedElsewhere(late: Boolean) = runBlocking {
        val r = prepared()
        val server = Server()
        val theirs = account.copy(userKeyPw = account.userKeyRk, rev = 5)
        if (late) server.before = { server.now = theirs; server.before = {} } else server.now = theirs
        assertEquals(VResult.Ok(Unit), repo.commit(r))
        assertEquals(if (late) listOf(1, 5) else listOf(5), sent.map { it.rev })
        assertTrue(server.now!!.opens("das neue Passwort"))
        assertNull(said())
    }

    /** Another account with the very same revision. */
    private val other = VaultCrypto.createAccount("das andere Passwort", "P", VaultCrypto.newKdf(m = 19456, t = 2)).body.run { VaultCrypto.Account(kdf, userKeyPw, userKeyRk, publicKey, privateKeyEnc, 1) }

    @Test
    fun `another account on the server with the same revision - nothing is sent to it, the copy still opens`() = runBlocking {
        for (known in listOf(false, true)) for (now in listOf(other, account.copy(privateKeyEnc = other.privateKeyEnc), null)) for (recovery in listOf(true, false)) {
            VaultStore(context, setup).save(VaultState(account, true, 50, listOf(own), emptyMap(), emptyList(), 1), setup.signIn().owner)
            val fresh = restarted()
            val server = Server()
            assertEquals(VaultRepository.Unlock.Ok, fresh.unlock("das Passwort"))
            fresh.background?.join()
            val r = if (recovery) (fresh.prepareRecovery("das neue Passwort") as VResult.Ok).value else null
            server.now = now
            if (known && now != null && now.publicKey != account.publicKey) fresh.refreshAccount()
            val a = if (r != null) fresh.commit(r) else fresh.changePassword("das neue Passwort")
            assertTrue("$known $recovery", a is VResult.Failed)
            assertTrue(sent.isEmpty())
            assertEquals(now, server.now)
            assertTrue("the copy", fresh.state.value.account!!.opens("das Passwort"))
        }
    }

    @Test
    fun `signed in as somebody else meanwhile - nothing is sent, and the key is not shown any more`() = runBlocking {
        val r = prepared()
        val server = Server()
        setup.save("https://one.example", "gc_two", 2)
        // not noticed yet, and noticed
        repeat(2) {
            assertTrue(repo.commit(r) is VResult.Failed)
            repo.dropFormer(setup.signIn().owner)
        }
        assertTrue(r.owner != repo.holder.value)
        assertTrue(sent.isEmpty())
        assertEquals(account, server.now)
        // … during the question for the account
        setup.save("https://one.example", "gc_one", 1)
        session.lock()
        val again = prepared()
        coEvery { api.account() } coAnswers { setup.save("https://one.example", "gc_two", 2); VResult.Ok(account) }
        assertTrue(repo.commit(again) is VResult.Failed)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `asked for the account right before it was sent, answered after it - that settles nothing`() = runBlocking {
        val r = prepared()
        val server = Server().apply { answers = false }
        var first = true
        coEvery { api.account() } coAnswers {
            val seen = server.now
            if (first) {
                first = false
                repo.commit(r)
            }
            VResult.Ok(seen)
        }
        repo.refreshAccount()
        assertEquals(VaultRepository.RECOVERY_SENT, said())
        repo.refreshAccount()
        assertNull(said())
    }
}
