package com.gatecontrol.android.ui.quickactions

import androidx.lifecycle.ViewModelStore
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.QuickActionRunResponse
import com.gatecontrol.android.quickactions.QuickActionItem
import com.gatecontrol.android.quickactions.QuickActionRepository
import com.gatecontrol.android.quickactions.QuickActionResult
import com.gatecontrol.android.quickactions.QuickActionSurfacesHook
import com.gatecontrol.android.familie.rules.RuleOpenStore
import com.gatecontrol.android.familie.FamilieRepository
import io.mockk.coEvery
import io.mockk.coVerify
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
import retrofit2.Response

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

    @Test
    fun `signed in as somebody else during the pause - it does not go to the other server`() {
        for (other in listOf(false, true)) {
            app.first()
            val api = mockk<ApiClient> { coEvery { runQuickAction(any(), any(), any(), any()) } returns Response.success(QuickActionRunResponse(ok = true)) }
            val provider = mockk<ApiClientProvider> { every { getClient(any()) } returns api }
            val settings = mockk<SettingsRepository>(relaxed = true) {
                every { getQuickActionPins() } returns MutableStateFlow<String?>(null)
                every { getStartWidgets() } returns MutableStateFlow<String?>(null)
                every { getLocale() } returns MutableStateFlow("de")
            }
            val vm = QuickActionsViewModel(QuickActionRepository(app.setup, provider, settings, QuickActionSurfacesHook.NONE), mockk(relaxed = true), reminders, familie)
            store.put("vm", vm)
            vm.control(item, "soll", 21)
            if (other) app.other()
            pause()
            coVerify(exactly = if (other) 0 else 1) { api.runQuickAction(any(), any(), any(), any()) }
            store.clear()
        }
    }
}
