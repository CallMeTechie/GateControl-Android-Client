package com.gatecontrol.android.account

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.chat.ChatApi
import com.gatecontrol.android.chat.ChatJson
import com.gatecontrol.android.chat.ChatPlaceMessages
import com.gatecontrol.android.chat.ChatPlaceMessagesRepository
import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.chat.ChatResult
import com.gatecontrol.android.chat.PreparedImage
import com.gatecontrol.android.common.LoginOwner
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.familie.FamilieApi
import com.gatecontrol.android.familie.FamilieMe
import com.gatecontrol.android.familie.FamilieModules
import com.gatecontrol.android.familie.FamilieProfile
import com.gatecontrol.android.familie.FamilieRepository
import com.gatecontrol.android.familie.FamilieResult
import com.gatecontrol.android.familie.FamilieRole
import com.gatecontrol.android.familie.FamilieStorage
import com.gatecontrol.android.familie.PluginAvailability
import com.gatecontrol.android.familie.PluginDirectory
import com.gatecontrol.android.familie.emergency.EmergencyCard
import com.gatecontrol.android.familie.emergency.EmergencyRepository
import com.gatecontrol.android.familie.shopping.ShoppingRepository
import com.gatecontrol.android.logbook.LogbookApi
import com.gatecontrol.android.logbook.LogbookMonth
import com.gatecontrol.android.logbook.LogbookRepository
import com.gatecontrol.android.logbook.LogbookResult
import com.gatecontrol.android.logbook.LogbookSummary
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.ClientPlugin
import com.gatecontrol.android.network.ClientPluginsResponse
import com.gatecontrol.android.notizen.NResult
import com.gatecontrol.android.notizen.NotizenApi
import com.gatecontrol.android.notizen.NotizenCache
import com.gatecontrol.android.notizen.NotizenRepository
import com.gatecontrol.android.places.PlaceDraft
import com.gatecontrol.android.places.PlacesRepository
import com.gatecontrol.android.profile.ProfileRepository
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import java.io.File

