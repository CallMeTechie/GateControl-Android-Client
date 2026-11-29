package com.gatecontrol.android.tv.media

import com.gatecontrol.android.media.MediaHub
import com.gatecontrol.android.media.MediaRowsCache
import com.gatecontrol.android.media.MediaSource
import com.gatecontrol.android.media.MediaSourceKind
import com.gatecontrol.android.media.MediaSourceStore
import com.gatecontrol.android.media.server.MediaServerSources
import com.gatecontrol.android.tv.R
import com.gatecontrol.android.tv.household.TvHousehold
import com.gatecontrol.android.tv.household.TvPerson
import com.gatecontrol.android.tv.household.TvSignedIn
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Medien follows the person signed in on a household TV (decision d): cleared at once, reloaded, a hint, a grace. */
@OptIn(ExperimentalCoroutinesApi::class)
class TvMediaPersonTest {

    private val anna = TvSignedIn(TvPerson(7, "Anna", "A", null), via = "phone", startedAt = 0, idleMs = 900_000, maxMs = 14_400_000)
    private val signedIn = MutableStateFlow<TvSignedIn?>(null)
    private val household = mockk<TvHousehold> { every { this@mockk.signedIn } returns this@TvMediaPersonTest.signedIn }
    private val list = MutableStateFlow<List<MediaSource>>(emptyList())
    private val store = mockk<MediaSourceStore>(relaxed = true) { every { sources } returns list }
    private val media = mockk<MediaHub>(relaxed = true) { every { this@mockk.store } returns this@TvMediaPersonTest.store }
    private val rowsCache = mockk<MediaRowsCache>(relaxed = true)
    private val servers = mockk<MediaServerSources>(relaxed = true)
    private val hints = ArrayList<Int>()

    private fun TestScope.make(): TvMediaPerson {
        val d = StandardTestDispatcher(testScheduler)
        return TvMediaPerson(household, servers, rowsCache, media, { hints += it }, CoroutineScope(d), graceMs = 2_000, main = d)
    }

    @Test
    fun `signed in - cleared at once, the person's list, ready`() = runTest {
        every { servers.dropPersonal() } returns false
        val p = make()
        runCurrent()
        signedIn.value = anna
        runCurrent()
        assertEquals(1, p.switch.value.cleared)
        verify(atLeast = 1) { rowsCache.clear() }
        advanceUntilIdle()
        coVerify(exactly = 1) { servers.viewerChanged() }
        assertEquals(TvMediaSwitch(cleared = 1, ready = 1), p.switch.value)
        assertEquals(emptyList<Int>(), hints, "the person's own Jellyfin user: no hint")
    }

    @Test
    fun `signed in without a Jellyfin user - the household's stays, a short hint`() = runTest {
        every { servers.dropPersonal() } returns false
        coEvery { servers.viewerChanged() } answers {
            list.value = listOf(MediaSource("jf-1", MediaSourceKind.JELLYFIN, "DS918+", "http://192.168.1.20:8096", managed = true, remoteId = "jf-1", personProblem = "no_mapping"))
        }
        make()
        runCurrent()
        signedIn.value = anna
        advanceUntilIdle()
        assertEquals(listOf(R.string.tv_media_person_no_mapping), hints)
        assertEquals(R.string.tv_media_person_no_access, TvMediaPersonHint.of("no_access"))
        assertNull(TvMediaPersonHint.of(null))
    }

    @Test
    fun `signed out - the page forgets at once, the person's access goes only after the player's grace`() = runTest {
        every { servers.dropPersonal() } returns false
        signedIn.value = anna
        val p = make()
        runCurrent()
        signedIn.value = null
        runCurrent()
        assertEquals(TvMediaSwitch(cleared = 1, ready = 0), p.switch.value)
        advanceTimeBy(1_500)
        coVerify(exactly = 0) { servers.viewerChanged() }
        advanceUntilIdle()
        coVerify(exactly = 1) { servers.viewerChanged() }
        assertEquals(TvMediaSwitch(cleared = 1, ready = 1), p.switch.value)
    }

    @Test
    fun `signed in again during the grace - only the newest switch counts`() = runTest {
        every { servers.dropPersonal() } returns false
        signedIn.value = anna
        val p = make()
        runCurrent()
        signedIn.value = null
        runCurrent()
        signedIn.value = anna.copy(person = TvPerson(8, "Ben", "B", null))
        advanceUntilIdle()
        coVerify(exactly = 1) { servers.viewerChanged() }
        assertEquals(TvMediaSwitch(cleared = 2, ready = 2), p.switch.value)
    }

    @Test
    fun `the start of the app without a session - a person's access left from before goes`() = runTest {
        every { servers.dropPersonal() } returns true
        make()
        verify { rowsCache.clear() }
        verify { servers.refreshLater() }
    }
}
