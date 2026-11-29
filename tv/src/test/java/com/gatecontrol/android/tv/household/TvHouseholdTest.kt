package com.gatecontrol.android.tv.household

import com.gatecontrol.android.chat.ChatApi
import com.gatecontrol.android.chat.ChatConversationList
import com.gatecontrol.android.chat.ChatResult
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.DeviceSession
import com.gatecontrol.android.network.HouseholdPerson
import com.gatecontrol.android.network.HouseholdSignOutRequest
import com.gatecontrol.android.tv.chat.TvChatFixtures.conversation
import com.gatecontrol.android.tv.chat.TvChats
import com.gatecontrol.android.tv.drive.TvMediaSelection
import com.gatecontrol.android.tv.mail.TvMail
import com.gatecontrol.android.tv.notizen.TvNotizen
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The sign-in of a person on the household TV: the session only in memory, every way out (button, menu key, idle,
 * 2 minutes away, the server) clears what was personal and tells the server — except when the server ended it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvHouseholdTest {

    private val chatApi = mockk<ChatApi>(relaxed = true)
    private val chats = TvChats(chatApi).apply { scope = CoroutineScope(UnconfinedTestDispatcher()) }
    private val mail = mockk<TvMail>(relaxed = true)
    private val notes = mockk<TvNotizen>(relaxed = true)
    private val selection = TvMediaSelection()
    private val notices = TvSessionNotices().apply { scope = CoroutineScope(UnconfinedTestDispatcher()) }
    private val api = mockk<ApiClient>(relaxed = true)
    private val provider = mockk<ApiClientProvider> { every { getClient(any()) } returns api }
    private val setup = mockk<SetupRepository> { every { getServerUrl() } returns "https://gate.example.com" }
    private var now = 1_000_000L
    private lateinit var household: TvHousehold
    private val session = "S".repeat(43)
    private val alex = HouseholdPerson(7, "Alex", "A", "green")

    @BeforeEach
    fun setUp() {
        household = TvHousehold(provider, setup, TvSignOutCleaner(chats, mail, notes, selection, notices)).apply {
            clock = { now }
            // no ticker loop in these tests: the clock rules have their own test
            scope = CoroutineScope(UnconfinedTestDispatcher())
        }
        runBlocking {
            coEvery { chatApi.me() } returns ChatResult.Offline
            coEvery { chatApi.conversations(null) } returns ChatResult.Ok(ChatConversationList(listOf(conversation(5, "Privat")), emptyList(), null))
            chats.refresh(force = true)
        }
    }

    @AfterEach
    fun tearDown() {
        DeviceSession.clear()
    }

    private fun signIn() {
        assertTrue(household.signedIn(session, alex, "phone", 900, 14_400))
        assertEquals(1, chats.data.value.conversations.size)
    }

    @Test
    fun `signed in, the session is in memory and goes along, the person is known`() {
        signIn()
        assertEquals(session, DeviceSession.value)
        val s = household.signedIn.value!!
        assertEquals(TvPerson(7, "Alex", "A", "green"), s.person)
        assertEquals(900_000L, s.idleMs)
        assertEquals(14_400_000L, s.maxMs)
    }

    @Test
    fun `signing out clears chats, mail, notes and the viewer's list and tells the server`() {
        signIn()
        household.signOut(TvSessionClock.REASON_MENU_KEY)
        assertNull(household.signedIn.value)
        assertNull(DeviceSession.value)
        assertTrue(chats.data.value.conversations.isEmpty(), "no chat of the person stays")
        verify { mail.clear() }
        verify { notes.clear() }
        assertEquals(1, household.signedOut.value)
        coVerify { api.householdSignOutWith(session, HouseholdSignOutRequest("menu_key")) }
    }

    @Test
    fun `a notice on screen goes the moment the person signs out, a late one is not shown`() {
        signIn()
        val sid = TvSessionNoticeRules.sidOf(session)!!
        val notice = com.gatecontrol.android.notify.model.HouseholdNotice(1, com.gatecontrol.android.notify.model.HouseholdNotice.Kind.MAIL, "Mila", "Treffen", sid)
        notices.show(notice, DeviceSession.value, household.signedIn.value?.person)
        assertNotNull(notices.current.value)
        household.signOut(TvSessionClock.REASON_BUTTON)
        assertNull(notices.current.value)
        notices.show(notice, DeviceSession.value, household.signedIn.value?.person)
        assertNull(notices.current.value)
    }

    @Test
    fun `the server ended it (401 session_expired, push from the phone), cleared, nothing sent back`() {
        signIn()
        DeviceSession.expired(null)
        assertNull(household.signedIn.value)
        assertTrue(chats.data.value.conversations.isEmpty())
        assertEquals(1, household.signedOut.value)
        coVerify(exactly = 0) { api.householdSignOutWith(any(), any()) }
    }

    @Test
    fun `two minutes away sign out on return, a short look elsewhere does not`() {
        signIn()
        household.stopped()
        now += 60_000L
        household.started()
        assertNotNull(household.signedIn.value)
        household.stopped()
        now += TvSessionClock.BACKGROUND_MS
        household.started()
        assertNull(household.signedIn.value)
        coVerify { api.householdSignOutWith(session, HouseholdSignOutRequest("background")) }
    }

    @Test
    fun `a session the server would not accept is not taken`() {
        assertEquals(false, household.signedIn("short", alex, "pin", null, null))
        assertEquals(false, household.signedIn(session, HouseholdPerson(0, "x"), "pin", null, null))
        assertNull(household.signedIn.value)
        // nothing signed in: signing out does nothing
        household.signOut(TvSessionClock.REASON_BUTTON)
        assertEquals(0, household.signedOut.value)
    }
}
