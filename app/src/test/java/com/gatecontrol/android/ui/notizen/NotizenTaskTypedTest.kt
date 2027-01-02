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
    private var wait = CompletableDeferred<Unit>().apply { complete(Unit) }
    private val repo = mockk<NotizenRepository>(relaxed = true).also { r ->
        every { r.setup } returns app.setup
        every { r.changed } returns MutableSharedFlow()
        every { r.conflictFor(any(), any()) } returns null
        coEvery { r.meOrCached() } returns null
        coEvery { r.task(7) } returns NResult.Ok(NCached(detail, false))
        coEvery { r.patchTask(7, any(), any()) } coAnswers {
            sent += secondArg<JsonObject>()
            wait.await()
            arrived++
            NResult.Ok(NWritten(7, detail, false))
        }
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
}
