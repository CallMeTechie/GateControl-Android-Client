package com.gatecontrol.android.ui.vault

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VResult
import com.gatecontrol.android.vault.VSync
import com.gatecontrol.android.vault.VVault
import com.gatecontrol.android.vault.VaultApi
import com.gatecontrol.android.vault.VaultCrypto
import com.gatecontrol.android.vault.VaultRepository
import com.gatecontrol.android.vault.VaultSession
import com.gatecontrol.android.vault.VaultStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** The Vault page as the app opens it: locked, and what the page starts runs at once, while it is still being made. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VaultOpensLockedTest {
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
    private val mine = VaultCrypto.createAccount(PASSWORD, "Persönlich", VaultCrypto.newKdf(m = 19456, t = 2))
    private val own = VVault(mine.body.personal.id, "personal", 7, mine.body.personal.nameEnc, "manage", 1, mine.body.personal.sealedKey, null, false, emptyList(), null)
    private val api = mockk<VaultApi>(relaxed = true) {
        coEvery { account() } returns VResult.Ok(mine.body.run { VaultCrypto.Account(kdf, userKeyPw, userKeyRk, publicKey, privateKeyEnc, 1) })
        coEvery { sync(any(), any(), any()) } returns VResult.Ok(VSync(50, null, listOf(own), emptyList(), false, 50))
    }
    private val session = VaultSession(context)
    private val store = VaultStore(context, setup)
    private val repository = VaultRepository(context, api, store, session)

    private val thrown = CopyOnWriteArrayList<Throwable>()
    private val before = Thread.getDefaultUncaughtExceptionHandler()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        Thread.setDefaultUncaughtExceptionHandler { _, e -> thrown += e }
        Thread.currentThread().setUncaughtExceptionHandler { _, e -> thrown += e }
    }

    @After
    fun tearDown() {
        Thread.currentThread().uncaughtExceptionHandler = null
        Thread.setDefaultUncaughtExceptionHandler(before)
        Dispatchers.resetMain()
    }

    private fun page() = VaultViewModel(context, repository, session, store, mockk(relaxed = true), mockk(relaxed = true))

    @Test
    fun `the Vault opens while it is locked, and nothing of a question stays when it locks again`() = runBlocking {
        val vm = page()
        assertEquals(emptyList<Throwable>(), thrown.toList())
        repository.refreshAccount()
        assertEquals(VaultRepository.Unlock.Ok, repository.unlock(PASSWORD))
        repository.background?.join()
        // (what it started while it was made goes on: a question on the page goes with the lock)
        val asked = VaultViewModel::class.java.getDeclaredField("_asked").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<VaultViewModel.Asked?>
        asked.value = VaultViewModel.Asked(mockk<Entry>(), own.id, EntryData("note", "Bank"), mockk(), {})
        assertNotNull(vm.asked.value)
        repository.lock()
        assertNull(vm.asked.value)
        assertEquals(emptyList<Throwable>(), thrown.toList())
    }

    private companion object { const val PASSWORD = "das Passwort" }
}
