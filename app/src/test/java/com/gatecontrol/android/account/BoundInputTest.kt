package com.gatecontrol.android.account

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.R
import com.gatecontrol.android.chat.ChatExtrasRepository
import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.chat.ChatResult
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.mail.MCard
import com.gatecontrol.android.mail.MCardName
import com.gatecontrol.android.mail.MResult
import com.gatecontrol.android.mail.MailApi
import com.gatecontrol.android.mail.MailCache
import com.gatecontrol.android.mail.MailPimRepository
import com.gatecontrol.android.mail.MailRepository
import com.gatecontrol.android.mail.createCard
import com.gatecontrol.android.mail.createEvent
import com.gatecontrol.android.notizen.NResult
import com.gatecontrol.android.notizen.NotizenRepository
import com.gatecontrol.android.ui.chat.status.StatusNotice
import com.gatecontrol.android.ui.chat.status.StatusViewModel
import com.gatecontrol.android.ui.mail.ComposeEvent
import com.gatecontrol.android.ui.mail.MailComposeViewModel
import com.gatecontrol.android.ui.mail.RecipientField
import com.gatecontrol.android.ui.mail.calendar.MailEventEditViewModel
import com.gatecontrol.android.ui.mail.contacts.MailContactEditViewModel
import com.gatecontrol.android.ui.notizen.NotizenNoteViewModel
import com.gatecontrol.android.ui.notizen.NotizenQuickViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What was typed before the app was signed in anew is not sent and not saved as a draft under the other account. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de")
class BoundInputTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app = TestSignIn()
    private val time = TestCoroutineScheduler()
    private val open = mutableListOf<ViewModel>()

    private val api = mockk<MailApi>(relaxed = true)
    private val pim = mockk<MailPimRepository>(relaxed = true) {
        every { calendars } returns MutableStateFlow(null)
        every { books } returns MutableStateFlow(null)
    }
    private val cache = mockk<MailCache>(relaxed = true) { every { setupRepository } returns app.setup }
    private val mail = mockk<MailRepository>(relaxed = true) {
        every { api } returns this@BoundInputTest.api
        every { pim } returns this@BoundInputTest.pim
        every { cache } returns this@BoundInputTest.cache
        every { me } returns MutableStateFlow(null)
        every { changed } returns MutableSharedFlow()
        coEvery { refresh() } returns MResult.Offline
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(time))
        app.first()
    }

    @After
    fun tearDown() {
        open.forEach { it.viewModelScope.cancel() }
        time.runCurrent()
        assertEquals("closed screens count no more", 0, runBlocking { OpenInputs.unsent() })
        Dispatchers.resetMain()
    }

    private fun <T : ViewModel> opened(vm: T): T = vm.also { open += it; time.runCurrent() }
    private fun unsent() = runBlocking { OpenInputs.unsent() }

    private fun compose() = opened(MailComposeViewModel(context, mail, SavedStateHandle())).apply {
        commit(RecipientField.TO, "anna@example.org,")
        setText("Probetext")
    }

    @Test
    fun `a mail begun before is neither saved as a draft nor sent, and the person reads why`() {
        val vm = compose()
        assertEquals("asked about before the change", 1, unsent())
        app.other()
        assertEquals("the former sign-in's is no longer this one's", 0, unsent())
        // the autosave
        time.advanceTimeBy(10_000)
        assertEquals(BoundInput.CHANGED, vm.state.value.error)
        vm.send()
        time.runCurrent()
        assertEquals(ComposeEvent.Toast(context.getString(R.string.account_input_former)), vm.event.value)
        assertFalse(vm.state.value.sending)
        coVerify(exactly = 0) { api.createDraft(any()) }
        coVerify(exactly = 0) { api.send(any(), any()) }
        // the screen can be left
        vm.close()
        time.runCurrent()
        assertEquals(ComposeEvent.Discarded, vm.event.value)
        coVerify(exactly = 0) { api.createDraft(any()) }
    }

    @Test
    fun `closing says it once before the screen goes`() {
        val vm = compose()
        app.other()
        vm.close()
        time.runCurrent()
        assertEquals(ComposeEvent.Toast(context.getString(R.string.account_input_former)), vm.event.value)
        vm.close()
        time.runCurrent()
        assertEquals(ComposeEvent.Discarded, vm.event.value)
    }

    @Test
    fun `the same person's new token and a sign-in that cannot be read change nothing`() {
        coEvery { api.createDraft(any()) } returns MResult.Offline
        val vm = compose()
        app.samePerson()
        time.advanceTimeBy(10_000)
        coVerify(exactly = 1) { api.createDraft(any()) }
        assertEquals("offline", vm.state.value.error)
        app.readable = false
        vm.send()
        time.runCurrent()
        coVerify(exactly = 2) { api.createDraft(any()) }
        app.readable = true
    }

    @Test
    fun `the requests carry the sign-in the screen was opened under`() {
        val seen = mutableListOf<SignIn?>()
        coEvery { api.createDraft(any()) } coAnswers { seen += SignIn.bound(); MResult.Offline }
        val mine = app.setup.signIn()
        compose()
        time.advanceTimeBy(10_000)
        assertEquals(listOf<SignIn?>(mine), seen)
    }

    @Test
    fun `an event and a contact are not saved under the other account`() {
        val event = opened(MailEventEditViewModel(mail, SavedStateHandle()))
        assertEquals("nothing typed yet", 0, unsent())
        event.edit { it.copy(title = "Probe", calendarId = 3) }
        val contact = opened(MailContactEditViewModel(mail, SavedStateHandle()))
        contact.edit { it: MCard -> it.copy(name = MCardName(given = "Anna")) }
        assertEquals(2, unsent())
        app.other()
        io.mockk.mockkStatic("com.gatecontrol.android.mail.MailPimCallsKt")
        try {
            event.save()
            contact.save()
            time.runCurrent()
            coVerify(exactly = 0) { api.createEvent(any()) }
            coVerify(exactly = 0) { api.createCard(any()) }
        } finally {
            io.mockk.unmockkStatic("com.gatecontrol.android.mail.MailPimCallsKt")
        }
        assertEquals(BoundInput.CHANGED, (event.state.value.failure as MResult.Failed).code)
        assertEquals(BoundInput.CHANGED, contact.state.value.message)
        assertFalse(event.state.value.done)
    }

    @Test
    fun `a note and a quick task are not saved under the other account, also not when the screen closes`() {
        val notes = mockk<NotizenRepository>(relaxed = true) {
            coEvery { api.people() } returns NResult.Ok(emptyList())
            every { setup } returns app.setup
            every { changed } returns MutableSharedFlow()
            every { pending } returns MutableStateFlow(emptyList())
            every { currentArea() } returns "private"
            coEvery { meOrCached() } returns null
            coEvery { nav(any()) } returns NResult.Offline
            coEvery { createNote(any()) } returns NResult.Offline
        }
        val note = opened(NotizenNoteViewModel(notes, mockk(relaxed = true), SavedStateHandle()))
        note.setBody("Probetext")
        val hasty = opened(NotizenNoteViewModel(notes, mockk(relaxed = true), SavedStateHandle()))
        hasty.setBody("Zuletzt getippt")
        val quick = opened(NotizenQuickViewModel(notes, mockk(relaxed = true), SavedStateHandle(mapOf("text" to "Probe", "mode" to "note"))))
        assertEquals(3, unsent())
        app.other()
        // closed before the page could say it
        androidx.lifecycle.ViewModelStore().apply { put("note", hasty); clear() }
        io.mockk.verify(exactly = 1) { notes.sayFormer() }
        time.advanceTimeBy(10_000)
        assertEquals(BoundInput.CHANGED, note.message.value)
        quick.save()
        time.runCurrent()
        assertEquals(BoundInput.CHANGED, quick.message.value)
        assertFalse(quick.ui.value.done)
        androidx.lifecycle.ViewModelStore().apply { put("note", note); clear() }
        coVerify(exactly = 0) { notes.createNote(any()) }
        io.mockk.verify(exactly = 0) { notes.saveLater(any(), any()) }
        io.mockk.verify(exactly = 1) { notes.sayFormer() }
    }

    @Test
    fun `a status page opened before the change sends nothing, one opened after it does`() {
        val chats = mockk<ChatRepository>(relaxed = true) {
            every { signInNow() } answers { app.setup.signIn() }
            every { setup } returns app.setup
            every { profile } returns MutableStateFlow(null)
        }
        val seen = mutableListOf<SignIn?>()
        val extras = mockk<ChatExtrasRepository>(relaxed = true) {
            every { feed } returns MutableStateFlow(null)
            coEvery { setStatus(any()) } coAnswers { seen += SignIn.bound(); ChatResult.Ok(null) }
        }
        val vm = opened(StatusViewModel(chats, extras))
        val page = vm.openedFor()
        vm.writing(page, true)
        assertEquals("asked about before the change", 1, unsent())
        vm.writing(page, false)
        assertEquals(0, unsent())
        vm.writing(page, true)
        app.other()
        assertEquals(0, unsent())
        vm.save(page, "Probe", "none", null, "all", emptyList(), null, null) {}
        time.runCurrent()
        assertTrue(seen.isEmpty())
        assertEquals(StatusNotice.Error(BoundInput.CHANGED), runBlocking { vm.notice.first() })
        vm.save(vm.openedFor(), "Probe", "none", null, "all", emptyList(), null, null) {}
        time.runCurrent()
        assertEquals(listOf<SignIn?>(app.setup.signIn()), seen)
    }
}
