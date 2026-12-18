package com.gatecontrol.android.push

import com.gatecontrol.android.familie.PluginAvailability
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A mail push tapped on a cold start (no cached plugin list): it waits for the list instead of opening the message. */
@OptIn(ExperimentalCoroutinesApi::class)
class PushPluginGateTest {

    private val mailPush = PushNavTarget.Mail("message:42", 7)
    private val mail = PluginAvailability(mail = true)

    @Test
    fun `ready once the plugin is known or the list was asked`() {
        assertFalse(PushPluginGate.ready(mailPush, PluginAvailability.NONE, settled = false))
        assertTrue(PushPluginGate.ready(mailPush, mail, settled = false))
        assertTrue(PushPluginGate.ready(mailPush, PluginAvailability.NONE, settled = true))
        // screens of the app itself never wait
        assertTrue(PushPluginGate.ready(PushNavTarget.Detail(7), PluginAvailability.NONE, settled = false))
        assertFalse(PushPluginGate.ready(PushNavTarget.Drive("file:3", 7), mail, settled = false))
    }

    @Test
    fun `the push opens with the plugins as soon as the list has loaded`() = runTest {
        val state = MutableStateFlow(PluginAvailability.NONE to false)
        val opened = async { PushPluginGate.await(mailPush, state) }
        advanceTimeBy(3_000)
        runCurrent()
        assertFalse(opened.isCompleted)
        state.value = mail to true
        runCurrent()
        assertTrue(opened.isCompleted)
        assertTrue(opened.await().mail)
    }

    @Test
    fun `a cached list opens at once`() = runTest {
        assertEquals(mail, PushPluginGate.await(mailPush, MutableStateFlow(mail to false)))
    }

    @Test
    fun `no answer in time - the last known plugins, the push falls back as before`() = runTest {
        val state = MutableStateFlow(PluginAvailability.NONE to false)
        val opened = async { PushPluginGate.await(mailPush, state) }
        advanceTimeBy(PushPluginGate.WAIT_MS + 1)
        runCurrent()
        assertTrue(opened.isCompleted)
        assertFalse(opened.await().mail)
    }

    @Test
    fun `the list without the plugin - no more waiting`() = runTest {
        assertFalse(PushPluginGate.await(mailPush, MutableStateFlow(PluginAvailability.NONE to true)).mail)
    }
}
