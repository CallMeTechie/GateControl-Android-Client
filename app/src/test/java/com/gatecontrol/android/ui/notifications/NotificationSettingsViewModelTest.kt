package com.gatecontrol.android.ui.notifications

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.notify.PushClient
import com.gatecontrol.android.notify.PushMode
import com.gatecontrol.android.notify.PushPlatform
import com.gatecontrol.android.notify.PushPrefsStore
import com.gatecontrol.android.notify.PushRepository
import com.gatecontrol.android.notify.PushStatus
import com.gatecontrol.android.notify.model.PushTopic
import com.gatecontrol.android.notify.model.QuietHours
import com.gatecontrol.android.notify.model.QuietInfo
import com.gatecontrol.android.push.PortalLinkResolver
import com.gatecontrol.android.push.PushController
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationSettingsViewModelTest {

    @TempDir lateinit var dir: File

    private lateinit var store: PushPrefsStore
    private val email = MutableStateFlow(com.gatecontrol.android.notify.model.EmailChannel.UNKNOWN)
    private val repository: PushRepository = mockk(relaxed = true) { every { email } returns this@NotificationSettingsViewModelTest.email }
    private val controller: PushController = mockk(relaxed = true)
    private val portal: PortalLinkResolver = mockk(relaxed = true)
    private val status = MutableStateFlow<PushStatus>(PushStatus.Off)
    private val client: PushClient = mockk { every { status } returns this@NotificationSettingsViewModelTest.status }
    private val setup: SetupRepository = mockk {
        every { getServerUrl() } returns "https://gc.example.com"
        every { getPortalUrl() } returns "https://portal.example.com"
    }
    private var restricted = true
    private val platform = object : PushPlatform {
        override fun isBatteryRestricted() = restricted
        override fun watchNetwork(onChange: (String) -> Unit) = Closeable {}
    }

    // A real main thread: with Dispatchers.Unconfined as Main, coroutines resumed from the DataStore's IO
    // threads could end up queued in an event loop nobody ran, and uiState then stopped updating (rare
    // timeouts in CI).
    private val mainThread = Executors.newSingleThreadExecutor { Thread(it, "test-main") }.asCoroutineDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(mainThread)
        store = PushPrefsStore(
            PreferenceDataStoreFactory.create(
                scope = storeScope,
                produceFile = { File(dir, "s.preferences_pb") },
            ),
        )
    }

    private val viewModels = mutableListOf<androidx.lifecycle.ViewModel>()
    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @AfterEach
    fun tearDown() {
        // Nothing may resume on Dispatchers.Main after resetMain (it would fail a later test).
        runBlocking { viewModels.forEach { it.viewModelScope.coroutineContext[Job]!!.cancelAndJoin() } }
        // … and the store must have finished writing before JUnit deletes its directory (else: "Failed to delete temp directory").
        runBlocking { storeScope.coroutineContext[Job]!!.cancelAndJoin() }
        Dispatchers.resetMain()
        mainThread.close()
    }

    private fun vm() = NotificationSettingsViewModel(store, repository, controller, platform, portal, setup, client).also { viewModels += it }

    private fun <T> await(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    @Test
    fun `first switch-on proposes the mode instead of enabling right away`() {
        val vm = vm()
        vm.setEnabled(true)
        await { vm.uiState.first { it.modeDialogVisible } }
        assertFalse(await { store.current() }.enabled)
    }

    // Repeated: switch-on and confirm race on the store; the dialog must stay closed every time.
    @RepeatedTest(30)
    fun `confirming always enables push and asks for the notification permission`() {
        val vm = vm()
        vm.refreshSystemState(notificationsAllowed = false)
        vm.setEnabled(true)
        vm.confirmMode(PushMode.ALWAYS)
        assertEquals(SettingsEffect.RequestNotificationPermission, await { vm.effect.first() })
        val s = await { store.current() }
        assertTrue(s.enabled)
        assertTrue(s.modeChosen)
        assertEquals(PushMode.ALWAYS, s.mode)
        // uiState is combined on its own coroutines and may lag a moment behind: wait for "on with the dialog
        // closed" (a reopened dialog never gets there and times out) instead of reading the value right away.
        await { vm.uiState.first { it.enabled && !it.modeDialogVisible } }
        assertFalse(vm.uiState.value.modeDialogVisible)

        // Permission answered → the battery exemption follows (optimisation active).
        vm.onNotificationPermissionResult(true)
        assertEquals(SettingsEffect.RequestBatteryExemption, await { vm.effect.first() })
    }

    @Test
    fun `only with VPN needs no battery exemption`() {
        val vm = vm()
        vm.refreshSystemState(notificationsAllowed = true)
        vm.confirmMode(PushMode.VPN_ONLY)
        await { vm.uiState.first { it.enabled && it.mode == PushMode.VPN_ONLY } }
        vm.onNotificationPermissionResult(true)
        Thread.sleep(200)
        val next = runBlocking { kotlinx.coroutines.withTimeoutOrNull(300) { vm.effect.first() } }
        assertEquals(null, next)
    }

    @Test
    fun `once a mode was chosen the switch acts directly`() {
        await { store.setMode(PushMode.VPN_ONLY) }
        val vm = vm()
        vm.setEnabled(true)
        await { vm.uiState.first { it.enabled } }
        assertFalse(vm.uiState.value.modeDialogVisible)
        vm.setEnabled(false)
        await { vm.uiState.first { !it.enabled } }
    }

    @Test
    fun `topics come from hello and can be muted, admin notices cannot`() {
        await { store.saveTopics(listOf(PushTopic("devices", "Geräte"), PushTopic("admin_notice", "Admin"), PushTopic("plugin:skoda:charging", "Laden"))) }
        val vm = vm()
        await { vm.uiState.first { it.topics.size == 3 } }
        vm.setTopicEnabled("devices", false)
        vm.setTopicEnabled("admin_notice", false)
        val rows = await { vm.uiState.first { s -> s.topics.any { it.id == "devices" && it.muted } } }.topics
        assertTrue(rows.first { it.id == "admin_notice" }.locked)
        assertFalse(rows.first { it.id == "admin_notice" }.muted)
        assertEquals("Laden", rows.first { it.id == "plugin:skoda:charging" }.label)
        assertEquals(setOf("devices"), await { store.current() }.mutedTopics)
    }

    @Test
    fun `test message reports success and failure`() {
        coEvery { repository.requestTest() } returns Result.success(130L)
        val vm = vm()
        vm.requestTest()
        await { vm.uiState.first { it.testState == TestState.Sent } }
        coEvery { repository.requestTest() } returns Result.failure(IllegalStateException("x"))
        vm.requestTest()
        await { vm.uiState.first { it.testState == TestState.Failed } }
    }

    @Test
    fun `resume re-reads battery state and nudges the controller`() {
        val vm = vm()
        await { vm.uiState.first { it.batteryRestricted } }
        restricted = false
        vm.refreshSystemState(notificationsAllowed = true)
        await { vm.uiState.first { !it.batteryRestricted } }
        verify { controller.onForeground() }
    }

    @Test
    fun `status and host are shown`() {
        val vm = vm()
        status.value = PushStatus.Connected("direct", 1L)
        val s = await { vm.uiState.first { it.status is PushStatus.Connected } }
        assertEquals("gc.example.com", s.host)
        assertTrue(s.portalAvailable)
        vm.retry()
        verify { controller.retry() }
    }

    // --- Quiet hours (read only) and the portal deep link ---

    @Test
    fun `quiet hours map to unknown, none and a window`() {
        val berlin = QuietHours("22:00", "07:00", "Europe/Berlin", true)
        assertEquals(QuietDisplay.Unknown, QuietDisplay.from(QuietInfo.UNKNOWN, "Europe/Berlin"))
        assertEquals(QuietDisplay.None, QuietDisplay.from(QuietInfo.NONE, "Europe/Berlin"))
        // Zone only shown when it differs from the device's.
        assertEquals(
            QuietDisplay.Window("22:00", "07:00", null, true),
            QuietDisplay.from(QuietInfo(true, berlin), "Europe/Berlin"),
        )
        assertEquals(
            QuietDisplay.Window("22:00", "07:00", "Europe/Berlin", true),
            QuietDisplay.from(QuietInfo(true, berlin), "America/New_York"),
        )
        assertEquals(
            QuietDisplay.Window("23:00", "06:30", null, false),
            QuietDisplay.from(QuietInfo(true, QuietHours("23:00", "06:30", null, false)), "Europe/Berlin"),
        )
    }

    @Test
    fun `the screen reads the quiet hours from the server and shows what the store holds`() {
        val vm = vm()
        await { vm.uiState.first { it.quiet == QuietDisplay.Unknown } }
        io.mockk.coVerify(timeout = 10_000) { repository.refreshQuiet() }
        await { store.saveQuiet(QuietInfo(true, QuietHours("22:00", "07:00", null, false))) }
        val s = await { vm.uiState.first { it.quiet is QuietDisplay.Window } }
        assertEquals(QuietDisplay.Window("22:00", "07:00", null, false), s.quiet)
        await { store.saveQuiet(QuietInfo.NONE) }
        await { vm.uiState.first { it.quiet == QuietDisplay.None } }
    }

    @Test
    fun `change in the portal opens Meine Benachrichtigungen with auto-login`() {
        coEvery { portal.resolve(any()) } returns "https://portal.example.com/auto?t=x&next=%2Fportal%23benachrichtigungen"
        val vm = vm()
        vm.openQuietHoursInPortal()
        assertEquals(
            SettingsEffect.OpenUrl("https://portal.example.com/auto?t=x&next=%2Fportal%23benachrichtigungen"),
            await { vm.effect.first() },
        )
        io.mockk.coVerify(timeout = 10_000) { portal.resolve("/portal#benachrichtigungen") }
    }

    @Test
    fun `Auch per E-Mail - a box under the plugin topics that have the channel, saved per person`() {
        coEvery { repository.setEmailTopic(any(), any()) } returns true
        val vm = vm()
        await { store.saveTopics(listOf(PushTopic("devices", "Geräte"), PushTopic("plugin:gatecontrol-mail:resource_request", "Buchungsanfrage"), PushTopic("plugin:gatecontrol-mail:mail", "Neue Mail"))) }
        // older server: no box anywhere
        var s = await { vm.uiState.first { it.topics.size == 3 } }
        assertTrue(s.topics.all { it.email == null })

        email.value = com.gatecontrol.android.notify.model.EmailChannel(true, mapOf("plugin:gatecontrol-mail:resource_request" to true, "plugin:gatecontrol-mail:mail" to false), "anna@example.com", true)
        s = await { vm.uiState.first { st -> st.topics.any { it.email != null } } }
        assertEquals(listOf(null, true, false), s.topics.map { it.email })
        assertEquals("anna@example.com", s.email.to)
        assertTrue(s.email.usable)

        vm.setTopicEmail("plugin:gatecontrol-mail:mail", true)
        io.mockk.coVerify(timeout = 10_000) { repository.setEmailTopic("plugin:gatecontrol-mail:mail", true) }
        s = await { vm.uiState.first { it.email.saving == null } }
        assertFalse(s.email.failed)

        // not saved: the box stays and the screen says so
        coEvery { repository.setEmailTopic(any(), any()) } returns false
        vm.setTopicEmail("plugin:gatecontrol-mail:mail", true)
        await { vm.uiState.first { it.email.failed && it.email.saving == null } }

        // no mail server: the box is there but cannot be changed
        email.value = com.gatecontrol.android.notify.model.EmailChannel(true, mapOf("plugin:gatecontrol-mail:mail" to false), null, false)
        s = await { vm.uiState.first { !it.email.ready } }
        assertFalse(s.email.usable)
    }

    @Test
    fun `the section Alarm appears with the topic alarm, its switch is on by default and stored`() {
        val vm = vm()
        assertFalse(await { vm.uiState.first() }.alarmAvailable)
        await { store.saveTopics(listOf(PushTopic("devices", "Geräte"), PushTopic(PushTopic.ALARM, "Hausalarm"))) }
        val ui = await { vm.uiState.first { it.alarmAvailable } }
        assertTrue(ui.alarmBypass)
        vm.setAlarmBypass(false)
        await { vm.uiState.first { !it.alarmBypass } }
        assertFalse(await { store.current() }.alarmBypass)
        // the topic itself has a normal switch (not locked)
        assertFalse(ui.topics.first { it.id == PushTopic.ALARM }.locked)
    }

    @Test
    fun `missing access to Do Not Disturb is shown after resume`() {
        val vm = vm()
        vm.refreshSystemState(notificationsAllowed = true, alarmDndAllowed = false)
        await { vm.uiState.first { !it.alarmDndAllowed } }
        vm.refreshSystemState(notificationsAllowed = true, alarmDndAllowed = true)
        await { vm.uiState.first { it.alarmDndAllowed } }
    }
}
