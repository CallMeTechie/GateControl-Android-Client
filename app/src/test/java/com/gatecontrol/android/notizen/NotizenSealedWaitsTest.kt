package com.gatecontrol.android.notizen

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.drive.DVaultKeys
import com.gatecontrol.android.drive.DVaultWrap
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/** A Tresor note written without a connection: sent only while its key is still the Tresor's, never with what stays on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotizenSealedWaitsTest {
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
    private val api = mockk<NotizenApi>(relaxed = true)
    private val sent = mutableListOf<JsonObject>()
    private var online = false
    private var wrap = "w1"
    private var refused = false

    init {
        val me = mockk<NMe>(relaxed = true) { every { has(NotizenRepository.FEATURE_OFFLINE) } returns true }
        coEvery { api.me() } returns NResult.Ok(me to JsonParser.parseString("""{"features":["${NotizenRepository.FEATURE_OFFLINE}"]}""").asJsonObject)
        coEvery { api.vaultKeys("v", "d") } answers { if (online) NResult.Ok(DVaultKeys("d", "approved", 1, listOf(DVaultWrap(1, wrap)))) else NResult.Offline }
        coEvery { api.patchNote(7, any()) } answers { take(secondArg()) }
        coEvery { api.createNote(any()) } answers { take(firstArg()) }
    }

    private fun take(b: JsonObject): NResult<NNote> {
        if (!online) return NResult.Offline
        sent += b
        return if (refused) NResult.Failed("stale_key", 409) else NResult.Ok(mockk(relaxed = true))
    }

    private fun sealed() = JsonObject().apply {
        addProperty("titleCipher", "t"); addProperty("cipher", "c"); addProperty("keyVersion", 1)
        add(NotizenOutbox.SEALED, JsonObject().apply { addProperty("id", "v"); addProperty("device", "d"); addProperty("wrap", "w1") })
    }

    private fun repo() = NotizenRepository(context, api, NotizenCache(context, setup))

    @Test
    fun `the key is the same - it goes out without what stays here`() = runBlocking {
        val repo = repo()
        repo.patchNote(7, sealed())
        assertEquals(1, repo.pending.value.size)
        online = true
        repo.flush()
        assertTrue(repo.pending.value.isEmpty())
        assertEquals("c", sent.single().get("cipher").asString)
        assertFalse(sent.single().has(NotizenOutbox.SEALED))
    }

    @Test
    fun `another key with the same version - it waits for the person, also after a new start, and goes out sealed again`() = runBlocking {
        repo().patchNote(7, sealed())
        online = true
        wrap = "w2"
        val repo = repo()
        repo.flush()
        assertTrue(sent.isEmpty())
        val w = repo.conflictFor(NotizenOutbox.NOTE, 7)
        assertNotNull(w)
        val again = sealed().apply { addProperty("cipher", "c2"); getAsJsonObject(NotizenOutbox.SEALED).addProperty("wrap", "w2") }
        repo.keepMine(w!!, again)
        repo.flush()
        assertEquals("c2", sent.single().get("cipher").asString)
        assertTrue(repo.pending.value.isEmpty())
    }
}
