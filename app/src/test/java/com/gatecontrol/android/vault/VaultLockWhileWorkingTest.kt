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
        val r = repo.completeRecovery("das neue Passwort")
        unmockkObject(VaultCrypto)
        assertEquals(r is VResult.Ok, sent.isNotEmpty())
        for (u in sent) {
            val now = account.copy(kdf = u.kdf, userKeyPw = u.userKeyPw, userKeyRk = u.userKeyRk!!)
            assertArrayEquals(userKey, VaultCrypto.unlock(now, "das neue Passwort").userKey)
            assertArrayEquals(userKey, VaultCrypto.unlockWithRecovery(now, (r as VResult.Ok).value).userKey)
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
        assertEquals(VResult.Failed("verify", 0), repo.completeRecovery("das neue Passwort"))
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
}
