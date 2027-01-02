package com.gatecontrol.android.ui.logbook

import androidx.lifecycle.ViewModelStore
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.logbook.LogbookApi
import com.gatecontrol.android.logbook.LogbookJson
import com.gatecontrol.android.logbook.LogbookRepository
import com.gatecontrol.android.logbook.LogbookResult
import com.gatecontrol.android.logbook.LogbookTripChange
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The note of a trip: what was typed is saved, over the note it was typed over and no other; what is not taken stays. */
@OptIn(ExperimentalCoroutinesApi::class)
class LogbookTypedNoteTest {
    private val app = TestSignIn().apply { first() }
    private val api = mockk<LogbookApi>(relaxed = true)
    private val month = LogbookJson.month(
        JsonParser.parseString(
            """{"ok":true,"month":"2026-10","currentMonth":"2026-10","vehicles":[{"id":3,"name":"Auto"}],"vehicleId":3,"canEdit":true,
            "summary":{"total":1,"private":0,"business":0,"commute":0,"open":0,"openCount":0,"count":2},"moving":false,
            "trips":[{"id":41,"date":"2026-10-20","note":"Alt"},{"id":42,"date":"2026-10-21"}]}""",
        ).asJsonObject,
    )!!
    /** The note of trip 41 on the server. */
    @Volatile private var onServer = "Alt"
    @Volatile private var online = true
    /** This one is not taken. */
    @Volatile private var refused: String? = null
    @Volatile private var wait = CompletableDeferred(Unit)
    private val sent = CopyOnWriteArrayList<Pair<Long, String?>>()
    private val repo = LogbookRepository(app.setup, api)
    private val store = ViewModelStore()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        coEvery { api.month(any(), any()) } answers { if (online) LogbookResult.Ok(month.copy(trips = month.trips.map { if (it.id == 41L) it.copy(note = onServer) else it })) else LogbookResult.Offline }
        coEvery { api.updateTrip(any(), any()) } coAnswers {
            val note = secondArg<LogbookTripChange>().note
            sent += firstArg<Long>() to note
            wait.await()
            if (!online || note == refused) LogbookResult.Offline else LogbookResult.Ok(month.trips.first { it.id == firstArg<Long>() }.copy(note = note)).also { if (firstArg<Long>() == 41L) onServer = note!! }
        }
    }

    @AfterEach fun tearDown() = Dispatchers.resetMain()

    private fun load() = runBlocking { repo.load(3, "2026-10") }

    /** The trip's page; the month is on the phone already. */
    private fun open(id: Long = 41): LogbookTripViewModel {
        if (repo.months.value.isEmpty()) load()
        return LogbookTripViewModel(repo).also { store.put("vm", it); it.show(id, 3, "2026-10") }
    }

    private fun LogbookTripViewModel.type(text: String) = typingNote(text, note.value.base)
    private val LogbookTripViewModel.asked get() = note.value.asked.map { it.note }

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(5)
        assertTrue(what())
    }

    private fun quiet() {
        Thread.sleep(60)
        until { repo.sending.value.isEmpty() }
    }

    private fun sentAre(vararg notes: String) {
        until { sent.size >= notes.size }
        quiet()
        assertEquals(notes.map { 41L to it }, sent.toList())
    }

    @Test
    fun `the page closes with the cursor still in the field - what was typed is saved`() {
        open().type("Weber GmbH ")
        store.clear()
        sentAre("Weber GmbH")
    }

    @Test
    fun `another trip is shown - the note goes to the one it was typed for`() {
        open().apply { type("Weber GmbH"); show(42, 3, "2026-10") }
        sentAre("Weber GmbH")
        store.clear()
    }

    @Test
    fun `a request under way arrives, once, when the page closes - and the field shows it meanwhile`() {
        wait = CompletableDeferred()
        val vm = open()
        vm.type("Weber GmbH")
        vm.saveNote()
        assertEquals("Weber GmbH", vm.note.value.shown)
        store.clear()
        wait.complete(Unit)
        sentAre("Weber GmbH")
    }

    @Test
    fun `typed back to what it was - nothing is sent`() {
        open().apply { type("Alt!"); type("Alt "); saveNote() }
        store.clear()
        sentAre()
    }

    @Test
    fun `signed in as somebody else meanwhile - it is neither saved nor kept there`() {
        open().type("Weber GmbH")
        app.other()
        store.clear()
        quiet()
        assertTrue(sent.isEmpty())
        assertTrue(repo.unsaved.value.isEmpty())
    }

    @Test
    fun `the field is left without typing - nothing is sent, whatever the note is by then`() {
        val vm = open()
        onServer = "Von Anna"
        load()
        vm.saveNote()
        store.clear()
        sentAre()
        assertEquals("Von Anna", onServer)
    }

    @Test
    fun `the field is left without typing, with a note that was not taken - it is not sent over the other one`() {
        val vm = notTaken()
        onServer = "Von Anna"
        online = true
        load()
        vm.saveNote()
        store.clear()
        sentAre()
        assertEquals("Von Anna", onServer)
        assertEquals("Weber GmbH", repo.unsaved.value[41L]?.single()?.note)
    }

    /** A page that is open with a note the server did not take. */
    private fun notTaken(): LogbookTripViewModel {
        load()
        online = false
        return open().apply { type("Weber GmbH"); saveNote(); quiet(); sent.clear() }
    }

    @Test
    fun `the note is changed while the person types - it is not replaced, the person decides`() {
        for (closes in listOf(true, false)) {
            onServer = "Alt"
            load()
            var vm = open()
            vm.type("W")
            onServer = "Von Anna"
            load()
            // typed on: it still began over the former one
            vm.type("Weber GmbH")
            assertEquals("Weber GmbH", vm.note.value.shown)
            if (closes) store.clear() else vm.saveNote()
            sentAre()
            if (closes) vm = open()
            quiet()
            assertEquals("Von Anna" to listOf("Weber GmbH"), vm.note.value.shown to vm.asked)
            vm.drop(vm.note.value.asked.single())
            assertEquals(emptyList<String>(), vm.asked)
            store.clear()
        }
        assertEquals("Von Anna", onServer)
    }

    @Test
    fun `decided - one's own text is saved over the other one`() {
        val vm = notTaken()
        assertEquals("Weber GmbH", vm.note.value.shown)
        assertNotNull(vm.note.value.waiting)
        online = true
        onServer = "Von Anna"
        load()
        assertEquals("Von Anna" to listOf("Weber GmbH"), vm.note.value.shown to vm.asked)
        vm.take(vm.note.value.asked.single())
        sentAre("Weber GmbH")
        assertEquals("Weber GmbH" to emptyList<String>(), vm.note.value.shown to vm.asked)
        store.clear()
    }

    @Test
    fun `not taken - kept, and sent again when the trip is opened, if the note there is still the same`() {
        notTaken()
        store.clear()
        // no connection yet, and another trip: nothing
        open()
        open(42)
        sentAre()
        online = true
        store.clear()
        val vm = open()
        sentAre("Weber GmbH")
        assertTrue(repo.unsaved.value.isEmpty())
        assertEquals("Weber GmbH", vm.note.value.shown)
        store.clear()
    }

    @Test
    fun `not taken, and the note on the server is another one by now - the phone does not know it yet, nothing is sent by itself`() {
        notTaken()
        store.clear()
        online = true
        onServer = "Von Anna"
        val vm = open()
        sentAre()
        assertEquals("Von Anna" to listOf("Weber GmbH"), vm.note.value.shown to vm.asked)
        store.clear()
    }

    @Test
    fun `not taken, typed on in it - the newer one takes its place`() {
        val vm = notTaken()
        vm.type("Weber GmbH, Angebot")
        vm.saveNote()
        quiet()
        assertEquals(listOf("Weber GmbH, Angebot"), repo.unsaved.value[41L]?.map { it.note })
        online = true
        vm.type("Weber GmbH, Angebot 2")
        vm.saveNote()
        quiet()
        assertEquals("Weber GmbH, Angebot 2", onServer)
        assertTrue(repo.unsaved.value.isEmpty())
        store.clear()
    }

    @Test
    fun `a newer note is not taken while the person is asked about an older one - both stay`() {
        val vm = notTaken()
        online = true
        onServer = "Von Anna"
        load()
        online = false
        vm.type("Ganz neu")
        vm.saveNote()
        quiet()
        assertEquals("Ganz neu" to listOf("Weber GmbH"), vm.note.value.shown to vm.asked)
        // … and when the newer one is taken, the older one is still asked about
        online = true
        vm.type("Ganz neu!")
        vm.saveNote()
        quiet()
        assertEquals("Ganz neu!" to listOf("Weber GmbH"), vm.note.value.shown to vm.asked)
        store.clear()
    }

    @Test
    fun `typed on while the first one is on its way - taken or not, the newer one is saved without a question`() {
        for (taken in listOf(true, false)) {
            onServer = "Alt"
            online = true
            load()
            sent.clear()
            wait = CompletableDeferred()
            val vm = open()
            vm.type("Weber")
            vm.saveNote()
            vm.type("Weber GmbH")
            vm.saveNote()
            refused = if (taken) null else "Weber"
            wait.complete(Unit)
            sentAre("Weber", "Weber GmbH")
            assertEquals("Weber GmbH" to "Weber GmbH", vm.note.value.shown to onServer)
            assertTrue(repo.unsaved.value.isEmpty())
            store.clear()
        }
    }

    @Test
    fun `somebody else signs in - nothing of what was not taken stays`() = runBlocking {
        notTaken()
        store.clear()
        app.other()
        repo.dropFormer(app.setup.signIn().owner)
        assertTrue(repo.unsaved.value.isEmpty())
    }
}
