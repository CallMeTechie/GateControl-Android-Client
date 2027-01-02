package com.gatecontrol.android.ui.mail

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.mail.MResult
import com.gatecontrol.android.mail.MDraft
import com.gatecontrol.android.mail.MailApi
import com.gatecontrol.android.mail.MailCache
import com.gatecontrol.android.mail.MailJson
import com.gatecontrol.android.mail.MailRepository
import com.gatecontrol.android.navigation.Screen
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What is written in a mail while it is being saved by itself, or that cannot be saved, is not lost. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de")
class MailComposeAutosaveTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app = TestSignIn().apply { first() }
    private val time = TestCoroutineScheduler()
    private val api = mockk<MailApi>(relaxed = true)
    private val cache = mockk<MailCache>(relaxed = true) { every { setupRepository } returns app.setup }
    private val mail = mockk<MailRepository>(relaxed = true) {
        every { api } returns this@MailComposeAutosaveTest.api
        every { cache } returns this@MailComposeAutosaveTest.cache
        every { me } returns MutableStateFlow(null)
        every { changed } returns MutableSharedFlow()
        coEvery { refresh() } returns MResult.Offline
    }

    private fun obj(s: String): JsonObject = JsonParser.parseString(s).asJsonObject
    private fun draft(vararg atts: String) = MResult.Ok(
        MailJson.draft(obj("""{"id":4,"accountId":1,"to":[{"email":"anna@example.org"}],"subject":"Probe","html":"","attachments":[${atts.joinToString()}],"warnings":[]}"""))!!,
    )
    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher(time))

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val sent = mutableListOf<String>()

    /** The mail 4 is opened; the server answers each save with [answer]. */
    private fun open(answer: suspend (Int) -> MResult<MDraft>): MailComposeViewModel {
        sent.clear()
        coEvery { api.draft(4) } returns draft()
        coEvery { api.updateDraft(4, any()) } coAnswers {
            // (a request can be broken off, as a real one)
            kotlinx.coroutines.yield()
            sent += secondArg<JsonObject>().get("html").asString
            answer(sent.size)
        }
        return MailComposeViewModel(context, mail, SavedStateHandle(mapOf(Screen.MailCompose.ARG_DRAFT to "4"))).also { time.runCurrent() }
    }

    /** The page is gone, to the end: open inputs are counted for the whole app. */
    private fun MailComposeViewModel.end() {
        viewModelScope.cancel()
        time.runCurrent()
    }

    private fun MailComposeViewModel.type(text: String, thenMs: Long = 3_001) {
        setText(text)
        time.advanceTimeBy(thenMs)
        time.runCurrent()
    }

    @Test
    fun `a pause in writing saves the draft, closing afterwards loses nothing`() {
        val vm = open { draft() }
        vm.type("Eins")
        assertEquals(1, sent.size)
        assertTrue(sent.single().contains("Eins"))
        assertEquals(false, vm.state.value.saving)
        vm.close()
        time.runCurrent()
        assertEquals(1, sent.size)
        assertEquals(ComposeEvent.Saved, vm.event.value)
        vm.end()
    }

    @Test
    fun `written on while it is being saved - the rest is saved as well`() {
        for (close in listOf(false, true)) {
            val going = CompletableDeferred<Unit>()
            val vm = open { n -> if (n == 1) going.await(); draft() }
            vm.type("Eins")
            vm.type("Eins Zwei", if (close) 10 else 3_001)
            if (close) vm.close()
            going.complete(Unit)
            time.runCurrent()
            assertEquals(2, sent.size)
            assertTrue(sent.last().contains("Eins Zwei"))
            assertEquals(false, vm.state.value.saving)
            vm.end()
        }
    }

    @Test
    fun `it cannot be saved when closing - it stays open and says so`() {
        for (during in listOf(false, true)) {
            val going = CompletableDeferred<Unit>()
            val vm = open { going.await(); MResult.Offline }
            vm.type("Eins", if (during) 3_001 else 10)
            vm.close()
            going.complete(Unit)
            time.runCurrent()
            assertEquals(ComposeEvent.Toast("Der Entwurf konnte nicht gespeichert werden. Der Server ist gerade nicht erreichbar. Er bleibt hier offen. Mit „Verwerfen“ schließt du ihn ohne Speichern."), vm.event.value)
            vm.end()
        }
    }

    @Test
    fun `given up while the draft is just being made - none stays on the server`() {
        val going = CompletableDeferred<Unit>()
        val gone = mutableListOf<Long>()
        coEvery { api.createDraft(any()) } coAnswers { going.await(); draft() }
        coEvery { api.deleteDraft(any()) } coAnswers { gone += firstArg<Long>(); MResult.Ok(Unit) }
        val vm = MailComposeViewModel(context, mail, SavedStateHandle()).also { time.runCurrent() }
        vm.type("Eins")
        vm.discard()
        time.runCurrent()
        assertEquals("the answer is waited for", emptyList<Long>(), gone)
        going.complete(Unit)
        time.runCurrent()
        assertEquals(listOf(4L), gone)
        assertEquals(ComposeEvent.Discarded, vm.event.value)
        // … and nothing makes one again
        vm.setText("Zwei")
        time.advanceTimeBy(3_001)
        time.runCurrent()
        io.mockk.coVerify(exactly = 1) { api.createDraft(any()) }
        vm.end()
    }

    @Test
    fun `an answer is closed without a change while it is being saved - its draft goes as well`() {
        val going = CompletableDeferred<Unit>()
        val gone = mutableListOf<Long>()
        coEvery { api.createDraft(any()) } returns draft()
        coEvery { api.updateDraft(4, any()) } coAnswers { going.await(); draft() }
        coEvery { api.deleteDraft(any()) } coAnswers { gone += firstArg<Long>(); MResult.Ok(Unit) }
        val vm = MailComposeViewModel(context, mail, SavedStateHandle(mapOf(Screen.MailCompose.ARG_REF to "9", Screen.MailCompose.ARG_MODE to "reply"))).also { time.runCurrent() }
        kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch { vm.save() }
        time.runCurrent()
        vm.close()
        time.runCurrent()
        assertEquals(emptyList<Long>(), gone)
        going.complete(Unit)
        time.runCurrent()
        assertEquals(listOf(4L), gone)
        assertEquals(ComposeEvent.Discarded, vm.event.value)
        vm.end()
    }

    @Test
    fun `it is said to be saved only when the server took it - offline, refused, a new mail as well`() {
        for (new in listOf(false, true)) for (r in listOf(MResult.Offline, MResult.Failed("http_500", 500), MResult.Failed("forbidden", 403), draft())) {
            val vm = if (new) {
                coEvery { api.createDraft(any()) } returns r
                MailComposeViewModel(context, mail, SavedStateHandle()).also { time.runCurrent() }
            } else {
                open { r }
            }
            vm.type("Eins", 10)
            val events = mutableListOf<ComposeEvent>()
            repeat(2) {
                vm.close()
                time.runCurrent()
                vm.event.value?.let { events += it }
                vm.consumed()
            }
            val ok = r is MResult.Ok
            assertEquals("new: $new, $r", 2, events.count { if (ok) it == ComposeEvent.Saved else it is ComposeEvent.Toast && it.text.startsWith("Der Entwurf konnte nicht gespeichert werden.") })
            vm.end()
        }
    }
}
