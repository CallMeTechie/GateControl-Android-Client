package com.gatecontrol.android.familie

import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.familie.places.GeofenceRegistrar
import com.gatecontrol.android.familie.places.RulePlaceWatcher
import com.gatecontrol.android.familie.places.RuleWatch
import com.gatecontrol.android.familie.presence.PresenceStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/** The server answers 404 to the event of a place: the list is fetched at once, but that never turns in circles. */
class RulePlaceGoneTest {
    private val api = mockk<FamilieApi>()
    private val registrar = mockk<GeofenceRegistrar>(relaxed = true)
    private val store = mockk<PresenceStore>(relaxed = true) { every { places } returns MutableStateFlow(true) }
    private val profile = FamilieProfile(FamilieMe(1, "Anna Probe", FamilieRole.PARENT, null, null), FamilieModules(presence = true), emptyList(), null)
    private val repository = mockk<FamilieRepository>(relaxed = true) { every { this@mockk.profile } returns MutableStateFlow(this@RulePlaceGoneTest.profile) }
    private var now = 0L
    private val watcher = RulePlaceWatcher(mockk(relaxed = true), api, repository, store, registrar, TestSignIn().apply { first() }.setup).apply { clock = { now } }

    @Test
    fun `fetched at once, once for a while, later again`() = runBlocking {
        // a server that lists the place and does not know it either: registering it reports it again
        coEvery { api.presenceWatch() } coAnswers { FamilieResult.Ok(RuleWatch(emptyList(), "v")) }
        coEvery { registrar.applyRules(any()) } coAnswers { watcher.placeGone() }
        withTimeout(10_000) { watcher.placeGone() }
        coVerify(exactly = 1) { api.presenceWatch() }
        coVerify(exactly = 1) { registrar.applyRules(emptyList()) }
        now += 9 * 60_000
        watcher.placeGone()
        coVerify(exactly = 1) { api.presenceWatch() }
        now += 2 * 60_000
        watcher.placeGone()
        coVerify(exactly = 2) { api.presenceWatch() }
    }
}
