package com.gatecontrol.android.ui.mail

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.mail.MResult
import com.gatecontrol.android.mail.MailApi
import com.gatecontrol.android.mail.MailCache
import com.gatecontrol.android.mail.MailJson
import com.gatecontrol.android.mail.MailRepository
import com.gatecontrol.android.navigation.Screen
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Mail 1.20.1: a mail does not go without an attachment that is gone — the person removes it here and sends again. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de")
class MailAttachmentGoneTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app = TestSignIn().apply { first() }
    private val time = TestCoroutineScheduler()
    private val api = mockk<MailApi>(relaxed = true)
    private val cache = mockk<MailCache>(relaxed = true) { every { setupRepository } returns app.setup }
    private val mail = mockk<MailRepository>(relaxed = true) {
        every { api } returns this@MailAttachmentGoneTest.api
        every { cache } returns this@MailAttachmentGoneTest.cache
        every { me } returns MutableStateFlow(null)
        every { changed } returns MutableSharedFlow()
        coEvery { refresh() } returns MResult.Offline
    }

    private fun obj(s: String): JsonObject = JsonParser.parseString(s).asJsonObject
    private fun draft(vararg atts: String) = MResult.Ok(
        MailJson.draft(obj("""{"id":4,"accountId":1,"to":[{"email":"anna@example.org"}],"subject":"Probe","html":"","attachments":[${atts.joinToString()}],"warnings":[]}"""))!!,
    )
    private val plan = """{"id":21,"name":"Plan.pdf","size":10,"mime":"application/pdf"}"""
    private val photo = """{"id":22,"name":"Foto.jpg","size":10,"mime":"image/jpeg"}"""

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher(time))

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the refused send names the attachment, removed it goes without it`() {
        val bodies = mutableListOf<JsonObject>()
        coEvery { api.draft(4) } returns draft(plan, photo)
        coEvery { api.updateDraft(4, capture(bodies)) } returnsMany listOf(draft(plan, photo), draft(photo))
        coEvery { api.send(4, null) } returns MResult.Failed("attachment_gone", 409, obj("""{"code":"attachment_gone","attachmentId":21,"name":"Plan.pdf"}"""))
        val vm = MailComposeViewModel(context, mail, SavedStateHandle(mapOf(Screen.MailCompose.ARG_DRAFT to "4")))
        try {
            time.runCurrent()
            vm.send()
            time.runCurrent()
            assertEquals(BlockedAttachment(21, "Plan.pdf", gone = true), vm.state.value.blockedAttachment)
            vm.removeBlocked()
            time.runCurrent()
            assertEquals(listOf("Foto.jpg"), vm.state.value.attachments.map { it.name })
            assertEquals(1, bodies.last().getAsJsonArray("attachments").size())
            coVerify(exactly = 2) { api.send(4, null) }
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `the outbox and an answer without a name have a text of their own`() {
        assertEquals("Ein Anhang ist nicht mehr da, weil die Mail dazu gelöscht wurde. Entferne ihn und sende neu.", mailText(context, "attachment_gone"))
        assertNull(com.gatecontrol.android.mail.MailLogic.goneAttachment(null, draft(plan, photo).value.attachments))
        assertEquals(22L, com.gatecontrol.android.mail.MailLogic.goneAttachment(obj("""{"name":"Foto.jpg"}"""), draft(plan, photo).value.attachments)?.id)
    }
}
