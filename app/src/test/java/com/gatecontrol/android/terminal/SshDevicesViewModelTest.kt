package com.gatecontrol.android.terminal

import com.gatecontrol.android.familie.PluginAvailability
import com.gatecontrol.android.familie.PluginDirectory
import com.gatecontrol.android.remote.RemoteAccess
import com.gatecontrol.android.remote.RemoteApi
import com.gatecontrol.android.remote.RemoteResult
import com.gatecontrol.android.remote.TmuxKillAnswer
import com.google.gson.JsonPrimitive
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Ending tmux sessions and closing windows from the sheet (plugin 1.8): the new list from the answer, `tmux_gone` and
 * `tmux_changed` load again without an error, other errors are shown, nothing without `kill`, and „Fenster öffnen“
 * hands the window to the terminal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SshDevicesViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val api = mockk<RemoteApi>()
    private val sessions = mockk<TermSessions>(relaxed = true)
    private val plugins = mockk<PluginDirectory>()
    private var access: RemoteAccess? = RemoteAccess("https://eins.beispiel/", "eins")
    private val revision = MutableStateFlow(0L)
    private val files = mockk<com.gatecontrol.android.remotefiles.RemoteFiles>(relaxed = true)

    private val device = SshDevice(2, "appserver", null, true, "term", "gc-appserver", "off")
    private val win0 = TmuxWindow("@1", 0, "bash", true, "bash")
    private val win1 = TmuxWindow("@2", 1, "htop", false, "htop")
    private val main = TmuxSession("gc-appserver", 2, 0, 2_000L, true, "$1", listOf(win0, win1), created = JsonPrimitive(1763380000))
    private val build = TmuxSession("build", 1, 0, 1_000L, true, "$3", listOf(win0), created = JsonPrimitive(1763200000))
    private val list = TmuxList(listOf(main, build), "gc-appserver", "pinned", kill = true)
    private val after = list.copy(sessions = listOf(build))

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { sessions.ui } returns MutableStateFlow(null)
        every { api.access() } answers { access }
        every { api.still(any()) } answers { firstArg<RemoteAccess>() == access }
        every { api.accessRevision } returns revision
        every { sessions.start(any(), any(), any(), any()) } returns true
        every { plugins.state } returns MutableStateFlow(PluginAvailability())
        coEvery { api.tmuxSessions(2) } returns RemoteResult.Ok(list)
    }

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun model() = SshDevicesViewModel(api, sessions, plugins, files)

    private fun loaded(vm: SshDevicesViewModel) = (vm.sheet.value!!.tmux as TmuxState.Loaded).list

    @Test
    fun `ending a session shows the new list of the answer`() = runTest(dispatcher) {
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        coEvery { api.tmuxKill(2, main, null) } returns RemoteResult.Ok(TmuxKillAnswer(after))
        vm.kill(TmuxKill.Session(main))
        assertEquals(true, vm.sheet.value!!.killing)
        advanceUntilIdle()
        assertEquals(after, loaded(vm))
        assertFalse(vm.sheet.value!!.killing)
        assertNull(vm.sheet.value!!.killError)
        coVerify(exactly = 1) { api.tmuxSessions(2) }
    }

    @Test
    fun `signed out meanwhile the list stays as it is instead of loading for ever`() = runTest(dispatcher) {
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        access = null
        vm.refreshTmux()
        advanceUntilIdle()
        assertEquals(list, loaded(vm))
    }

    @Test
    fun `gone or changed meanwhile loads again without an error`() = runTest(dispatcher) {
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        coEvery { api.tmuxKill(2, main, win1) } returns RemoteResult.Failed("tmux_gone", 404)
        coEvery { api.tmuxSessions(2) } returns RemoteResult.Ok(after)
        vm.kill(TmuxKill.Window(main, win1))
        advanceUntilIdle()
        assertNull(vm.sheet.value!!.killError)
        assertEquals(after, loaded(vm))

        coEvery { api.tmuxKillDetached(2, any()) } returns RemoteResult.Failed("tmux_changed", 409)
        vm.kill(TmuxKill.Detached(listOf(build)))
        advanceUntilIdle()
        assertNull(vm.sheet.value!!.killError)
        coVerify(exactly = 3) { api.tmuxSessions(2) }
    }

    @Test
    fun `other errors are shown, the list stays`() = runTest(dispatcher) {
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        coEvery { api.tmuxKill(2, build, null) } returns RemoteResult.Failed("auth_failed", 502)
        vm.kill(TmuxKill.Session(build))
        advanceUntilIdle()
        assertEquals("auth_failed", vm.sheet.value!!.killError)
        assertEquals(list, loaded(vm))
    }

    @Test
    fun `without kill nothing is sent`() = runTest(dispatcher) {
        coEvery { api.tmuxSessions(2) } returns RemoteResult.Ok(list.copy(kill = false))
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        vm.kill(TmuxKill.Session(main))
        advanceUntilIdle()
        coVerify(exactly = 0) { api.tmuxKill(any(), any(), any()) }
    }

    @Test
    fun `open a window attaches the session and hands the window on`() = runTest(dispatcher) {
        val ticket = TermTicket("R".repeat(43), 0L, false, "gc-appserver", 2, "appserver")
        coEvery { api.termTicket(2, TmuxChoice.Attach("gc-appserver"), "off", false) } returns RemoteResult.Ok(ticket)
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        vm.connect(TmuxChoice.Attach("gc-appserver"), false, 1)
        advanceUntilIdle()
        verify { sessions.start(ticket, "appserver", any(), 1) }
        assertNull(vm.sheet.value)
    }

    @Test
    fun `a device that wants a yes before every session gets it once, files are asked for only where they are offered`() = runTest(dispatcher) {
        val asks = device.copy(confirm = true, files = com.gatecontrol.android.remotefiles.FilesOffer(control = true, sudo = false))
        coEvery { api.termTicket(2, null, "off", false, files = true, confirm = true) } returns RemoteResult.Failed("offline", 503)
        val vm = model()
        vm.select(asks)
        advanceUntilIdle()
        vm.connect(null, false)
        advanceUntilIdle()
        assertEquals(ConnectAsk(null, false, null), vm.sheet.value!!.confirm)
        vm.confirm(false)
        assertNull(vm.sheet.value!!.confirm)
        coVerify(exactly = 0) { api.termTicket(any(), any(), any(), any(), any(), any()) }
        vm.connect(null, false)
        vm.confirm(true)
        advanceUntilIdle()
        assertEquals("offline", vm.sheet.value!!.error)

        // an older server says it only when asked: then the question comes
        coEvery { api.termTicket(2, null, "off", false, files = false, confirm = false) } returns RemoteResult.Failed("confirm_required", 409)
        vm.select(device)
        advanceUntilIdle()
        vm.connect(null, false)
        advanceUntilIdle()
        assertNull(vm.sheet.value!!.error)
        assertEquals(ConnectAsk(null, false, null), vm.sheet.value!!.confirm)
    }

    @Test
    fun `signed in otherwise while the ticket was asked for - it is handed over with the sign-in of before`() = runTest(dispatcher) {
        val before = access!!
        val ticket = TermTicket("R".repeat(43), 1L, false, null, 2, "appserver")
        coEvery { api.termTicket(any(), any(), any(), any(), any(), any()) } coAnswers {
            access = RemoteAccess("https://zwei.beispiel/", "zwei")
            RemoteResult.Ok(ticket)
        }
        every { sessions.start(any(), any(), any(), any()) } answers { api.still(thirdArg()) }
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        var opened = 0
        val job = launch { vm.openTerminal.collect { opened++ } }
        vm.connect(null, false)
        advanceUntilIdle()
        io.mockk.verify(exactly = 1) { sessions.start(ticket, "appserver", before, null) }
        assertEquals(0, opened)
        job.cancel()
    }

    @Test
    fun `devices of the account before are not shown after the change`() = runTest(dispatcher) {
        every { plugins.state } returns MutableStateFlow(PluginAvailability(remote = true))
        coEvery { api.sshDevices() } coAnswers {
            if (access == RemoteAccess("https://eins.beispiel/", "eins")) {
                access = RemoteAccess("https://zwei.beispiel/", "zwei")
                RemoteResult.Ok(SshDevices(listOf(device), true))
            } else {
                RemoteResult.Ok(SshDevices(listOf(device.copy(id = 5, name = "neu")), true))
            }
        }
        val vm = model()
        advanceUntilIdle()
        assertEquals(emptyList<SshDevice>(), vm.devices.value)
        revision.value++
        advanceUntilIdle()
        assertEquals(listOf("neu"), vm.devices.value.map { it.name })
    }

    @Test
    fun `a late refusal of the server before does not lock the same number on the new one`() = runTest(dispatcher) {
        fun changed() {
            access = RemoteAccess("https://zwei.beispiel/", "zwei")
        }
        coEvery { api.termTicket(any(), any(), any(), any(), any(), any()) } coAnswers {
            changed()
            RemoteResult.Failed("host_key_mismatch", 409)
        }
        val vm = model()
        vm.select(device)
        advanceUntilIdle()
        vm.connect(null, false)
        advanceUntilIdle()
        assertEquals(emptySet<Long>(), vm.locked.value)

        // the same while the tmux sessions are asked for
        access = RemoteAccess("https://eins.beispiel/", "eins")
        coEvery { api.tmuxSessions(2) } coAnswers {
            changed()
            RemoteResult.Failed("host_key_mismatch", 409)
        }
        vm.select(device)
        advanceUntilIdle()
        assertEquals(emptySet<Long>(), vm.locked.value)

        // from the server of now it locks
        coEvery { api.tmuxSessions(2) } returns RemoteResult.Failed("host_key_mismatch", 409)
        vm.select(device)
        advanceUntilIdle()
        assertEquals(setOf(2L), vm.locked.value)
    }
}
