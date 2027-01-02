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

    private suspend fun prepared(): VaultRepository.Recovery {
        opened()
        return (repo.prepareRecovery("das neue Passwort") as VResult.Ok).value
    }

    /** The app as it starts anew. */
    private fun restarted() = VaultRepository(context, api, VaultStore(context, setup), VaultSession(context)).also { it.ensureLoaded() }

    @Test
    fun `broken off before it is done - nothing was sent, the old ones hold, and the lock screen says so until it is opened`() = runBlocking {
        prepared()
        assertTrue(sent.isEmpty())
        val later = restarted()
        assertEquals(VaultRepository.RECOVERY_OPEN, later.recoveryOpen.value)
        assertEquals(VaultRepository.Unlock.Wrong, later.unlock("das neue Passwort"))
        assertEquals(VaultRepository.RECOVERY_OPEN, later.recoveryOpen.value)
        assertEquals(VaultRepository.Unlock.Ok, later.unlock("das Passwort"))
        assertNull(later.recoveryOpen.value)
        assertNull(restarted().recoveryOpen.value)
    }

    @Test
    fun `only the answer is lost - it says that it is open, and done once more settles it`() = runBlocking {
        val r = prepared()
        var now = account
        var answers = false
        coEvery { api.updateAccount(any()) } answers {
            val u = firstArg<VaultCrypto.AccountUpdate>()
            sent += u
            if (u.rev != now.rev) {
                VResult.Failed("conflict", 409, com.google.gson.JsonObject().apply { add("account", VaultJson.accountJson(now)) })
            } else {
                now = now.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk!!, rev = now.rev + 1)
                if (answers) VResult.Ok(now) else VResult.Offline
            }
        }
        assertEquals(VResult.Offline, repo.commit(r))
        assertEquals(VaultRepository.RECOVERY_SENT, repo.recoveryOpen.value)
        answers = true
        session.lock()
        assertEquals("also when it locked meanwhile", VResult.Ok(Unit), repo.commit(r))
        assertNull(repo.recoveryOpen.value)
        assertEquals("taken once", 2, now.rev)
        assertEquals(VaultRepository.Unlock.Ok, repo.unlock("das neue Passwort"))
    }

    @Test
    fun `changed on another device meanwhile - on top of it, but never over another account`() = runBlocking {
        // (the same public key with another private one is another account as well)
        for (who in listOf("other", "private", "same")) {
            val same = who == "same"
            val r = prepared()
            val theirs = if (same) account.copy(rev = 5) else if (who == "private") account.copy(privateKeyEnc = account.userKeyPw, rev = 5) else VaultCrypto.createAccount("x", "P", VaultCrypto.newKdf(m = 19456, t = 2)).body.run { VaultCrypto.Account(kdf, userKeyPw, userKeyRk, publicKey, privateKeyEnc, 5) }
            sent.clear()
            coEvery { api.updateAccount(any()) } answers {
                val u = firstArg<VaultCrypto.AccountUpdate>()
                sent += u
                if (u.rev != 5) VResult.Failed("conflict", 409, com.google.gson.JsonObject().apply { add("account", VaultJson.accountJson(theirs)) })
                else VResult.Ok(theirs.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk!!, rev = 6))
            }
            val a = repo.commit(r)
            assertEquals(same, a is VResult.Ok)
            assertEquals(if (same) listOf(1, 5) else listOf(1), sent.map { it.rev })
            assertEquals(if (same) null else VaultRepository.RECOVERY_NOT, repo.recoveryOpen.value)
            session.lock()
        }
    }

    @Test
    fun `refused by the server - the old ones hold, and it can be tried again`() = runBlocking {
        val r = prepared()
        for ((http, mark) in listOf(400 to VaultRepository.RECOVERY_NOT, 503 to VaultRepository.RECOVERY_SENT)) {
            coEvery { api.updateAccount(any()) } returns VResult.Failed("x", http)
            assertEquals(VResult.Failed("x", http), repo.commit(r))
            assertEquals(mark, repo.recoveryOpen.value)
        }
        coEvery { api.updateAccount(any()) } answers { firstArg<VaultCrypto.AccountUpdate>().let { u -> VResult.Ok(account.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk!!, rev = 2)) } }
        assertEquals(VResult.Ok(Unit), repo.commit(r))
    }

    @Test
    fun `a fingerprint does not prove which password holds - it is still said, until it was read`() = runBlocking {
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
    fun `sent without an answer, and the app begins anew - the next sync knows, the old password alone does not`() = runBlocking {
        for (arrived in listOf(false, true)) {
            val r = prepared()
            coEvery { api.updateAccount(any()) } returns VResult.Offline
            assertEquals(VResult.Offline, repo.commit(r))
            coEvery { api.updateAccount(any()) } returns VResult.Failed("x", 429)
            repo.commit(r)
            assertEquals("a refusal of the second try says nothing of the first", VaultRepository.RECOVERY_SENT, repo.recoveryOpen.value)
            val later = restarted()
            coEvery { api.sync(any(), any()) } returns VResult.Offline
            assertEquals(VaultRepository.Unlock.Ok, later.unlock("das Passwort"))
            later.background?.join()
            assertEquals(VaultRepository.RECOVERY_SENT, later.recoveryOpen.value)
            coEvery { api.sync(any(), any()) } returns VResult.Ok(VSync(seq = 60, vaults = listOf(own), items = emptyList(), more = false, next = 60, account = if (arrived) account.copy(kdf = r.update.kdf, userKeyPw = r.update.userKeyPw, userKeyRk = r.update.userKeyRk!!, rev = 2) else account))
            later.sync()
            assertEquals(if (arrived) null else VaultRepository.RECOVERY_NOT, later.recoveryOpen.value)
            later.recoverySeen()
            session.lock()
        }
    }

    /** A server whose answers may be lost after it took something. */
    private inner class Server {
        var now = account
        var takes = true
        var answers = true
        fun start() {
            coEvery { api.updateAccount(any()) } answers {
                val u = firstArg<VaultCrypto.AccountUpdate>()
                sent += u
                when {
                    !takes -> VResult.Offline
                    u.rev != now.rev -> VResult.Failed("conflict", 409, com.google.gson.JsonObject().apply { add("account", VaultJson.accountJson(now)) })
                    else -> {
                        now = now.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk!!, rev = now.rev + 1)
                        if (answers) VResult.Ok(now) else VResult.Offline
                    }
                }
            }
            coEvery { api.sync(any(), any()) } answers { VResult.Ok(VSync(seq = 60, vaults = listOf(own), items = emptyList(), more = false, next = 60, account = now)) }
        }
    }

    @Test
    fun `the answer is lost, the second try does not get there, it locks, the app ends - the same packet, and never that the old ones hold`() = runBlocking {
        for (arrived in listOf(false, true)) {
            val r = prepared()
            sent.clear()
            val server = Server().apply { start(); takes = arrived; answers = false }
            repo.commit(r)
            server.takes = false
            repo.commit(r)
            session.lock()
            repo.commit(r)
            assertEquals("the same packet each time", 1, sent.map { it.userKeyPw to it.userKeyRk }.toSet().size)
            assertEquals(VaultRepository.RECOVERY_SENT, repo.recoveryOpen.value)
            val later = restarted()
            assertEquals(VaultRepository.RECOVERY_SENT, later.recoveryOpen.value)
            later.recoverySeen()
            assertEquals("not waved away before it is known", VaultRepository.RECOVERY_SENT, later.recoveryOpen.value)
            later.sync()
            assertEquals(if (arrived) null else VaultRepository.RECOVERY_NOT, later.recoveryOpen.value)
            assertEquals(VaultRepository.Unlock.Ok, later.unlock(if (arrived) "das neue Passwort" else "das Passwort"))
            later.background?.join()
            session.lock()
            server.now = account
        }
    }

    @Test
    fun `begun anew after a lost answer - the first packet is not forgotten`() = runBlocking {
        val first = prepared()
        val server = Server().apply { start(); answers = false }
        repo.commit(first)
        // the page was closed, and another new key made: that one does not get there
        server.takes = false
        val second = (repo.prepareRecovery("noch ein Passwort") as VResult.Ok).value
        assertEquals(VaultRepository.RECOVERY_SENT, repo.recoveryOpen.value)
        repo.commit(second)
        assertEquals(VaultRepository.RECOVERY_SENT, repo.recoveryOpen.value)
        // the server has the first one: neither the last one nor the old ones hold
        val later = restarted()
        later.sync()
        assertEquals(VaultRepository.RECOVERY_UNSURE, later.recoveryOpen.value)
        assertEquals(VaultRepository.Unlock.Ok, later.unlock("das neue Passwort"))
        assertEquals("said until it was read", VaultRepository.RECOVERY_UNSURE, later.recoveryOpen.value)
        later.recoverySeen()
        assertNull(restarted().recoveryOpen.value)
    }
}
