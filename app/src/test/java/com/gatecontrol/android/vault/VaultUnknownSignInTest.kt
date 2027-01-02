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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** While nobody knows who is signed in, what waits in the Vault copy on the phone is added to, never written over. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VaultUnknownSignInTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers {
            val key = firstArg<String>()
            if (key == "server_url" && look++ in failing) secondArg() else stored[key] as? String ?: secondArg()
        }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    /** Looks at the address that fail (Android's key store), counted by [look]. */
    @Volatile private var failing = IntRange.EMPTY
    @Volatile private var look = 0
    private val last = object : LastOwner { override var owner: String? = null }
    private var setup = SetupRepository(secure, last).apply { save(SERVER, "gc_one", 1) }

    private val vault = VVault(VaultCrypto.newId(), "personal", 7, "QUJD", "manage", 1, "QUJD", null, false, emptyList(), null)
    private val waiting = VaultJson.SaveItem(VaultCrypto.newId(), vault.id, "QUJDRA", 1, 0)
    private val api = mockk<VaultApi>(relaxed = true) {
        coEvery { account() } returns VResult.Offline
        coEvery { sync(any(), any(), any()) } returns VResult.Offline
    }

    /** The app as a start makes it, Vault unlocked. */
    private fun start(): VaultRepository {
        setup = SetupRepository(secure, last)
        val session = mockk<VaultSession>(relaxed = true) {
            every { unlocked } returns MutableStateFlow(true)
            every { keys() } returns mockk(relaxed = true)
            every { open } returns true
            every { settled(any()) } answers { firstArg() }
            every { writeKey(any()) } returns VaultSession.Key(1, ByteArray(32) { 1 })
            every { keysOf(any()) } returns mapOf(1 to listOf(ByteArray(32) { 1 }))
        }
        return VaultRepository(context, api, VaultStore(context, setup), session)
    }

    private fun kept() = VaultStore(context, setup).load(owner).outbox.map { it.id }
    private val owner = setup.signIn().owner

    private fun fill() = VaultStore(context, setup).save(VaultState(known = true, vaults = listOf(vault), outbox = listOf(waiting)), owner)

    @Test
    fun `an entry saved meanwhile joins the one that waits`() = runBlocking {
        fill()
        stored.remove("server_url")
        val repo = start()
        assertEquals(1, repo.unsent())
        val saved = repo.save(null, vault.id, EntryData("note", "Probe")) as VaultRepository.Save.Ok
        assertEquals(listOf(waiting.id, saved.id), kept())
        setup.restoreServerUrl(SERVER)
        assertEquals(2, start().unsent())
    }

    @Test
    fun `not even the last sign-in is known - nothing is taken for loaded, a change is refused and not swallowed`() = runBlocking {
        fill()
        last.owner = null
        stored.remove("server_url")
        val repo = start()
        // an answer that changes the state before the copy could be loaded
        coEvery { api.account() } returns VResult.Ok(null)
        repo.refreshAccount()
        coEvery { api.account() } returns VResult.Offline
        assertTrue(repo.save(null, vault.id, EntryData("note", "Probe")) is VaultRepository.Save.ReadOnly)
        assertEquals(listOf(waiting.id), kept())
        setup.restoreServerUrl(SERVER)
        assertEquals(1, repo.unsent())
        val saved = repo.save(null, vault.id, EntryData("note", "Probe")) as VaultRepository.Save.Ok
        assertEquals(listOf(waiting.id, saved.id), kept())
    }

    @Test
    fun `the sign-in cannot be read in the middle of loading - whichever look fails, nothing that waits is lost`() = runBlocking {
        for (known in listOf(true, false)) for (n in 0..6) for (long in 1..3) {
            fill()
            val repo = start()
            last.owner = owner.takeIf { known }
            look = 0
            failing = n until n + long
            repo.ensureLoaded()
            // an answer that is written to the copy
            coEvery { api.account() } returns VResult.Ok(mockk(relaxed = true))
            repo.refreshAccount()
            coEvery { api.account() } returns VResult.Offline
            failing = IntRange.EMPTY
            repo.ensureLoaded()
            val saved = repo.save(null, vault.id, EntryData("note", "Probe"))
            assertTrue("look $n ($long), known $known: $saved", saved is VaultRepository.Save.Ok)
            assertTrue("look $n ($long), known $known", waiting.id in kept())
        }
    }

    private companion object {
        const val SERVER = "https://one.example"
    }
}