/**
 * The app is signed in anew while an answer is on its way: what comes back belongs to the former sign-in and ends up
 * neither on the screen nor on the phone. The requests here are fakes that change the sign-in and then answer, so the
 * repositories' own guard is what is tested (the network's: AuthInterceptor, SignInRequestTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SignInChangeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { putString(any(), any()) } answers { stored[firstArg()] = secondArg<String>() }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val setup = SetupRepository(secure)
    private val client = mockk<ApiClient>()
    private val provider = mockk<ApiClientProvider> {
        every { getClient(any()) } returns client
        every { mediaClient(any()) } returns client
    }
    private val cache = MutableStateFlow<String?>(null)
    private val settings = mockk<SettingsRepository>(relaxed = true) {
        every { getLocale() } returns flowOf("de")
        every { getProfileCache() } returns cache
        coEvery { setProfileCache(any()) } coAnswers { cache.value = firstArg() }
    }

    private val first = "https://one.example"
    private val second = "https://two.example"
    private val ownerOfFirst = LoginOwner.key(first, "token-1")

    private fun signInFirst() = setup.save(first, "token-1", 1)
    private fun signInSecond() = setup.save(second, "token-2", 2)

    /** The request goes out, the app is signed in anew, then the answer comes. */
    private fun <T> late(answer: T): T {
        signInSecond()
        return answer
    }

    private fun json(s: String): JsonObject = JsonParser.parseString(s).asJsonObject

    /** Nothing that names [words] in the app's files and settings. */
    private fun assertNowhere(vararg words: String) {
        Thread.sleep(150)
        val files = context.filesDir.parentFile!!.walkTopDown().filter { it.isFile }.associate { it.path to it.readText(Charsets.ISO_8859_1) } +
            stored.mapKeys { "secure:" + it.key }.mapValues { it.value.toString() } + ("profile" to cache.value.orEmpty())
        for (w in words) assertEquals("„$w“ stays", emptyList<String>(), files.filterValues { w in it }.keys.toList())
    }

    @Before
    fun signedIn() = signInFirst()

    // ─── Familie ────────────────────────────────────────────────────

    private val familieApi = mockk<FamilieApi>()
    private val storage = FamilieStorage(context, setup)

    @Test
    fun `the emergency card of the former sign-in is neither shown nor stored`() = runBlocking {
        val card = EmergencyCard(emptyList(), emptyList(), null)
        val copy = mockk<com.gatecontrol.android.familie.emergency.EmergencyCacheStore>(relaxed = true) { every { read() } returns null }
        coEvery { familieApi.emergency() } coAnswers { late(FamilieResult.Ok(FamilieApi.EmergencyFetch(card, json("""{"members":[]}""")))) }
        val repo = EmergencyRepository(familieApi, copy, storage)
        val r = repo.refresh()
        io.mockk.verify(exactly = 0) { copy.write(any(), any(), any()) }
        assertNull(repo.state.value.card)
        assertFalse(r is FamilieResult.Ok)
    }

    @Test
    fun `a refusal to the former sign-in does not delete the card of the present one`() = runBlocking {
        val copy = mockk<com.gatecontrol.android.familie.emergency.EmergencyCacheStore>(relaxed = true) { every { read() } returns null }
        coEvery { familieApi.emergency() } coAnswers { late(FamilieResult.Failed("not_member", 403)) }
        EmergencyRepository(familieApi, copy, storage).refresh()
        io.mockk.verify(exactly = 0) { copy.clear() }
    }

    private val anna = FamilieProfile(FamilieMe(1, "Anna Probe", FamilieRole.PARENT, null, null), FamilieModules(emergency = true), emptyList(), null)

    private fun familie() = FamilieRepository(familieApi, storage, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

    @Test
    fun `the family profile of the former sign-in is neither shown nor stored`() = runBlocking {
        coEvery { familieApi.me() } coAnswers { late(FamilieResult.Ok(anna)) }
        val repo = familie()
        repo.refreshProfile()
        assertNull(repo.profile.value)
        assertNowhere("Anna Probe")
    }

    @Test
    fun `a family profile shown before is gone with the change`() = runBlocking {
        coEvery { familieApi.me() } returns FamilieResult.Ok(anna)
        val repo = familie()
        repo.refreshProfile()
        assertEquals("Anna Probe", repo.profile.value?.me?.name)
        signInSecond()
        assertNull(repo.cachedProfile())
        assertNowhere("Anna Probe")
    }

    // ─── profile, places ────────────────────────────────────────────

    private val profile = """{"ok":true,"user":{"id":7,"name":"Anna Probe","initials":"AP","color":"green","colorHex":"#22C55E","avatarUrl":null},
        "palette":[{"key":"green","hex":"#22C55E"}]}"""

    @Test
    fun `the profile of the former sign-in is neither shown nor stored`() = runBlocking {
        coEvery { client.getMyProfile() } coAnswers { late(Response.success(json(profile))) }
        val repo = ProfileRepository(setup, settings, provider, mockk(relaxed = true), secure)
        repo.refresh()
        assertNowhere("Anna Probe")
        assertNull(repo.state.value.profile)
    }

    private val places = """{"ok":true,"family":false,"search":"osm","places":[
        {"id":12,"name":"Probeweg 1","icon":"work","lat":50.110922,"lon":8.682127,"radiusM":200,"visibility":"self"}]}"""

    @Test
    fun `the places of the former sign-in are neither shown nor stored`() = runBlocking {
        coEvery { client.getMyPlaces() } coAnswers { late(Response.success(json(places))) }
        val repo = PlacesRepository(setup, provider, secure)
        repo.refresh()
        assertTrue(repo.state.value.places.isEmpty())
        assertNowhere("Probeweg 1")
    }

    @Test
    fun `a place changed for the former sign-in does not come into the present list`() = runBlocking {
        coEvery { client.getMyPlaces() } returns Response.success(json(places))
        coEvery { client.addMyPlace(any()) } coAnswers {
            late(Response.success(json("""{"ok":true,"place":{"id":13,"name":"Probeweg 2","icon":"home","lat":50.05,"lon":8.6,"radiusM":150,"visibility":"self"}}""")))
        }
        val repo = PlacesRepository(setup, provider, secure)
        repo.refresh()
        repo.create(PlaceDraft(name = "Probeweg 2", icon = "home", lat = 50.05, lon = 8.6))
        assertFalse(repo.state.value.places.any { it.name == "Probeweg 2" })
        assertNowhere("Probeweg 2")
        assertEquals(null, com.gatecontrol.android.places.MyPlaces.decodeCache(stored["profile_places_v1"] as? String, LoginOwner.key(second, "token-2")))
    }

    // ─── plugin list, logbook ───────────────────────────────────────

    @Test
    fun `the plugin list of the former sign-in is neither shown nor stored`() = runBlocking {
        coEvery { client.getClientPlugins(any()) } coAnswers {
            late(Response.success(ClientPluginsResponse(true, listOf(ClientPlugin(id = com.gatecontrol.android.vault.VAULT_PLUGIN)))))
        }
        val dir = PluginDirectory(context, setup, provider, settings)
        dir.refresh()
        assertEquals(PluginAvailability.NONE, dir.state.value)
        val again = PluginDirectory(context, setup, provider, settings)
        assertEquals(PluginAvailability.NONE, again.state.value)
    }

    private val month = LogbookMonth("2026-11", "2026-11", emptyList(), 5, true, LogbookSummary(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0), false, emptyList())

    @Test
    fun `trips of the former sign-in are not kept for the present one`() = runBlocking {
        val api = mockk<LogbookApi>()
        coEvery { api.month(any(), any()) } coAnswers { late(LogbookResult.Ok(month)) }
        val repo = LogbookRepository(setup, api)
        repo.load(5, "2026-11")
        assertTrue(repo.months.value.isEmpty())
        assertNull(repo.lastVehicleId)
    }

    // ─── chats ──────────────────────────────────────────────────────

    private val chatApi = mockk<ChatApi>(relaxed = true)

    private val conversation = ChatJson.conversation(json("""{"id":41,"kind":"direct","title":"Kim Probe","unread":0,"lastActivityAt":"2026-11-17T07:12:03.120Z"}"""))!!
    private val message = ChatJson.message(json("""{"id":900,"conversationId":41,"kind":"text","text":"Geheimer Probetext","mine":true,"createdAt":"2026-11-17T07:12:03.120Z"}"""))!!

    private fun chats(): ChatRepository {
        context.deleteDatabase("chats.db")
        val plugins = mockk<PluginDirectory> { every { state } returns MutableStateFlow(PluginAvailability.NONE) }
        val shortcuts = mockk<com.gatecontrol.android.chat.ChatShortcuts>(relaxed = true) { every { enabled } returns MutableStateFlow(false) }
        return ChatRepository(context, chatApi, mockk(relaxed = true), setup, plugins, mockk(relaxed = true), { mockk(relaxed = true) }, shortcuts)
    }

    @Test
    fun `a chat of the former sign-in is not stored`() = runBlocking {
        coEvery { chatApi.conversation(41) } coAnswers { late(ChatResult.Ok(conversation)) }
        val repo = chats()
        repo.refreshConversation(41)
        delay(300)
        assertNull(repo.cachedConversation(41))
    }

    @Test
    fun `a message waiting for a network is not sent under another sign-in`() = runBlocking {
        coEvery { chatApi.send(any(), any()) } returns ChatResult.Offline
        val repo = chats()
        repo.sendText(41, "Geheimer Probetext", null)
        withTimeout(5_000) { while (repo.outbox(41).first().firstOrNull()?.error == null) delay(20) }
        io.mockk.clearMocks(chatApi, answers = false)
        coEvery { chatApi.send(any(), any()) } returns ChatResult.Ok(message)
        signInSecond()
        repo.processOutbox(schedule = false)
        coVerify(exactly = 0) { chatApi.send(any(), any()) }
        assertTrue(repo.outbox(41).first().isEmpty())
    }

    @Test
    fun `a picture uploaded for the former sign-in is not sent under the present one`() = runBlocking {
        coEvery { chatApi.upload(any(), any()) } coAnswers { late(ChatResult.Ok("m1")) }
        coEvery { chatApi.send(any(), any()) } returns ChatResult.Ok(message)
        val repo = chats()
        val file = File(context.filesDir, "chat-outbox/c1.webp").apply { parentFile!!.mkdirs(); writeText("x") }
        repo.sendImage(41, PreparedImage(file, "image/webp", null, 1, 1), null, null, "c1")
        withTimeout(5_000) { while (setup.getApiToken() != "token-2") delay(20) }
        delay(400)
        coVerify(exactly = 0) { chatApi.send(any(), any()) }
        assertTrue(repo.outbox(41).first().isEmpty())
    }

    // ─── Ortsnachrichten ────────────────────────────────────────────

    private val placeMessages = """{"placeMessages":[{"id":7,"deviceId":"android-0011223344556677","trigger":"enter",
        "place":{"name":"Probeort","lat":51.2,"lon":7.1,"radiusM":150},"text":"Geheimer Probetext","conversationId":41,"way":"whatsapp",
        "repeat":"always","ask":true,"enabled":true,"createdAt":"2026-11-17T07:12:03.120Z","updatedAt":"2026-11-17T07:12:03.120Z",
        "target":{"title":"Kim Probe"}}],"limits":{},"serverTime":"2026-11-17T07:12:04.000Z"}"""

    @Test
    fun `place messages of the former sign-in are neither shown nor stored`() = runBlocking {
        val list = ChatPlaceMessages.list(json(placeMessages))!!
        assertEquals(1, list.items.size)
        coEvery { chatApi.placeMessages() } coAnswers { late(ChatResult.Ok(list)) }
        val repo = ChatPlaceMessagesRepository(context, chatApi, mockk(relaxed = true), setup)
        repo.refresh()
        assertTrue(repo.cachedItems().isEmpty())
        assertNowhere("Geheimer Probetext")
    }

    // ─── what waits for a network ───────────────────────────────────

    @Test
    fun `a shopping list changed offline is not sent under another sign-in`() = runBlocking {
        coEvery { familieApi.shoppingOps(any()) } returns FamilieResult.Offline
        coEvery { familieApi.shopping(any()) } returns FamilieResult.Offline
        val tunnel = mockk<com.gatecontrol.android.tunnel.TunnelManager> { every { state } returns MutableStateFlow(com.gatecontrol.android.tunnel.TunnelState.Disconnected) }
        val repo = ShoppingRepository(context, familieApi, storage, tunnel)
        repo.addList("Probeliste")
        repo.sync()
        assertEquals(1, repo.data.value.outbox.size)
        io.mockk.clearMocks(familieApi, answers = false)
        signInSecond()
        repo.sync()
        coVerify(exactly = 0) { familieApi.shoppingOps(any()) }
        assertTrue(repo.data.value.outbox.isEmpty())
        assertNowhere("Probeliste")
    }

    @Test
    fun `a task ticked offline is not sent under another sign-in`() = runBlocking {
        val api = mockk<NotizenApi>(relaxed = true)
        coEvery { api.completeTask(any(), any()) } returns NResult.Offline
        coEvery { api.me() } returns NResult.Offline
        val repo = NotizenRepository(context, api, NotizenCache(context, setup))
        repo.completeTask(77, true)
        assertEquals(1, repo.pending.value.size)
        io.mockk.clearMocks(api, answers = false)
        signInSecond()
        repo.flush()
        coVerify(exactly = 0) { api.completeTask(any(), any()) }
        assertTrue(repo.pending.value.isEmpty())
    }

    @Test
    fun `a 403 about the access of this device keeps what waits, one about the task itself does not`() = runBlocking {
        val api = mockk<NotizenApi>(relaxed = true)
        coEvery { api.completeTask(any(), any()) } returns NResult.Offline
        coEvery { api.me() } returns NResult.Offline
        val repo = NotizenRepository(context, api, NotizenCache(context, setup))
        repo.completeTask(77, true)
        for (why in listOf("http_403", "token_required", "scope_required")) {
            coEvery { api.completeTask(any(), any()) } returns NResult.Failed(why, 403)
            repo.flush()
            assertEquals(why, 1, repo.pending.value.size)
        }
        coEvery { api.completeTask(any(), any()) } returns NResult.Failed("read_only", 403)
        repo.flush()
        assertTrue(repo.pending.value.isEmpty())
    }

    @Test
    fun `a task ticked while the sign-in changes does not wait in the outbox of the next one`() = runBlocking {
        val api = mockk<NotizenApi>(relaxed = true)
        // the network layer's refusal of the former sign-in's answer reads as „no network“
        coEvery { api.completeTask(any(), any()) } coAnswers { late(NResult.Offline) }
        val repo = NotizenRepository(context, api, NotizenCache(context, setup))
        repo.completeTask(77, true)
        assertTrue(repo.pending.value.isEmpty())
        repo.flush()
        coVerify(exactly = 1) { api.completeTask(any(), any()) }
    }

    // ─── what stays of the former sign-in ───────────────────────────

    private class Keeper : KeepsSignInData {
        var dropped = 0
        override suspend fun dropFormer(owner: String) { dropped++ }
        var changes = 0
        override suspend fun changed() { changes++ }
        var out = 0
        override suspend fun signedOut() { out++ }
    }

    @Test
    fun `after a change everything that keeps something is cleaned once, a failing one stops nobody`() = runBlocking {
        val keeper = Keeper()
        val broken = object : KeepsSignInData {
            override suspend fun dropFormer(owner: String) = error("broken")
        }
        val cleanup = FormerSignInCleanup(context, setup, listOf(broken, keeper))
        cleanup.clean()
        assertEquals(1, keeper.dropped)
        assertEquals("the first start of this version: what names no owner stays", 0, keeper.changes)
        signInFirst()
        cleanup.clean()
        assertEquals("the same sign-in again", 1, keeper.dropped)
        signInSecond()
        cleanup.clean()
        assertEquals(2, keeper.dropped)
        assertEquals(1, keeper.changes)
        // the next start with the same sign-in
        FormerSignInCleanup(context, setup, listOf(keeper)).clean()
        assertEquals(2, keeper.dropped)
    }

    @Test
    fun `nothing is given up while the sign-in cannot be read for a moment`() = runBlocking {
        coEvery { familieApi.me() } returns FamilieResult.Ok(anna)
        familie().refreshProfile()
        val keeper = Keeper()
        val token = stored.remove("api_token")
        every { secure.contains("api_token") } returns true
        FormerSignInCleanup(context, setup, listOf(keeper)).clean()
        familie().cachedProfile()
        assertEquals(0, keeper.dropped)
        stored["api_token"] = token!!
        assertEquals("Anna Probe", familie().cachedProfile()?.me?.name)
    }

    @Test
    fun `the key of a cache names the sign-in`() {
        assertEquals(ownerOfFirst, storage.ownerKey())
        signInSecond()
        assertFalse(ownerOfFirst == storage.ownerKey())
    }
}
