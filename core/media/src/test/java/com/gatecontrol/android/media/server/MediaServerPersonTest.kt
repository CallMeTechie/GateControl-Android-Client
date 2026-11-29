package com.gatecontrol.android.media.server

import com.gatecontrol.android.media.MediaHub
import com.gatecontrol.android.media.MediaRoute
import com.gatecontrol.android.media.MediaSecrets
import com.gatecontrol.android.media.MediaSource
import com.gatecontrol.android.media.MediaSourceKind
import com.gatecontrol.android.media.MediaSourceStore
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A person signed in on a household TV (plugin Medien 1.8.0): `personal` / `personProblem` of the list, kept with the
 * source, the person's access dropped and the list asked anew when the person changes.
 */
class MediaServerPersonTest {

    private class MapSecrets : MediaSecrets {
        val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private class FakeApi : MediaServerApi {
        var list: MediaServerResult<MediaServerList> = MediaServerResult.Refused(MediaServerError(0, MediaServerError.OFFLINE))
        var calls = 0
        override suspend fun sources(since: String?): MediaServerResult<MediaServerList> {
            calls++
            return list
        }
        override suspend fun secret(sourceId: String): MediaServerResult<MediaShareSecret> = MediaServerResult.Refused(MediaServerError(0, "x"))
        override suspend fun pair(sourceId: String, code: String) = MediaServerResult.Ok(Unit)
        override suspend fun paired(sourceId: String, jellyfinDeviceId: String) = MediaServerResult.Ok(Unit)
        override suspend fun deleteDevice(sourceId: String?) = MediaServerResult.Ok(Unit)
        override suspend fun checked(sourceId: String, ok: Boolean, problem: String?) = MediaServerResult.Ok(Unit)
        override suspend fun report(sourceId: String, way: String, ok: Boolean, problem: String?) = MediaServerResult.Ok(Unit)
        override suspend fun tab(): Boolean? = true
    }

    private val house = MediaServerSource(
        id = "jf-1", kind = MediaServerSource.Kind.JELLYFIN, name = "DS918+", serverId = "4f1ca9", homeAddress = "http://192.168.1.20:8096",
        userId = "u-gast", userName = "gast", deviceId = "gc-HaushaltHaushalt0001", deviceName = "GateControl · Wohnzimmer-TV", paired = true,
    )
    private val mine = house.copy(userId = "u-anna", userName = "anna", deviceId = "gc-PersonPersonPerson01", deviceName = "GateControl · Wohnzimmer-TV · Anna", paired = false, personal = true)

    private fun ok(vararg s: MediaServerSource, rev: String) = MediaServerResult.Ok(MediaServerList(rev = rev, at = null, sources = s.toList()))

    @Test
    fun `the list - personal and personProblem, an unknown problem ignored`() {
        val o = JsonParser.parseString(
            """{"ok":true,"v":1,"rev":"r1","sources":[
              {"id":"jf-1","kind":"jellyfin","name":"DS918+","address":"http://192.168.1.20:8096","user":{"id":"a","name":"anna"},
               "device":{"id":"gc-PersonPersonPerson01","name":"x"},"personal":true},
              {"id":"jf-2","kind":"jellyfin","name":"B","address":"http://192.168.1.30:8096","personProblem":"no_mapping"},
              {"id":"jf-3","kind":"jellyfin","name":"C","address":"http://192.168.1.31:8096","personProblem":"<script>"}]}""",
        ).asJsonObject
        val l = MediaServerJson.list(o)!!
        assertTrue(l.sources[0].personal)
        assertNull(l.sources[0].personProblem)
        assertFalse(l.sources[1].personal)
        assertEquals("no_mapping", l.sources[1].personProblem)
        assertNull(l.sources[2].personProblem)
    }

    @Test
    fun `the merge - the household's access is not the person's, the flags go along and are kept`() {
        val local = listOf(MediaSource("jf-1", MediaSourceKind.JELLYFIN, "DS918+", "http://192.168.1.20:8096", "u-gast", "gast", "tok-house",
            managed = true, remoteId = "jf-1", deviceId = house.deviceId, linkedUserId = "u-gast"))
        val m = MediaServerMerge.merge(local, MediaServerList(rev = "r2", at = null, sources = listOf(mine)))
        val s = m.list.single()
        assertNull(s.token, "another Jellyfin device: signed in anew")
        assertTrue(s.personal)
        assertEquals("u-anna", s.linkedUserId)
        assertTrue(m.signOut.isEmpty(), "the household's sign-in stays in Jellyfin")
        val back = MediaServerMerge.merge(listOf(s.copy(token = "tok-anna", userId = "u-anna")), MediaServerList(rev = "r3", at = null, sources = listOf(house.copy(personProblem = "no_mapping"))))
        assertNull(back.list.single().token, "back to the household: the person's access goes")
        assertFalse(back.list.single().personal)
        assertEquals("no_mapping", back.list.single().personProblem)
        // kept (encrypted) as it is
        val again = MediaSourceStore.decode(MediaSourceStore.encode(listOf(s, back.list.single().copy(id = "jf-2"))))
        assertTrue(again[0].personal)
        assertEquals("no_mapping", again[1].personProblem)
    }

    @Test
    fun `the person changes - their access goes at once, the list is asked anew and signed in again at once`() = runTest {
        val store = MediaSourceStore(MapSecrets())
        val api = FakeApi()
        val hub = mockk<MediaHub>(relaxed = true).also { h ->
            every { h.store } returns store
            every { h.route(any()) } returns MediaRoute.HOME
        }
        var token = "tok-anna"
        val pair = mockk<MediaAutoPair>(relaxed = true).also { p ->
            coEvery { p.pair(any()) } answers {
                val s = firstArg<MediaSource>()
                store.setAccess(s.id, token, s.linkedUserId ?: "?", s.linkedUserName)
                MediaPairEnd.Paired
            }
        }
        val servers = MediaServerSources(hub, api, { 1_000_000_000L }, pair, this, null)
        // signed in: the person's list, the person's sign-in
        api.list = ok(mine, rev = "r-anna")
        servers.viewerChanged()
        advanceUntilIdle()
        val s = store.sources.value.single()
        assertTrue(s.personal)
        assertEquals("tok-anna", s.token)
        // signed out: the access goes (nothing left on the TV), then the household's list and sign-in
        assertTrue(servers.dropPersonal())
        assertNull(store.sources.value.single().token)
        verify { hub.forget("jf-1") }
        assertFalse(servers.dropPersonal(), "nothing left")
        token = "tok-house"
        api.list = ok(house, rev = "r-house")
        val before = api.calls
        servers.viewerChanged()
        advanceUntilIdle()
        assertEquals(before + 1, api.calls, "asked at once, not held back by the minimum gap")
        val h = store.sources.value.single()
        assertFalse(h.personal)
        assertEquals("tok-house", h.token)
        assertEquals("u-gast", h.userId)
        coVerify(exactly = 2) { pair.pair(any()) }
    }
}
