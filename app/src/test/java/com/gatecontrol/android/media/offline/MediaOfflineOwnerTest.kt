package com.gatecontrol.android.media.offline

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.account.TestSignIn
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.familie.emergency.CacheCipher
import com.gatecontrol.android.media.MediaDetail
import com.gatecontrol.android.media.MediaHub
import com.gatecontrol.android.media.MediaResult
import com.gatecontrol.android.media.MediaSource
import com.gatecontrol.android.media.MediaSourceKind
import com.gatecontrol.android.media.MediaSourceStore
import com.gatecontrol.android.media.MediaTitle
import com.gatecontrol.android.media.jellyfin.JellyfinLibrary
import com.gatecontrol.android.profile.ProfileJson
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Downloads of Medien when the app is signed in anew at the same server: the source keeps its id, the person may be another. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaOfflineOwnerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app = TestSignIn()
    private val profile = MutableStateFlow<String?>(null)
    private val settings = mockk<SettingsRepository>(relaxed = true) { every { getProfileCache() } returns profile }
    private val title = MediaTitle("m1", "jf", MediaTitle.Kind.MOVIE, "Probefilm", runtimeMs = 6_000_000)
    private var source: MediaSource? = MediaSource(id = "jf", kind = MediaSourceKind.JELLYFIN, name = "Jellyfin", address = "http://nas.example", token = "a", managed = true)
    private val library = mockk<JellyfinLibrary>(relaxed = true) {
        coEvery { detail(any()) } returns MediaResult.Ok(MediaDetail(title, emptyList()))
        coEvery { saveUserData(any(), any(), any(), any()) } returns MediaResult.Ok(Unit)
    }
    private val listed = MutableStateFlow<List<MediaSource>>(emptyList())
    private val sources = mockk<MediaSourceStore>(relaxed = true) {
        every { source("jf") } answers { this@MediaOfflineOwnerTest.source }
        every { sources } returns listed
        every { gone } returns MutableStateFlow(emptySet())
    }
    private val hub = mockk<MediaHub>(relaxed = true) {
        every { store } returns sources
        every { library(any()) } returns this@MediaOfflineOwnerTest.library
    }

    private class Plain : CacheCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(blob: ByteArray) = blob
    }

    private fun start() = MediaOffline(context, hub, mockk(relaxed = true), app.setup, settings, { mockk(relaxed = true) }, { Plain() })

    /** The server's answer who is signed in. */
    private fun says(id: Int, name: String = "Anna Probe", installation: String? = null) {
        val p = ProfileJson.parse(JsonParser.parseString("""{"ok":true,"user":{"id":$id,"name":"$name","initials":"AP","color":"green","colorHex":"#22C55E","avatarUrl":null},"palette":[]}""").asJsonObject)!!
        profile.value = ProfileJson.encode(p.copy(installation = installation), app.setup.signIn().owner)
    }

    /** A ready download, watched without a connection. */
    private suspend fun watched(o: MediaOffline): String {
        o.enqueue(listOf(title), OfflineQuality.ORIGINAL)
        val id = o.items.value.single().id
        o.store.update(id) { it.copy(state = OfflineState.READY) }
        o.store.writeSmall(id, MediaOfflineStore.POSTER, byteArrayOf(1))
        o.record(id, 1_000_000, 6_000_000, stopped = false)
        assertEquals("named before a change", 1, o.unsent())
        // the person is noted beside the downloads (the profile is read in the background)
        if (profile.value != null) until { context.getSharedPreferences("media_offline_people", Context.MODE_PRIVATE).contains(app.setup.signIn().owner) }
        return id
    }

    private suspend fun until(what: suspend () -> Boolean) = withTimeout(5_000) { while (!what()) delay(20) }
    private fun told(times: Int) = coVerify(exactly = times) { library.saveUserData(any(), any(), any(), any()) }

    @Before
    fun signedIn() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        app.first()
        says(7)
    }

    @Test
    fun `another person - the downloads go, what was watched is never told`() = runBlocking {
        val o = start()
        val id = watched(o)
        app.other()
        o.dropFormer(app.setup.signIn().owner)
        assertNotNull("not certain yet", o.items.value.singleOrNull())
        assertTrue(o.sync())
        assertEquals(0, o.unsent())
        says(8, "Ben Muster")
        until { o.items.value.isEmpty() }
        // its files too, right after the list
        until { !o.store.folder(id).exists() }
        assertTrue(o.sync())
        told(0)
    }

    @Test
    fun `the same person again under a new sign-in - everything stays and is told`() = runBlocking {
        val o = start()
        val id = watched(o)
        app.other()
        o.dropFormer(app.setup.signIn().owner)
        o.sync()
        told(0)
        says(7)
        until { o.unsent() == 1 }
        assertNotNull(o.store.get(id))
        o.sync()
        told(1)
    }

    @Test
    fun `a new token of the same person, a refused one and a sign-in that cannot be read delete nothing`() = runBlocking {
        val o = start()
        val id = watched(o)
        app.samePerson()
        o.dropFormer(app.setup.signIn().owner)
        assertEquals(1, o.unsent())
        app.setup.expire()
        profile.value = null
        o.dropFormer(app.setup.signIn().owner)
        assertNotNull(o.store.get(id))
        app.samePerson()
        app.readable = false
        o.dropFormer("whoever")
        profile.value = "{}"
        delay(200)
        assertNotNull(o.store.get(id))
        app.readable = true
        assertEquals(1, o.unsent())
    }

    @Test
    fun `after a restart in between the person is still known`() = runBlocking {
        val id = watched(start())
        app.other()
        profile.value = null
        val o = start()
        delay(200)
        assertNotNull(o.store.get(id))
        says(8, "Ben Muster")
        until { o.items.value.isEmpty() }
    }

    @Test
    fun `a server that never said who it was - nothing is deleted, nothing told`() = runBlocking {
        profile.value = null
        val o = start()
        watched(o)
        app.other()
        o.dropFormer(app.setup.signIn().owner)
        says(8, "Ben Muster")
        delay(300)
        assertEquals(1, o.items.value.size)
        o.sync()
        told(0)
    }

    @Test
    fun `an own access on this phone is nobody's at the server - its downloads stay`() = runBlocking {
        source = source!!.copy(managed = false)
        val o = start()
        o.enqueue(listOf(title), OfflineQuality.ORIGINAL)
        delay(200)
        assertEquals("nothing would go", 0, o.unsent())
        app.other()
        says(8, "Ben Muster")
        until { o.items.value.single().owner == app.setup.signIn().owner }
    }

    @Test
    fun `while Jellyfin waits for its new access the progress waits too`() = runBlocking {
        val o = start()
        val id = watched(o)
        val before = source
        source = source!!.copy(token = null)
        assertTrue(o.sync())
        assertTrue(o.store.get(id)!!.dirty)
        source = before
        o.sync()
        told(1)
    }

    @Test
    fun `signed in anew while Jellyfin answers - not told`() = runBlocking {
        val o = start()
        watched(o)
        coEvery { library.detail(any()) } coAnswers { app.other(); MediaResult.Ok(MediaDetail(title, emptyList())) }
        o.sync()
        told(0)
    }

    @Test
    fun `once Jellyfin takes the device again, what waited is scheduled`() = runBlocking {
        val o = start()
        watched(o)
        val work = androidx.work.WorkManager.getInstance(context)
        fun waiting() = work.getWorkInfosForUniqueWork("media-offline-sync").get().map { it.id }
        val before = waiting()
        listed.value = listOf(source!!)
        until { waiting() != before }
    }

    @Test
    fun `a server set up anew gave the number to somebody else - nothing is told, and nothing deleted either`() = runBlocking {
        val o = start()
        val id = watched(o)
        app.other()
        says(7, "Ben Muster")
        delay(300)
        assertNotNull(o.store.get(id))
        assertEquals("not theirs", 0, o.unsent())
        o.sync()
        told(0)
        // the same name after all, only written otherwise
        says(7, "anna probe ")
        until { o.unsent() == 1 }
    }

    @Test
    fun `the new person loads the same title before it is certain - theirs stays, without where the other one was`() = runBlocking {
        val o = start()
        val id = watched(o)
        app.other()
        o.dropFormer(app.setup.signIn().owner)
        o.enqueue(listOf(title), OfflineQuality.ORIGINAL)
        says(8, "Ben Muster")
        delay(300)
        val item = o.store.get(id)
        assertNotNull(item)
        assertEquals(0L, item!!.positionMs)
        assertEquals(false, item.dirty)
        assertEquals(1, o.unsent())
        o.sync()
        told(0)
    }

    @Test
    fun `another number with the same name is not certain - nothing deleted, nothing told`() = runBlocking {
        val x = "a".repeat(64)
        says(7, installation = x)
        val o = start()
        val id = watched(o)
        app.other()
        says(8, installation = x)
        delay(300)
        assertNotNull(o.store.get(id))
        o.sync()
        told(0)
        says(8, "Ben Muster", x)
        until { o.items.value.isEmpty() }
    }

    @Test
    fun `not certain, but the person let go of them - the downloads of that sign-in go, no others`() = runBlocking {
        val o = start()
        val id = watched(o)
        val former = app.setup.signIn().owner
        o.letGo(former)
        assertNotNull("still signed in there", o.store.get(id))
        app.other()
        o.letGo("somebody")
        assertNotNull(o.store.get(id))
        o.letGo(former)
        assertEquals(0, o.items.value.size)
    }

    @Test
    fun `downloads of an older version while nobody was signed in do not become the next person's`() = runBlocking {
        val o = start()
        val id = watched(o)
        app.setup.clear()
        profile.value = null
        delay(200)
        o.store.update(id) { it.copy(owner = null) }
        o.dropFormer("")
        app.other()
        says(8, "Ben Muster")
        delay(300)
        o.sync()
        told(0)
        assertEquals("not theirs", 0, o.unsent())
        assertNotNull("and nothing is deleted unasked", o.store.get(id))
    }
}
