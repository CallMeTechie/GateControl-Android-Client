package com.gatecontrol.android.ui.notizen

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.drive.DVaultKeys
import com.gatecontrol.android.drive.DVaultWrap
import com.gatecontrol.android.drive.vault.DriveVaultCrypto
import com.gatecontrol.android.drive.vault.DriveVaultDeviceKey
import com.gatecontrol.android.familie.emergency.AesGcmCipher
import com.gatecontrol.android.notizen.NCached
import com.gatecontrol.android.notizen.NNav
import com.gatecontrol.android.notizen.NNote
import com.gatecontrol.android.notizen.NNoteSummary
import com.gatecontrol.android.notizen.NNotebook
import com.gatecontrol.android.notizen.NResult
import com.gatecontrol.android.notizen.NVault
import com.gatecontrol.android.notizen.NVaultRef
import com.gatecontrol.android.notizen.NWritten
import com.gatecontrol.android.notizen.NotesVault
import com.gatecontrol.android.notizen.NotizenApi
import com.gatecontrol.android.notizen.NotizenRepository
import com.gatecontrol.android.notizen.NotizenVaultSession
import com.google.gson.JsonObject
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.spec.SecretKeySpec

/** A note of a Tresor is open when it locks: nothing typed is lost, nothing readable stays. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotizenNoteLockTest {
    @TempDir lateinit var dir: File

    private val stored = ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val setup = SetupRepository(secure, object : LastOwner { override var owner: String? = null }).apply { save("https://one.example", "gc_one", 1) }

    private val cipher = AesGcmCipher { SecretKeySpec(ByteArray(32) { 9 }, "AES") }
    private var tk = DriveVaultCrypto.newVaultKey()
    private var time = 0L
    private val vid = DriveVaultCrypto.newVaultId()
    private val vault = NVault(vid, 5, "private", null, 1, null, false, emptyList(), 0)
    private val api = mockk<NotizenApi>(relaxed = true)
    private val session by lazy {
        val key = DriveVaultDeviceKey(File(dir, "device.key"), cipher, cipher, prefix = NotesVault.PREFIX)
        coEvery { api.vaultKeys(vid, any()) } answers {
            NResult.Ok(DVaultKeys(secondArg(), "approved", 1, listOf(DVaultWrap(1, DriveVaultCrypto.wrapKey(tk, key.publicKey(), vid, 1, prefix = NotesVault.PREFIX)))))
        }
        coEvery { api.vault(vid) } returns NResult.Ok(vault)
        NotizenVaultSession(api, key, { time }, 15 * 60_000L, com.gatecontrol.android.drive.vault.KnownVaultKeys(java.io.File.createTempFile("known", ".bin").apply { delete() }, com.gatecontrol.android.notizen.NotesVault.PREFIX, { it }, { it }))
    }

    private val ref = mockk<NVaultRef> { every { id } returns vid; every { nameCipher } returns null }
    private val notebook = NNotebook(5, null, "private", null, false, null, null, emptyList(), false, ref, null, 1, 0)
    private fun note(title: String, body: String, rev: Long) = NNote(
        NNoteSummary(7, 5, null, null, NotesVault.encryptName(tk, vid, 1, title), 1, true, false, null, null, null, null, 0, 0, emptyList(), null, 0, 0, rev),
        null, NotesVault.encryptText(tk, vid, 1, body), null, true, emptyList(), emptyList(),
    )

    /** What the server (or the outbox) got, decrypted: title to text. */
    private val saved = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
    private var answer: suspend (Int) -> Boolean = { true }
    private fun take(b: JsonObject) = (NotesVault.decryptName({ tk }, vid, b.get("titleCipher").asString) to NotesVault.decryptText({ tk }, vid, b.get("cipher").asString)).also { saved += it }
    private suspend fun answered(b: JsonObject): NResult<NWritten<NNote>> {
        val (t, text) = take(b)
        return if (answer(saved.size)) NResult.Ok(NWritten(7, note(t, text, 1L + saved.size), false)) else NResult.Failed("server", 500)
    }

    private val repo = mockk<NotizenRepository>(relaxed = true).also { r ->
        every { r.setup } returns setup
        every { r.changed } returns MutableSharedFlow()
        every { r.currentArea() } returns "private"
        every { r.knownRev(any()) } returns null
        every { r.conflictFor(any(), any()) } returns null
        coEvery { r.meOrCached() } returns null
        coEvery { r.nav(any()) } returns NResult.Ok(NCached(NNav("private", emptyMap(), emptyList(), emptyList(), emptyList(), 1, listOf(notebook), emptyList()), false))
        coEvery { r.note(7) } answers { NResult.Ok(NCached(note("Titel", "Text", 1), false)) }
        coEvery { r.patchNote(7, any()) } coAnswers { answered(secondArg()) }
        coEvery { r.createNote(any()) } coAnswers { answered(firstArg()) }
        every { r.saveLater(any(), any()) } answers { val block = secondArg<suspend () -> Unit>(); CoroutineScope(Dispatchers.Unconfined).launch { block() }; Unit }
    }

    private val main = UnconfinedTestDispatcher()
    @BeforeEach fun setUp() = Dispatchers.setMain(main)
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    private val store = ViewModelStore()
    private suspend fun opened(new: Boolean = false): NotizenNoteViewModel {
        session.open(vault)
        val vm = NotizenNoteViewModel(repo, session, SavedStateHandle(if (new) mapOf("id" to "0", "notebook" to "5") else mapOf("id" to "7")))
        store.put("vm", vm)
        return vm
    }

    private fun NotizenNoteViewModel.isEmpty() = ui.value.run { title.isEmpty() && body.isEmpty() && pictures.isEmpty() && locked && !editing }

    @Test
    fun `nothing typed - it closes, and shows again once it is opened`() = runBlocking {
        val vm = opened()
        assertEquals("Text", vm.ui.value.body)
        session.lock()
        assertTrue(vm.isEmpty())
        vm.unlocked()
        assertTrue(vm.isEmpty(), "still locked")
        session.open(vault)
        vm.unlocked()
        assertEquals(Triple("Titel", "Text", false), vm.ui.value.run { Triple(title, body, locked) })
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `typed right before it locks - it is saved, the page is empty, closing needs no question`() = runBlocking {
        val vm = opened()
        vm.startEditing()
        vm.setTitle("Neu")
        vm.setBody("Getippt")
        session.lock()
        assertTrue(vm.isEmpty())
        assertEquals(listOf("Neu" to "Getippt"), saved.toList())
        assertFalse(vm.ui.value.waiting || vm.ui.value.dirty)
        store.clear()
        assertEquals(1, saved.size)
    }

    @Test
    fun `another key with the same version - what is typed stays on the page, or sealed while it locks, and is saved once confirmed`() = runBlocking {
        val vm = opened()
        val first = tk
        // (the server names another key, this phone cannot tell who made it)
        tk = DriveVaultCrypto.newVaultKey()
        time += 31_000
        vm.setBody("Getippt")
        vm.saveNow()
        kotlinx.coroutines.withTimeout(5_000) { while (vm.message.value == null || vm.ui.value.saving) kotlinx.coroutines.delay(10) }
        assertTrue(saved.isEmpty())
        assertEquals(NotizenVaultSession.CODE_KEY_CHECK, vm.message.value)
        assertEquals("Getippt" to true, vm.ui.value.body to vm.ui.value.dirty)
        session.lock()
        assertTrue(vm.isEmpty() && vm.ui.value.waiting && saved.isEmpty())
        session.open(vault)
        vm.unlocked()
        assertEquals("Getippt" to true, vm.ui.value.body to vm.ui.value.dirty)
        assertTrue(saved.isEmpty())
        val q = vm.keyQuestion()!!
        var ok: Boolean? = null
        vm.answerKey(q.copy(code = "x"), false) { ok = it }
        assertEquals(false, ok)
        vm.answerKey(q, false) { ok = it }
        assertEquals(true, ok)
        assertEquals(listOf("Titel" to "Getippt"), saved.toList())
        assertFalse(vm.ui.value.dirty || first.contentEquals(tk))
        assertNull(vm.keyQuestion())
    }

    @Test
    fun `other keys are seen but do not come - the text stays on the page, however soon it is tried again`() = runBlocking {
        val vm = opened()
        tk = DriveVaultCrypto.newVaultKey()
        coEvery { api.vault(vid) } returns NResult.Offline
        time += 31_000
        vm.setBody("Getippt")
        repeat(3) {
            vm.consumeMessage()
            vm.saveNow()
            kotlinx.coroutines.withTimeout(5_000) { while (vm.message.value == null || vm.ui.value.saving) kotlinx.coroutines.delay(10) }
            assertEquals("stale_key", vm.message.value)
        }
        assertTrue(saved.isEmpty() && vm.ui.value.dirty)
        coEvery { api.vault(vid) } returns NResult.Ok(vault)
        vm.consumeMessage()
        vm.saveNow()
        kotlinx.coroutines.withTimeout(5_000) { while (vm.message.value == null || vm.ui.value.saving) kotlinx.coroutines.delay(10) }
        assertEquals(NotizenVaultSession.CODE_KEY_CHECK, vm.message.value)
    }

    @Test
    fun `it cannot be saved - it waits as ciphertext, comes back when opened and is saved`() = runBlocking {
        answer = { it > 1 }
        val vm = opened()
        vm.setBody("Getippt")
        session.lock()
        assertTrue(vm.isEmpty())
        assertTrue(vm.ui.value.waiting)
        session.open(vault)
        vm.unlocked()
        assertEquals("Getippt", vm.ui.value.body)
        assertEquals(listOf("Titel" to "Getippt", "Titel" to "Getippt"), saved.toList())
        assertFalse(vm.ui.value.waiting || vm.ui.value.dirty || vm.ui.value.locked)
    }

    @Test
    fun `the page closes while it waits - tried once more, unless it was discarded`() = runBlocking {
        for (discard in listOf(false, true)) {
            saved.clear()
            answer = { it > 1 }
            val vm = opened()
            vm.setBody("Getippt")
            session.lock()
            if (discard) vm.discardWaiting()
            store.clear()
            assertEquals(if (discard) 1 else 2, saved.size)
        }
    }

    @Test
    fun `it locks while it is being saved - the page is empty, what was typed since goes out too`() = runBlocking {
        for (since in listOf(false, true)) for (works in listOf(true, false)) {
            saved.clear()
            val going = CompletableDeferred<Unit>()
            answer = { n -> if (n == 1) { going.await(); works } else true }
            val vm = opened()
            vm.setBody("Eins")
            vm.saveNow()
            if (since) vm.setBody("Zwei")
            session.lock()
            assertTrue(vm.isEmpty())
            going.complete(Unit)
            assertTrue(vm.isEmpty(), "$since $works")
            assertEquals(listOf("Eins") + listOfNotNull("Zwei".takeIf { since }), saved.map { it.second })
            assertEquals(!since && !works, vm.ui.value.waiting, "$since $works")
            store.clear()
        }
    }

    @Test
    fun `a new note - the same`() = runBlocking {
        for (during in listOf(false, true)) {
            saved.clear()
            val going = CompletableDeferred<Unit>()
            answer = { if (during && it == 1) going.await(); true }
            val vm = opened(new = true)
            vm.setBody("Ganz neu")
            if (during) vm.saveNow()
            session.lock()
            assertTrue(vm.isEmpty())
            going.complete(Unit)
            assertTrue(vm.isEmpty())
            assertEquals(listOf("Ganz neu"), saved.map { it.second })
            session.open(vault)
            vm.unlocked()
            assertEquals("Ganz neu", vm.ui.value.body)
            store.clear()
        }
    }

    // ── saved by itself, a pause after typing ───────────────

    /** An ordinary note, or one of a Tresor. */
    private suspend fun note(tresor: Boolean): NotizenNoteViewModel {
        if (!tresor) {
            coEvery { repo.note(7) } answers {
                NResult.Ok(NCached(note("", "", 1).let { n -> n.copy(summary = n.summary.copy(encrypted = false, title = "Titel", titleCipher = null), body = "Text", cipher = null) }, false))
            }
            coEvery { repo.patchNote(7, any()) } coAnswers {
                val b = secondArg<JsonObject>()
                saved += b.get("title").asString to b.get("body").asString
                // (a request can be broken off, as a real one)
                kotlinx.coroutines.yield()
                if (answer(saved.size)) NResult.Ok(NWritten(7, null, false)) else NResult.Offline
            }
        }
        return opened()
    }

    private fun pause(ms: Long = 1_501) {
        main.scheduler.advanceTimeBy(ms)
        main.scheduler.runCurrent()
    }

    @Test
    fun `typed on while it is being saved by itself - all of it is saved`() = runBlocking {
        for (tresor in listOf(false, true)) {
            saved.clear()
            val going = CompletableDeferred<Unit>()
            answer = { if (it == 1) going.await(); true }
            val vm = note(tresor)
            vm.setBody("Eins")
            pause()
            vm.setBody("Eins Zwei")
            pause()
            assertEquals(1, saved.size, "one request at a time")
            going.complete(Unit)
            pause()
            assertEquals(listOf("Eins", "Eins Zwei"), saved.map { it.second }, "Tresor: $tresor")
            assertFalse(vm.ui.value.saving || vm.ui.value.dirty)
            vm.setBody("Drei")
            pause()
            assertEquals("Drei", saved.last().second)
            store.clear()
        }
    }

    @Test
    fun `the page closes while it is being saved - what is not there yet goes out after it`() = runBlocking {
        for (tresor in listOf(false, true)) for (since in listOf(false, true)) for (arrives in listOf(true, false)) {
            saved.clear()
            val going = CompletableDeferred<Unit>()
            answer = { n -> if (n == 1) { going.await(); arrives } else true }
            val vm = note(tresor)
            vm.setBody("Eins")
            pause()
            if (since) vm.setBody("Eins Zwei")
            store.clear()
            going.complete(Unit)
            pause()
            val want = listOf("Eins") + listOfNotNull(if (since) "Eins Zwei" else "Eins".takeIf { !arrives })
            assertEquals(want, saved.map { it.second }, "Tresor: $tresor, since: $since, arrives: $arrives")
        }
    }

    @Test
    fun `it locks while it is being saved by itself - opened again the rest is saved too`() = runBlocking {
        val going = CompletableDeferred<Unit>()
        answer = { if (it == 1) going.await(); true }
        val vm = note(tresor = true)
        vm.setBody("Eins")
        pause()
        session.lock()
        assertTrue(vm.isEmpty())
        session.open(vault)
        vm.unlocked()
        vm.setBody("Eins Zwei")
        going.complete(Unit)
        pause()
        assertEquals("Eins Zwei", saved.last().second)
        assertFalse(vm.ui.value.saving || vm.ui.value.dirty || vm.ui.value.waiting)
    }

    @Test
    fun `without a connection - it is kept on the page and tried again with the next change`() = runBlocking {
        answer = { it > 1 }
        val vm = note(tresor = false)
        vm.setBody("Eins")
        pause()
        assertTrue(vm.ui.value.dirty && !vm.ui.value.saving)
        vm.setBody("Eins Zwei")
        pause()
        assertEquals(listOf("Eins", "Eins Zwei"), saved.map { it.second })
        assertFalse(vm.ui.value.dirty)
    }

    @Test
    fun `locked - nothing is put into the empty page`() = runBlocking {
        val vm = note(tresor = true)
        session.lock()
        vm.setTitle("x")
        vm.setBody("x")
        vm.keepMine()
        pause()
        assertTrue(vm.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a text shared into a new note does not come back after it locked`() = runBlocking {
        session.open(vault)
        answer = { false }
        val vm = NotizenNoteViewModel(repo, session, SavedStateHandle(mapOf("id" to "0", "notebook" to "5", "text" to "Geteilt")))
        store.put("vm", vm)
        session.lock()
        vm.load()
        assertTrue(vm.isEmpty())
        answer = { true }
        session.open(vault)
        vm.unlocked()
        assertEquals("Geteilt", saved.last().let { (it.first + " " + it.second).trim() })
    }

    @Test
    fun `signed in as somebody else when the page closes - nothing of the note stays`() = runBlocking {
        for (tresor in listOf(true, false)) {
            val vm = note(tresor)
            vm.setBody("Eins")
            setup.save("https://one.example", "gc_two", 2)
            store.clear()
            assertEquals("" to "", vm.ui.value.title to vm.ui.value.body)
            // … nor is it asked to close when the Tresor locks
            session.lock()
            assertFalse(vm.ui.value.locked)
            assertTrue(saved.isEmpty())
            setup.save("https://one.example", "gc_one", 1)
        }
    }
}
