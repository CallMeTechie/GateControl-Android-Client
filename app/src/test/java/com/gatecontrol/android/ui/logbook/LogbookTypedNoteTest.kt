package com.gatecontrol.android.ui.logbook

import androidx.lifecycle.ViewModelStore
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.logbook.LogbookApi
import com.gatecontrol.android.logbook.LogbookJson
import com.gatecontrol.android.logbook.LogbookRepository
import com.gatecontrol.android.logbook.LogbookResult
import com.gatecontrol.android.logbook.LogbookTrip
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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The note of a trip is saved when the field is left — also when the page closes, or shows another trip, before that. */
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
    private val sent = CopyOnWriteArrayList<Pair<Long, String?>>()
    private var wait = CompletableDeferred(Unit)
    private var answer: LogbookResult<LogbookTrip> = LogbookResult.Ok(month.trips.first().copy(note = "Weber GmbH"))
    private val repo = LogbookRepository(app.setup, api)
    private val store = ViewModelStore()

    private fun open(): LogbookTripViewModel = runBlocking {
        coEvery { api.month(any(), any()) } returns LogbookResult.Ok(month)
        coEvery { api.updateTrip(any(), any()) } coAnswers {
            wait.await()
            sent += firstArg<Long>() to secondArg<LogbookTripChange>().note
            answer
        }
        repo.load(3, "2026-10")
        LogbookTripViewModel(repo).also { store.put("vm", it); it.show(41, 3, "2026-10") }
    }

    private fun arrived(n: Int): List<Pair<Long, String?>> {
        val until = System.currentTimeMillis() + 5_000
        while (sent.size < n && System.currentTimeMillis() < until) Thread.sleep(5)
        Thread.sleep(50)
        return sent.toList()
    }

    @BeforeEach fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the page closes with the cursor still in the field - what was typed is saved`() {
        open().typingNote("Weber GmbH ")
        store.clear()
        assertEquals(listOf<Pair<Long, String?>>(41L to "Weber GmbH"), arrived(1))
    }

    @Test
    fun `another trip is shown - the note goes to the one it was typed for`() {
        open().apply { typingNote("Weber GmbH"); show(42, 3, "2026-10") }
        assertEquals(listOf<Pair<Long, String?>>(41L to "Weber GmbH"), arrived(1))
        store.clear()
    }

    @Test
    fun `saved already, or not changed - once or not at all, and a request under way arrives`() {
        wait = CompletableDeferred()
        open().apply { typingNote("Weber GmbH"); saveNote("Weber GmbH") }
        store.clear()
        wait.complete(Unit)
        assertEquals(listOf<Pair<Long, String?>>(41L to "Weber GmbH"), arrived(1))
        open().typingNote("Alt ")
        store.clear()
        assertEquals(1, arrived(1).size)
    }

    @Test
    fun `signed in as somebody else meanwhile - it is not saved there`() {
        open().typingNote("Weber GmbH")
        app.other()
        store.clear()
        assertEquals(0, arrived(0).size)
    }

    @Test
    fun `not taken when the page closed - it is kept, and tried again when the trip is opened`() {
        answer = LogbookResult.Offline
        open().typingNote("Weber GmbH")
        store.clear()
        arrived(1)
        assertEquals(mapOf(41L to LogbookRepository.UnsavedNote("Weber GmbH", "Alt")), repo.unsaved.value)
        // another trip does not send it
        open().show(42, 3, "2026-10")
        val before = arrived(2).size
        store.clear()
        answer = LogbookResult.Ok(month.trips.first().copy(note = "Weber GmbH"))
        open()
        assertEquals(41L to "Weber GmbH", arrived(before + 1).last())
        assertEquals(emptyMap<Long, LogbookRepository.UnsavedNote>(), repo.unsaved.value)
        store.clear()
    }

    @Test
    fun `not taken, and somebody else signs in - nothing of it stays`() = runBlocking {
        answer = LogbookResult.Offline
        open().typingNote("Weber GmbH")
        store.clear()
        arrived(1)
        app.other()
        repo.dropFormer(app.setup.signIn().owner)
        assertEquals(emptyMap<Long, LogbookRepository.UnsavedNote>(), repo.unsaved.value)
    }

    private fun changedMeanwhile(): LogbookTripViewModel {
        answer = LogbookResult.Offline
        open().typingNote("Weber GmbH")
        store.clear()
        arrived(1)
        // the month on the phone still has the old one; on the server somebody else wrote something
        sent.clear()
        answer = LogbookResult.Ok(month.trips.first().copy(note = "Weber GmbH"))
        coEvery { api.month(any(), any()) } returns LogbookResult.Ok(month.copy(trips = month.trips.map { if (it.id == 41L) it.copy(note = "Von Anna") else it }))
        return LogbookTripViewModel(repo).also { store.put("vm", it); it.show(41, 3, "2026-10") }
    }

    @Test
    fun `not taken, and the note was changed meanwhile - nothing is sent by itself, the person decides`() {
        val vm = changedMeanwhile()
        assertEquals(0, arrived(0).size)
        assertEquals("Von Anna", vm.ui.value.trip?.note)
        // leaving the field as it is gives nothing up
        vm.saveNote("Von Anna")
        assertEquals("Weber GmbH", vm.unsaved.value[41L]?.note)
        vm.takeMine()
        assertEquals(listOf<Pair<Long, String?>>(41L to "Weber GmbH"), arrived(1))
        assertEquals(emptyMap<Long, LogbookRepository.UnsavedNote>(), vm.unsaved.value)
        store.clear()
    }

    @Test
    fun `not taken, and the note was changed meanwhile - given up, the other one stays`() {
        val vm = changedMeanwhile()
        vm.dropMine()
        store.clear()
        assertEquals(0, arrived(0).size)
        assertEquals(emptyMap<Long, LogbookRepository.UnsavedNote>(), repo.unsaved.value)
    }

    @Test
    fun `not taken, and still no connection when the trip is opened - it is not sent, it waits`() {
        answer = LogbookResult.Offline
        open().typingNote("Weber GmbH")
        store.clear()
        arrived(1)
        coEvery { api.month(any(), any()) } returns LogbookResult.Offline
        LogbookTripViewModel(repo).also { store.put("vm", it); it.show(41, 3, "2026-10") }
        assertEquals(1, arrived(1).size)
        assertEquals("Weber GmbH", repo.unsaved.value[41L]?.note)
        store.clear()
    }
}
