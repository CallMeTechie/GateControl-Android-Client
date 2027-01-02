package com.gatecontrol.android.ui.notizen

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.notizen.NCached
import com.gatecontrol.android.notizen.NResult
import com.gatecontrol.android.notizen.NWritten
import com.gatecontrol.android.notizen.NotizenJson
import com.gatecontrol.android.notizen.NotizenRepository
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Title and note of a task are saved when the person leaves the field — also when the page closes before that. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotizenTaskTypedTest {
    private val app = TestSignIn().apply { first() }
    private val detail = NotizenJson.taskDetail(JsonParser.parseString("""{"ok":true,"task":{"id":7,"title":"Einkaufen","note":"Milch","listId":1,"position":1,"updatedAt":1}}""").asJsonObject)!!
    private val sent = mutableListOf<JsonObject>()
    private var arrived = 0
    private var refusal: NResult<Nothing>? = null
    private val all = kotlinx.coroutines.flow.MutableStateFlow<Map<Long, NotizenRepository.Unsaved>>(emptyMap())
    private val kept get() = all.value[7L]
    private var wait = CompletableDeferred<Unit>().apply { complete(Unit) }
    private val repo = mockk<NotizenRepository>(relaxed = true).also { r ->
        every { r.setup } returns app.setup
        every { r.changed } returns MutableSharedFlow()
        coEvery { r.api.people() } returns NResult.Ok(emptyList())
        every { r.conflictFor(any(), any()) } returns null
        coEvery { r.meOrCached() } returns null
        coEvery { r.task(7) } returns NResult.Ok(NCached(detail, false))
        coEvery { r.patchTask(7, any(), any()) } coAnswers {
            sent += secondArg<JsonObject>()
            wait.await()
            arrived++
            refusal ?: NResult.Ok(NWritten(7, detail, false))
        }
        every { r.keepUnsaved(any()) } answers { all.value = mapOf(7L to firstArg()) }
        every { r.unsaved } returns all
        every { r.dropUnsaved(7, any()) } answers { all.value = listOfNotNull(secondArg<NotizenRepository.Unsaved?>()).associateBy { 7L } }
        every { r.saveLater(any(), any()) } answers { val block = secondArg<suspend () -> Unit>(); CoroutineScope(Dispatchers.Unconfined).launch { block() }; Unit }
    }
    private val store = ViewModelStore()
    private fun open() = NotizenTaskViewModel(repo, mockk(relaxed = true), mockk(relaxed = true), SavedStateHandle(mapOf("id" to "7"))).also { store.put("vm", it) }

    @BeforeEach fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the page closes with the cursor still in the field - what was typed is saved`() {
        open().apply { typing("note", "Milch und Brot"); typing("title", "Einkaufen!") }
        store.clear()
        assertEquals(1, arrived)
        assertEquals("Einkaufen!" to "Milch und Brot", sent.single().run { get("title").asString to get("note").asString })
    }

    @Test
    fun `nothing changed, an empty title, or saved already - nothing goes out when it closes`() {
        open().apply { typing("note", "Milch"); typing("title", " ") }
        store.clear()
        assertEquals(0, sent.size)
        open().apply { typing("note", "Brot"); setNote("Brot") }
        store.clear()
        assertEquals(1, sent.size)
    }

    @Test
    fun `the page closes while the field is being saved - it arrives`() {
        wait = CompletableDeferred()
        open().apply { typing("note", "Brot"); setNote("Brot") }
        store.clear()
        wait.complete(Unit)
        assertEquals(1, arrived)
    }

    @Test
    fun `refused or offline when the page closed - it is told, and the text is there again`() {
        for (r in listOf(NResult.Failed("conflict", 409), NResult.Failed("http_500", 500), NResult.Offline)) for (during in listOf(false, true)) {
            refusal = r
            wait = CompletableDeferred()
            open().apply { typing("note", "Brot"); if (during) setNote("Brot") }
            store.clear()
            wait.complete(Unit)
            assertEquals(NotizenRepository.Unsaved(7, "Einkaufen", "Brot", null), kept)
            // opened again: refused once more it stays, taken it goes, and the field shows it
            val vm = open()
            assertEquals("Brot", vm.ui.value.unsaved?.note)
            vm.saveUnsaved()
            assertEquals("Brot", vm.ui.value.unsaved?.note)
            refusal = null
            coEvery { repo.patchTask(7, any(), null) } returns NResult.Ok(NWritten(7, null, true))
            vm.saveUnsaved()
            assertEquals(null to "Brot", vm.ui.value.unsaved to vm.ui.value.detail?.note)
            assertEquals(null, kept)
            store.clear()
            coEvery { repo.patchTask(7, any(), any()) } coAnswers { wait.await(); refusal ?: NResult.Ok(NWritten(7, detail, false)) }
        }
    }

    @Test
    fun `refused while the page is open - the page says so itself`() {
        refusal = NResult.Failed("http_500", 500)
        open().setNote("Brot")
        assertEquals(null, kept)
        store.clear()
    }

    @Test
    fun `refused when the page is open again already - the card shows at once`() {
        refusal = NResult.Offline
        wait = CompletableDeferred()
        open().typing("note", "Brot")
        store.clear()
        val vm = open()
        assertEquals(null, vm.ui.value.unsaved)
        wait.complete(Unit)
        assertEquals("Brot", vm.ui.value.unsaved?.note)
        store.clear()
    }

    @Test
    fun `signed in as somebody else while it goes out - nothing is kept or told`() {
        refusal = NResult.Offline
        wait = CompletableDeferred()
        open().typing("note", "Brot")
        store.clear()
        app.other()
        wait.complete(Unit)
        assertEquals(1, arrived)
        assertEquals(null, kept)
    }

    @Test
    fun `saved again - what was written into the field since stays, the earlier text is still there`() {
        all.value = mapOf(7L to NotizenRepository.Unsaved(7, "Einkaufen", "Brot", "Einkaufen!"))
        val vm = open()
        vm.typing("note", "Ganz neu")
        vm.saveUnsaved()
        assertEquals("""{"title":"Einkaufen!"}""", sent.single().toString())
        assertEquals(NotizenRepository.Unsaved(7, "Einkaufen", "Brot", null), vm.ui.value.unsaved)
        assertEquals(1 to 0, vm.ui.value.titleShown to vm.ui.value.noteShown)
        assertEquals("unsaved_newer", vm.message.value)
        // only the field with the newer text is left: nothing is sent
        vm.saveUnsaved()
        assertEquals(1, sent.size)
        store.clear()
        assertEquals("Ganz neu", sent.last().get("note").asString)
    }
}
