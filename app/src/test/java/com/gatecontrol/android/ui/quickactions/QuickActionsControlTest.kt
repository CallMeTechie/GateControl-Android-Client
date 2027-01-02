package com.gatecontrol.android.ui.quickactions

import androidx.lifecycle.ViewModelStore
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.quickactions.QuickActionItem
import com.gatecontrol.android.quickactions.QuickActionRepository
import com.gatecontrol.android.quickactions.QuickActionResult
import com.gatecontrol.android.familie.rules.RuleOpenStore
import com.gatecontrol.android.familie.FamilieRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** A control of a widget: one request after a pause, the last value wins, also when the page closes during the pause. */
@OptIn(ExperimentalCoroutinesApi::class)
class QuickActionsControlTest {
    private val main = UnconfinedTestDispatcher()
    private val app = TestSignIn().apply { first() }
    private val begun = mutableListOf<Any>()
    private val arrived = mutableListOf<Any>()
    private var wait = CompletableDeferred(Unit)
    private val repo = mockk<QuickActionRepository>(relaxed = true).also { r ->
        every { r.signIn() } returns app.setup.signIn()
        every { r.actions } returns MutableStateFlow(emptyList())
        coEvery { r.control(any(), any(), any()) } coAnswers {
            begun += thirdArg<Any>()
            wait.await()
            arrived += thirdArg<Any>()
            QuickActionResult(true, null)
        }
    }
    private val item = mockk<QuickActionItem>(relaxed = true) { every { key } returns "p/heizung" }
    private val reminders = mockk<RuleOpenStore>(relaxed = true) {
        every { open } returns MutableStateFlow(emptyList())
        every { rules } returns MutableStateFlow(emptyList())
    }
    private val familie = mockk<FamilieRepository>(relaxed = true) { every { profile } returns MutableStateFlow(null) }
    private val store = ViewModelStore()
    private val vm by lazy { QuickActionsViewModel(repo, mockk(relaxed = true), reminders, familie).also { store.put("vm", it) } }

    private fun pause(ms: Long = 601) {
        main.scheduler.advanceTimeBy(ms)
        main.scheduler.runCurrent()
    }

    @BeforeEach fun setUp() = Dispatchers.setMain(main)
    @AfterEach fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the page closes during the pause - the last value still goes out`() {
        vm.control(item, "soll", 20)
        vm.control(item, "soll", 21)
        store.clear()
        pause()
        assertEquals(listOf<Any>(21), arrived)
    }

    @Test
    fun `changed on during a request - one after the other, the last one last`() {
        wait = CompletableDeferred()
        vm.control(item, "soll", 20)
        pause()
        vm.control(item, "soll", 21)
        pause()
        assertEquals(listOf<Any>(20), begun)
        wait.complete(Unit)
        pause()
        assertEquals(listOf<Any>(20, 21), arrived)
        store.clear()
    }
}
