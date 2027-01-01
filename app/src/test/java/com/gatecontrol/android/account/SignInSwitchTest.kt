package com.gatecontrol.android.account

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.chat.ChatApi
import com.gatecontrol.android.chat.ChatMediaStore
import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.chat.ChatResult
import com.gatecontrol.android.chat.PreparedImage
import com.gatecontrol.android.common.LoginOwner
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DUploadCheck
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DriveTransfers
import com.gatecontrol.android.drive.DriveUploadNetwork
import com.gatecontrol.android.familie.FamilieApi
import com.gatecontrol.android.familie.FamilieResult
import com.gatecontrol.android.familie.FamilieStorage
import com.gatecontrol.android.familie.PluginAvailability
import com.gatecontrol.android.familie.PluginDirectory
import com.gatecontrol.android.familie.shopping.ShoppingRepository
import com.gatecontrol.android.gatedrop.GateDropApi
import com.gatecontrol.android.gatedrop.GateDropRepository
import com.gatecontrol.android.gatedrop.GateDropStore
import com.gatecontrol.android.gatedrop.GdJob
import com.gatecontrol.android.gatedrop.GdJobOutcome
import com.gatecontrol.android.gatedrop.GdRecipients
import com.gatecontrol.android.gatedrop.GdResult
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.PingResponse
import com.gatecontrol.android.network.RegisterResponse
import com.gatecontrol.android.notizen.NResult
import com.gatecontrol.android.notizen.NotizenApi
import com.gatecontrol.android.notizen.NotizenCache
import com.gatecontrol.android.notizen.NotizenRepository
import com.gatecontrol.android.profile.ProfileJson
import com.gatecontrol.android.service.fakeClientPolicyManager
import com.gatecontrol.android.ui.setup.SetupViewModel
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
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
 * Setting the app up again with things waiting to be sent: a failed or interrupted attempt loses nothing, the same
 * person goes on with a new token, somebody else is asked about first — and never sends what the former one left.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SignInSwitchTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    /** Android does not give the stored sign-in away. */
    @Volatile private var unreadable = false
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { if (unreadable) secondArg() else stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { putInt(any(), any()) } answers { stored[firstArg()] = secondArg<Int>() }
        every { putString(any(), any()) } answers { stored[firstArg()] = secondArg<String>() }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { clear(any()) } answers { stored.keys.retainAll(firstArg<Set<String>>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private var setup = SetupRepository(secure)
    private var downloads = 0
    private val letGo = mutableListOf<String>()
    private val client = mockk<ApiClient>()
    private val provider = mockk<ApiClientProvider> {
        every { getClient(any()) } returns client
        every { mediaClient(any()) } returns client
        every { invalidate() } returns Unit
    }
    private val profile = MutableStateFlow<String?>(null)
    private val settings = mockk<SettingsRepository>(relaxed = true) {
        every { getLocale() } returns flowOf("de")
        every { getProfileCache() } returns profile
        coEvery { setProfileCache(any()) } coAnswers { profile.value = firstArg() }
    }

    private val one = "https://one.example"
    private val two = "https://two.example"

    private val familieApi = mockk<FamilieApi> {
        coEvery { shoppingOps(any()) } returns FamilieResult.Offline
        coEvery { shopping(any()) } returns FamilieResult.Offline
    }
    private val chatApi = mockk<ChatApi>(relaxed = true) {
        coEvery { upload(any(), any()) } returns ChatResult.Offline
        coEvery { send(any(), any()) } returns ChatResult.Offline
    }
    private val notizenApi = mockk<NotizenApi>(relaxed = true) {
        coEvery { completeTask(any(), any()) } returns NResult.Offline
        coEvery { me() } returns NResult.Offline
    }

    /** The app's repositories as a start of the app makes them, from what is on the phone. */
    private inner class App {
        val setup = this@SignInSwitchTest.setup
        val shopping = ShoppingRepository(
            context, familieApi, FamilieStorage(context, setup),
            mockk { every { state } returns MutableStateFlow(com.gatecontrol.android.tunnel.TunnelState.Disconnected) },
        )
        val chats = ChatRepository(
            context, chatApi, ChatMediaStore(context, chatApi), setup,
            mockk<PluginDirectory> { every { state } returns MutableStateFlow(PluginAvailability.NONE) }, mockk(relaxed = true), { mockk(relaxed = true) },
            mockk(relaxed = true) { every { enabled } returns MutableStateFlow(false) },
        )
        val notizen = NotizenRepository(context, notizenApi, NotizenCache(context, setup))
        val drops = GateDropStore(context, setup)
        val profiles = com.gatecontrol.android.profile.ProfileRepository(setup, settings, provider, mockk(relaxed = true), secure)
        val cleanup = FormerSignInCleanup(context, setup, listOf(shopping, drops, chats, notizen, profiles))
        val switch = SignInSwitcher(
            setup, provider, settings,
            listOf(UnsentKind.MESSAGES to chats, UnsentKind.SHOPPING to shopping, UnsentKind.NOTES to notizen, UnsentKind.TRANSFERS to drops, UnsentKind.DOWNLOADS to object : com.gatecontrol.android.data.HoldsUnsent { override suspend fun unsent() = downloads }),
            { letGo += it },
            drops,
        )

        fun setupScreen() = SetupViewModel(
            setup, provider, context, fakeClientPolicyManager(), mockk { every { get() } returns "a".repeat(64) }, SavedStateHandle(), signInSwitch = switch,
        )
    }

    private val picture get() = File(context.filesDir, "chat-outbox/c1.webp")

    private suspend fun App.fill() {
        cleanup.clean()
        shopping.addList("Probeliste")
        notizen.completeTask(77, true)
        picture.apply { parentFile!!.mkdirs(); writeText("x") }
        chats.sendImage(41, PreparedImage(picture, "image/webp", null, 1, 1), "Probe", null, "c1")
        chats.sendText(41, "Probetext", null)
        withTimeout(5_000) { while (chats.unsent() < 2) delay(20) }
        drops.saveJob(GdJob(id = "job-12345678", files = emptyList(), text = "Probe", link = null, note = null, to = GdRecipients(people = listOf("7"))))
    }

    private suspend fun App.assertAllThere() {
        delay(300)
        cleanup.clean()
        assertEquals(1, shopping.unsent())
        assertEquals(1, notizen.unsent())
        assertEquals(2, chats.unsent())
        assertEquals(1, drops.unsent())
        assertTrue("the picture not sent yet", picture.isFile)
    }

    private fun json(s: String): JsonObject = JsonParser.parseString(s).asJsonObject
    private fun person(id: Int, name: String = "Anna Probe") = Response.success(json("""{"ok":true,"user":{"id":$id,"name":"$name","initials":"AP","color":"green","colorHex":"#22C55E","avatarUrl":null},"palette":[]}"""))
    private fun keepProfile(id: Int) {
        profile.value = ProfileJson.encode(ProfileJson.parse(person(id).body()!!)!!, setup.signIn().owner)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context.deleteDatabase("chats.db")
        setup.save(one, "gc_one", 3)
        coEvery { client.pingWithToken(any()) } returns PingResponse(ok = true, version = "1", timestamp = "t")
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    // ─── a try that fails ───────────────────────────────────────────

    @Test
    fun `a failed registration leaves everything that waits, and nothing was stored meanwhile`() = runBlocking {
        val app = App().apply { fill() }
        var during = ""
        coEvery { client.registerWithToken(any(), any()) } coAnswers {
            during = setup.getServerUrl() + " " + setup.getApiToken()
            error("boom")
        }
        val vm = app.setupScreen()
        vm.onServerUrlChanged(two)
        vm.onApiTokenChanged("gc_wrong")
        val revision = setup.revision.value
        vm.saveAndRegister()
        withTimeout(5_000) { while (vm.uiState.value.unsent == null) delay(20) }
        vm.answerUnsent(UnsentAnswer.SWITCH)
        withTimeout(5_000) { while (vm.uiState.value.isLoading) delay(20) }
        assertEquals("$one gc_one", during)
        assertEquals(revision, setup.revision.value)
        app.assertAllThere()
    }

    @Test
    fun `the app ended in the middle of the try - the next start has everything`() = runBlocking {
        val app = App().apply { fill() }
        coEvery { client.registerWithToken(any(), any()) } coAnswers { awaitCancellation() }
        val vm = app.setupScreen()
        vm.onServerUrlChanged(two)
        vm.onApiTokenChanged("gc_two")
        vm.saveAndRegister()
        withTimeout(5_000) { while (vm.uiState.value.unsent == null) delay(20) }
        vm.answerUnsent(UnsentAnswer.SWITCH)
        delay(200)
        setup = SetupRepository(secure)
        assertEquals(one, setup.getServerUrl())
        App().assertAllThere()
    }

    // ─── another sign-in ────────────────────────────────────────────

    @Test
    fun `somebody else is asked about, no keeps everything, yes lets go of it`() = runBlocking {
        val app = App().apply { fill() }
        coEvery { client.registerWithToken(any(), any()) } returns RegisterResponse(ok = true, peerId = 9, peerName = "p", config = null, hash = null)
        val vm = app.setupScreen()
        vm.onServerUrlChanged(two)
        vm.onApiTokenChanged("gc_two")
        vm.saveAndRegister()
        withTimeout(5_000) { while (vm.uiState.value.unsent == null) delay(20) }
        assertEquals(
            listOf(UnsentKind.MESSAGES to 2, UnsentKind.SHOPPING to 1, UnsentKind.NOTES to 1, UnsentKind.TRANSFERS to 1),
            vm.uiState.value.unsent!!.waiting,
        )
        vm.answerUnsent(UnsentAnswer.LATER)
        withTimeout(5_000) { while (vm.uiState.value.isLoading) delay(20) }
        coVerify(exactly = 0) { client.registerWithToken(any(), any()) }
        app.assertAllThere()

        vm.saveAndRegister()
        withTimeout(5_000) { while (vm.uiState.value.unsent == null) delay(20) }
        vm.answerUnsent(UnsentAnswer.SWITCH)
        withTimeout(5_000) { while (setup.getApiToken() != "gc_two") delay(20) }
        app.cleanup.clean()
        assertEquals(0, app.shopping.unsent())
        assertEquals(0, app.notizen.unsent())
        assertEquals(0, app.chats.unsent())
        assertEquals(0, app.drops.unsent())
        assertNull(app.drops.loadJob("job-12345678"))
        assertFalse(picture.isFile)
    }

    @Test
    fun `the same person with a new token keeps everything without a question`() = runBlocking {
        val app = App().apply { fill() }
        keepProfile(7)
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        coEvery { client.registerWithToken("gc_new", any()) } returns RegisterResponse(ok = true, peerId = 9, peerName = "p", config = null, hash = null)
        val vm = app.setupScreen()
        vm.onServerUrlChanged("$one/")
        vm.onApiTokenChanged("gc_new")
        vm.saveAndRegister()
        withTimeout(5_000) { while (setup.getApiToken() != "gc_new") delay(20) }
        assertNull(vm.uiState.value.unsent)
        app.assertAllThere()
        // and after the next start too
        setup = SetupRepository(secure)
        App().assertAllThere()
    }

    @Test
    fun `another person on the same server, or one the server does not name, is asked about`() = runBlocking {
        val app = App().apply { fill() }
        keepProfile(7)
        coEvery { client.getMyProfileWithToken("gc_other") } returns person(8)
        coEvery { client.getMyProfileWithToken("gc_silent") } throws java.io.IOException("offline")
        for (token in listOf("gc_other", "gc_silent")) {
            val check = app.switch.check(one, token)!!
            assertFalse(check.samePerson)
            assertEquals(5, check.unsent.waiting.sumOf { it.second })
            assertEquals("later it may be them after all", token == "gc_silent", check.unsent.personUnknown)
        }
        assertTrue(app.switch.check("$one:443/", "gc_one")!!.let { it.samePerson && it.unsent.isEmpty })
    }

    @Test
    fun `a token the server refused - what waits stays for the same person`() = runBlocking {
        val app = App().apply { fill() }
        keepProfile(7)
        setup.expire()
        assertFalse(setup.isConfigured())
        app.assertAllThere()
        // the next start, still signed out
        setup = SetupRepository(secure)
        val again = App().apply { assertAllThere() }
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        val check = again.switch.check(one, "gc_new")!!
        assertTrue(check.samePerson)
        setup.save(one, "gc_new", 4, check.samePerson)
        assertTrue(setup.isConfigured())
        again.assertAllThere()
    }

    @Test
    fun `the 401 meets what waits first - after the same person's new token it all goes out`() = runBlocking {
        val app = App().apply { fill() }
        keepProfile(7)
        // the jobs run into the refused token before the app knows of it
        coEvery { notizenApi.completeTask(any(), any()) } returns NResult.Failed("unauthorized", 401)
        coEvery { notizenApi.me() } returns NResult.Failed("unauthorized", 401)
        coEvery { chatApi.send(any(), any()) } returns ChatResult.Failed("http_401", 401)
        coEvery { chatApi.upload(any(), any()) } returns ChatResult.Failed("http_401", 401)
        coEvery { familieApi.shoppingOps(any()) } returns FamilieResult.Failed("http_401", 401)
        app.notizen.flush()
        app.notizen.refreshMe()
        app.chats.processOutbox(schedule = false)
        app.shopping.sync()
        app.assertAllThere()

        coEvery { driveApi.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("unauthorized", 401)
        val t = transfers()
        val file = written()
        t.uploadWritten(file, "Probe.txt", "text/plain", 5, "rename")
        withTimeout(5_000) { while (t.unsent() == 0 || t.uploads.value.singleOrNull()?.state != DriveTransfers.State.QUEUED) delay(20) }
        delay(100)
        fun kept() = File(context.noBackupFilesDir, "drive-written").listFiles().orEmpty().count { it.extension == "bin" }
        assertEquals(1, kept())

        setup.expire()
        app.assertAllThere()
        assertEquals(1, t.unsent())
        assertEquals(1, kept())

        // the same person again: everything goes out with the new token
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        coEvery { driveApi.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(exists = false, same = true, node = null))
        val check = app.switch.check(one, "gc_new")!!
        assertTrue(check.samePerson)
        setup.save(one, "gc_new", 4, check.samePerson)
        app.assertAllThere()
        withTimeout(5_000) { while (t.uploads.value.singleOrNull()?.state != DriveTransfers.State.SAME) delay(20) }
    }

    @Test
    fun `GateDrop takes a refused or missing sign-in as not now, not as never`() = runBlocking {
        val store = GateDropStore(context, setup)
        val api = mockk<GateDropApi>(relaxed = true)
        val plugins = mockk<PluginDirectory> { every { state } returns MutableStateFlow(PluginAvailability.NONE) }
        val repo = GateDropRepository(context, api, mockk(relaxed = true), mockk(relaxed = true), store, mockk(relaxed = true), plugins)
        val job = GdJob(id = "job-12345678", files = emptyList(), text = "Probe", link = null, note = null, to = GdRecipients(people = listOf("7")))
        for (r in listOf(GdResult.Failed("unauthorized", 401), GdResult.NotConfigured)) {
            coEvery { api.send(any(), any(), any(), any(), any()) } returns r
            assertEquals(GdJobOutcome.Retry(GdJobOutcome.SIGNED_OUT), repo.runJob(job))
        }
    }

    @Test
    fun `a job stopped by the 401 is parked and comes back only for its own sign-in`() {
        val store = GateDropStore(context, setup)
        fun job(id: String) = GdJob(id = id, files = emptyList(), text = "Probe", link = null, note = null, to = GdRecipients(people = listOf("7")))
        store.saveJob(job("job-parked-1"))
        store.saveJob(job("job-other-22"))
        store.park("job-parked-1")
        setup.expire()
        assertTrue(store.takeParked().isEmpty())
        File(context.filesDir, "gatedrop/jobs").listFiles()!!.forEach { it.setLastModified(1) }
        store.prune()
        assertEquals("signed out nothing counts as left over", 2, runBlocking { store.unsent() })
        setup.save(one, "gc_new", 4, samePerson = true)
        assertEquals(listOf("job-parked-1"), store.takeParked().map { it.id })
        assertTrue("once", store.takeParked().isEmpty())
        store.park("job-parked-1")
        setup.save(two, "gc_two", 4)
        assertTrue(store.takeParked().isEmpty())
    }

    @Test
    fun `signed out by the server - the copies leave the phone, what is unsent stays`() = runBlocking {
        val app = App().apply { fill() }
        keepProfile(7)
        val cache = NotizenCache(context, setup)
        cache.put("me", json("""{"name":"Anna Probe"}"""))
        coEvery { chatApi.conversation(41) } returns ChatResult.Ok(com.gatecontrol.android.chat.ChatJson.conversation(json("""{"id":41,"kind":"direct","title":"Kim Probe","unread":0,"lastActivityAt":"2026-11-17T07:12:03.120Z"}"""))!!)
        app.chats.refreshConversation(41)
        assertEquals("Kim Probe", app.chats.cachedConversation(41)?.title)
        val media = File(context.cacheDir, "chat-media/m1").apply { parentFile!!.mkdirs(); writeText("x") }
        setup.expire()
        app.assertAllThere()
        assertNull(app.chats.cachedConversation(41))
        assertFalse(media.exists())
        assertNull(cache.get("me"))
        assertNull(profile.value)
        assertEquals("only the number of the person", 7, setup.formerPerson())
    }

    @Test
    fun `a stored sign-in that cannot be read for a moment stops the switch`() = runBlocking {
        val app = App().apply { fill() }
        every { secure.contains("api_token") } returns true
        val token = stored.remove("api_token")!!
        assertNull(app.switch.check(two, "gc_two"))
        stored["api_token"] = token
        app.assertAllThere()
    }

    @Test
    fun `an address lost while the token stayed costs nothing, it is put back`() = runBlocking {
        val app = App().apply { fill() }
        stored.remove("server_url")
        app.assertAllThere()
        setup.restoreServerUrl(one)
        app.assertAllThere()
        assertTrue("signed in again instead: asked first", app.switch.check(two, "gc_two")!!.unsent.waiting.isNotEmpty())
    }

    private fun received(key: String) = com.gatecontrol.android.gatedrop.GdReceived(key = key, sendId = null, from = "Kim Probe", at = 1, text = "x", link = null, note = null, files = emptyList())

    @Test
    fun `a start with the sign-in not readable - what is added meanwhile does not replace what waits`() = runBlocking {
        App().apply { fill() }.drops.upsert(received("one"))
        // the app starts anew, the address is lost
        stored.remove("server_url")
        val again = App()
        assertEquals(1, again.shopping.unsent())
        again.shopping.addList("Zweite Probeliste")
        assertEquals(NotizenRepository.Tick.QUEUED, again.notizen.completeTask(78, true).first)
        again.drops.upsert(received("two"))
        setup.restoreServerUrl(one)
        again.cleanup.clean()
        val later = App()
        later.cleanup.clean()
        assertEquals(2, later.shopping.unsent())
        assertEquals(2, later.notizen.unsent())
        assertEquals(2, later.chats.unsent())
        assertEquals(1, later.drops.unsent())
        assertEquals(listOf("two", "one"), later.drops.received.value.map { it.key })
    }

    @Test
    fun `not even the last sign-in is known - nothing counts as loaded, nothing is written over`() = runBlocking {
        App().apply { fill() }.drops.upsert(received("one"))
        stored.remove("server_url")
        // as after the update to this version: nobody has looked at the sign-in yet
        setup = SetupRepository(secure)
        val again = App()
        again.shopping.addList("Zweite Probeliste")
        assertEquals("said, not swallowed", NotizenRepository.Tick.FAILED, again.notizen.completeTask(78, true).first)
        again.drops.upsert(received("two"))
        again.drops.markHandled("send-2")
        setup.restoreServerUrl(one)
        withTimeout(5_000) { while (again.shopping.unsent() < 2) delay(20) }
        again.drops.upsert(received("three"))
        val later = App()
        later.cleanup.clean()
        assertEquals(1, later.notizen.unsent())
        assertEquals(2, later.chats.unsent())
        assertEquals(listOf("three", "two", "one"), later.drops.received.value.map { it.key })
    }

    // ─── the update itself ──────────────────────────────────────────

    @Test
    fun `what the version before stored is still this sign-in's after the update, whatever the spelling`() = runBlocking {
        // as 1.183 leaves it: the address as typed, the key is the plain hash of address and token
        stored.clear()
        stored["server_url"] = "https://One.example/"
        stored["api_token"] = "gc_one"
        val key = LoginOwner.raw("https://One.example/", "gc_one")
        FamilieStorage(context, setup).write("shopping.json", com.gatecontrol.android.familie.shopping.ShoppingData(owner = key))
        val jobs = File(context.filesDir, "gatedrop/jobs").apply { mkdirs() }
        File(jobs, "job-old45678.json").writeText("""{"id":"job-old45678","files":[],"text":"Probe","to":{"people":["7"]},"createdAt":1}""")
        setup = SetupRepository(secure)
        assertEquals(key, setup.signIn().owner)
        val app = App().apply { fill() }
        assertEquals("a job of the old version is this sign-in's", key, app.drops.loadJob("job-old45678")?.owner)
        // the same again, spelled as the setup does now
        setup.save(one, "gc_one", 3)
        assertEquals(key, setup.signIn().owner)
        app.cleanup.clean()
        assertEquals(1, app.shopping.unsent())
        assertEquals(2, app.drops.unsent())
    }

    // ─── Drive, notifications ───────────────────────────────────────

    private val driveApi = mockk<DriveApi>(relaxed = true)

    private fun transfers(wifi: Boolean = false) = DriveTransfers(
        context, driveApi, mockk(relaxed = true), mockk(relaxed = true),
        mockk<DriveLive>(relaxed = true) { every { locked } returns MutableStateFlow(false); coEvery { supports(any()) } returns false },
        mockk(relaxed = true),
        mockk<DriveUploadNetwork>(relaxed = true) { every { allowed } returns MutableStateFlow(true); every { better } returns MutableStateFlow(0); every { waitsForWifi() } returns wifi },
        mockk(relaxed = true), setup,
    ).apply { plan = {}; unplan = {}; ensurePlan = {}; daily = {} }

    private fun written() = File(context.cacheDir, "drive-up/w.part").apply { parentFile!!.mkdirs(); writeText("Probe") }

    @Test
    fun `an upload waiting for WLAN does not go into the next sign-in's folder`() = runBlocking {
        val t = transfers(wifi = true)
        val file = written()
        t.uploadWritten(file, "Probe.txt", "text/plain", 5, "rename")
        withTimeout(5_000) { while (t.unsent() == 0) delay(20) }
        setup.save(two, "gc_two", 1)
        t.dropFormer(setup.signIn().owner)
        assertEquals(0, t.unsent())
        assertTrue(t.uploads.value.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `an upload waiting for WLAN goes up with the same person's new token`() = runBlocking {
        coEvery { driveApi.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(exists = false, same = true, node = null))
        val net = mockk<DriveUploadNetwork>(relaxed = true)
        val allowed = MutableStateFlow(false)
        every { net.allowed } returns allowed
        every { net.waitsForWifi() } answers { !allowed.value }
        val t = DriveTransfers(
            context, driveApi, mockk(relaxed = true), mockk(relaxed = true),
            mockk<DriveLive>(relaxed = true) { every { locked } returns MutableStateFlow(false) }, mockk(relaxed = true), net, mockk(relaxed = true), setup,
        )
        t.uploadWritten(written(), "Probe.txt", "text/plain", 5, "rename")
        withTimeout(5_000) { while (t.unsent() == 0) delay(20) }
        setup.save(one, "gc_new", 3, samePerson = true)
        t.dropFormer(setup.signIn().owner)
        allowed.value = true
        withTimeout(5_000) { while (t.uploads.value.firstOrNull()?.state != DriveTransfers.State.SAME) delay(20) }
    }

    @Test
    fun `an upload under way stops with the change`() = runBlocking {
        val asked = java.util.concurrent.atomic.AtomicBoolean()
        coEvery { driveApi.uploadCheck(any(), any(), any(), any()) } coAnswers {
            asked.set(true)
            setup.save(two, "gc_two", 1)
            DResult.Ok(DUploadCheck(exists = false, same = false, node = null))
        }
        // the network layer refuses what the former sign-in still wants to send
        coEvery { driveApi.upload(any<File>(), any(), any()) } returns DResult.Offline
        val t = transfers()
        val file = written()
        t.uploadWritten(file, "Probe.txt", "text/plain", 5, "rename")
        withTimeout(10_000) { while (!asked.get() || t.uploads.value.isNotEmpty()) delay(20) }
        coVerify(exactly = 0) { driveApi.commit(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        assertFalse(file.exists())
        assertTrue(t.uploads.value.isEmpty())
    }

    @Test
    fun `notifications of the former sign-in go, a running service keeps its own`() = runBlocking {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "t", NotificationManager.IMPORTANCE_DEFAULT))
        fun note(ongoing: Boolean) = Notification.Builder(context, "t").setSmallIcon(android.R.drawable.ic_dialog_info).setOngoing(ongoing).build()
        nm.notify(1, note(false))
        nm.notify(2, note(true))
        val app = App()
        app.cleanup.clean()
        assertEquals(2, nm.activeNotifications.size)
        setup.save(two, "gc_two", 1)
        app.cleanup.clean()
        assertEquals(listOf(2), nm.activeNotifications.map { it.id })
    }

    @Test
    fun `a server set up anew at the same address gave the number to somebody else - asked first, nothing goes out`() = runBlocking {
        val app = App().apply { fill() }
        keepProfile(7)
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7, "Ben Muster")
        val known = app.switch.check(one, "gc_new")!!
        assertFalse(known.samePerson)
        assertFalse(known.unsent.isEmpty)
        // also after that server refused the old token, and the app was started again
        setup.expire()
        app.cleanup.clean()
        setup = SetupRepository(secure)
        val again = App()
        val check = again.switch.check(one, "gc_new")!!
        assertFalse(check.samePerson)
        assertFalse(check.unsent.isEmpty)
        assertEquals("the person reads why", Unclear("Ben Muster"), check.unsent.unclear)
        // the same one under their new token is still recognised
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        assertTrue(again.switch.check(one, "gc_new")!!.samePerson)
    }

    private fun installed(value: String?) = coEvery { client.pingWithToken(any()) } returns PingResponse(ok = true, version = "1", timestamp = "t", installation = value)

    @Test
    fun `the server names its installation - renamed is still the same person, a new one with the same name is not`() = runBlocking {
        val app = App().apply { fill() }
        profile.value = ProfileJson.encode(ProfileJson.parse(person(7).body()!!)!!.copy(installation = "a".repeat(64)), setup.signIn().owner)
        installed("a".repeat(64))
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7, "Anna Muster")
        assertTrue(app.switch.check(one, "gc_new")!!.samePerson)
        installed("b".repeat(64))
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        val other = app.switch.check(one, "gc_new")!!
        assertFalse(other.samePerson)
        assertEquals("perhaps only an older backup on a fresh server", Unclear(null), other.unsent.unclear)
        assertFalse(other.unsent.isEmpty)
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(8, "Ben Muster")
        assertNull("another number and name is somebody else", app.switch.check(one, "gc_new")!!.unsent.unclear)
        // the same name may have got another number when a backup was put back
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(8)
        installed("a".repeat(64))
        assertEquals(Unclear(null, newNumber = true), app.switch.check(one, "gc_new")!!.unsent.unclear)
        installed("b".repeat(64))
        // the profile may name it itself: no second question
        coEvery { client.getMyProfileWithToken("gc_new") } returns Response.success(person(7, "Anna Muster").body()!!.apply { addProperty("installation", "a".repeat(64)) })
        assertTrue(app.switch.check(one, "gc_new")!!.samePerson)
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        // without an answer to that nobody knows
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        coEvery { client.pingWithToken(any()) } throws java.io.IOException("offline")
        val silent = app.switch.check(one, "gc_new")!!
        assertFalse(silent.samePerson)
        assertEquals(Unclear(null, unnamed = true), silent.unsent.unclear)
    }

    @Test
    fun `the installation is kept with the profile, never the one of the sign-in before`() = runBlocking {
        val profiles = App().profiles
        coEvery { client.getMyProfile() } returns person(7)
        coEvery { client.ping() } returns PingResponse(ok = true, version = "1", timestamp = "t", installation = "a".repeat(64))
        profiles.refresh()
        assertEquals("a".repeat(64), ProfileJson.decode(profile.value, setup.signIn().owner)?.installation)
        setup.save(one, "gc_two", 4)
        coEvery { client.ping() } returns PingResponse(ok = true, version = "1", timestamp = "t", installation = "b".repeat(64))
        profiles.refresh()
        assertEquals("b".repeat(64), ProfileJson.decode(profile.value, setup.signIn().owner)?.installation)
        // a copy of this sign-in that got lost is not filled from what is still shown
        profile.value = null
        coEvery { client.ping() } returns PingResponse(ok = true, version = "1", timestamp = "t")
        profiles.refresh()
        assertNull(ProfileJson.decode(profile.value, setup.signIn().owner)?.installation)
        coEvery { client.ping() } returns PingResponse(ok = true, version = "1", timestamp = "t", installation = "b".repeat(64))
        profiles.refresh()
        // the same person's new token at a server with another installation: the new one counts
        setup.save(one, "gc_three", 4, samePerson = true)
        coEvery { client.ping() } returns PingResponse(ok = true, version = "1", timestamp = "t", installation = "c".repeat(64))
        profiles.refresh()
        assertEquals("c".repeat(64), ProfileJson.decode(profile.value, setup.signIn().owner)?.installation)
        // kept when it cannot be asked
        coEvery { client.ping() } throws java.io.IOException("offline")
        profiles.refresh()
        assertEquals("c".repeat(64), ProfileJson.decode(profile.value, setup.signIn().owner)?.installation)
    }

    private suspend fun unclear(answer: UnsentAnswer): App {
        val app = App().apply { fill() }
        profile.value = ProfileJson.encode(ProfileJson.parse(person(7).body()!!)!!.copy(installation = "a".repeat(64)), setup.signIn().owner)
        installed("b".repeat(64))
        coEvery { client.getMyProfileWithToken("gc_new") } returns person(7)
        coEvery { client.registerWithToken(any(), any()) } returns com.gatecontrol.android.network.RegisterResponse(ok = true, peerId = 4, peerName = "p", config = null, hash = null)
        val vm = app.setupScreen()
        vm.onServerUrlChanged(one)
        vm.onApiTokenChanged("gc_new")
        vm.saveAndRegister()
        withTimeout(5_000) { while (vm.uiState.value.unsent == null) delay(20) }
        assertEquals("nothing is stored before the answer", "gc_one", setup.getApiToken())
        vm.answerUnsent(answer)
        withTimeout(5_000) { while (vm.uiState.value.isLoading) delay(20) }
        return app
    }

    @Test
    fun `an older backup on a fresh server - going on sending keeps everything`() = runBlocking {
        val app = unclear(UnsentAnswer.KEEP)
        assertEquals("gc_new", setup.getApiToken())
        app.assertAllThere()
    }

    @Test
    fun `an older backup on a fresh server - not sending clears it, later leaves all as it is`() = runBlocking {
        unclear(UnsentAnswer.LATER).assertAllThere()
        assertEquals("gc_one", setup.getApiToken())
        val app = unclear(UnsentAnswer.SWITCH)
        app.cleanup.clean()
        assertEquals("gc_new", setup.getApiToken())
        assertEquals(0, app.shopping.unsent() + app.notizen.unsent() + app.drops.unsent())
    }

    @Test
    fun `downloads named in the question go with the answer, not with the others`() = runBlocking {
        val former = setup.signIn().owner
        downloads = 2
        unclear(UnsentAnswer.LATER)
        unclear(UnsentAnswer.KEEP)
        assertEquals(emptyList<String>(), letGo)
        setup.save(one, "gc_one", 3, samePerson = true)
        unclear(UnsentAnswer.SWITCH)
        assertEquals(listOf(former), letGo)
    }

    /** The question for gc_new is open. */
    private suspend fun App.asked(): SetupViewModel {
        fill()
        profile.value = ProfileJson.encode(ProfileJson.parse(person(7).body()!!)!!.copy(installation = "a".repeat(64)), setup.signIn().owner)
        installed("b".repeat(64))
        coEvery { client.getMyProfileWithToken(any()) } returns person(7)
        coEvery { client.registerWithToken(any(), any()) } returns RegisterResponse(ok = true, peerId = 4, peerName = "p", config = null, hash = null)
        return setupScreen().apply {
            onServerUrlChanged(one)
            onApiTokenChanged("gc_new")
            saveAndRegister()
            question()
        }
    }

    /** The open question; after an answer the next one, not [before]. */
    private suspend fun SetupViewModel.question(before: Unsent? = null): Unsent {
        withTimeout(5_000) { while (uiState.value.unsent.let { it == null || it === before }) delay(20) }
        return uiState.value.unsent!!
    }

    @Test
    fun `somebody else signed in on the other page while the question was open - the answer does not count for theirs`() = runBlocking {
        val app = App()
        val vm = app.asked()
        // whom the server names for that token
        coEvery { client.getMyProfileWithToken("gc_third") } returns person(9, "Carla Muster")
        setup.save(one, "gc_third", 5)
        app.cleanup.clean()
        app.shopping.addList("Liste von C")
        val first = vm.question()
        vm.answerUnsent(UnsentAnswer.KEEP)
        val anew = vm.question(before = first)
        assertEquals("nothing is stored for them unasked", "gc_third", setup.getApiToken())
        assertEquals(listOf(UnsentKind.SHOPPING to 1), anew.waiting)
        vm.answerUnsent(UnsentAnswer.LATER)
        withTimeout(5_000) { while (vm.uiState.value.isLoading) delay(20) }
        assertEquals("gc_third", setup.getApiToken())
        assertEquals(1, app.shopping.unsent())
    }

    @Test
    fun `more came while the question was open - not sending asks again, going on sending does not`() = runBlocking {
        val app = App()
        downloads = 1
        val vm = app.asked()
        downloads = 2
        val first = vm.question()
        vm.answerUnsent(UnsentAnswer.SWITCH)
        assertEquals(2, vm.question(before = first).counts[UnsentKind.DOWNLOADS])
        assertEquals("gc_one", setup.getApiToken())
        assertEquals(emptyList<String>(), letGo)
        downloads = 3
        vm.answerUnsent(UnsentAnswer.KEEP)
        withTimeout(5_000) { while (setup.getApiToken() != "gc_new") delay(20) }
        assertEquals(emptyList<String>(), letGo)
    }

    private val link = com.gatecontrol.android.common.EnrollmentLink("https://one.example", "AB12-CD34-EF56-7890")
    private val enrollConfig = "[Interface]\nPrivateKey = YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXoxMjM0NTY=\nAddress = 10.8.0.5/32\n\n[Peer]\nPublicKey = c2VydmVycHVibGlja2V5YmFzZTY0ZW5jb2RlZHh5eiE=\nEndpoint = vpn.example.com:51820\nAllowedIPs = 0.0.0.0/0"

    @Test
    fun `later after the one-time code was used up - the same code goes on`() = runBlocking {
        val app = App().apply { fill() }
        profile.value = ProfileJson.encode(ProfileJson.parse(person(7).body()!!)!!.copy(installation = "a".repeat(64)), setup.signIn().owner)
        installed("b".repeat(64))
        coEvery { client.getMyProfileWithToken(any()) } returns person(7)
        coEvery { client.enroll(any()) } returns com.gatecontrol.android.network.EnrollResponse(ok = true, token = "gc_code", peerId = 6, peerName = "p", config = enrollConfig, hash = "h")
        val vm = app.setupScreen()
        vm.onEnrollmentLink(link)
        vm.confirmEnrollment()
        vm.question()
        vm.answerUnsent(UnsentAnswer.LATER)
        withTimeout(5_000) { while (vm.uiState.value.isLoading) delay(20) }
        assertEquals(com.gatecontrol.android.ui.UiText.Res(com.gatecontrol.android.R.string.setup_code_kept), vm.uiState.value.statusMessage)
        assertEquals("gc_one", setup.getApiToken())
        vm.onEnrollmentLink(link)
        vm.confirmEnrollment()
        vm.question()
        vm.answerUnsent(UnsentAnswer.KEEP)
        withTimeout(5_000) { while (setup.getApiToken() != "gc_code") delay(20) }
        coVerify(exactly = 1) { client.enroll(any()) }
        app.assertAllThere()
    }

    @Test
    fun `nobody is signed in, but something without an owner lies here - the setup goes through without a question`() = runBlocking {
        setup.clear()
        downloads = 1
        coEvery { client.registerWithToken(any(), any()) } returns RegisterResponse(ok = true, peerId = 4, peerName = "p", config = null, hash = null)
        val vm = App().setupScreen()
        vm.onServerUrlChanged(one)
        vm.onApiTokenChanged("gc_new")
        vm.saveAndRegister()
        withTimeout(5_000) { while (setup.getApiToken() != "gc_new") delay(20) }
        assertNull(vm.uiState.value.unsent)
        assertEquals("not theirs to give away", emptyList<String>(), letGo)
    }

    @Test
    fun `signed out while the question was open - it does not turn in circles, and nothing goes out`() = runBlocking {
        val app = App()
        val vm = app.asked()
        setup.clear()
        // what it tried before belongs to the former sign-in
        delay(300)
        io.mockk.clearMocks(notizenApi, familieApi, chatApi, answers = false)
        vm.answerUnsent(UnsentAnswer.KEEP)
        withTimeout(5_000) { while (setup.getApiToken() != "gc_new") delay(20) }
        app.cleanup.clean()
        delay(300)
        assertEquals(
            "the answer was about somebody who is gone", listOf(0, 0, 0, 0),
            listOf(app.shopping.unsent(), app.notizen.unsent(), app.drops.unsent(), app.chats.unsent()),
        )
        coVerify(exactly = 0) { notizenApi.completeTask(any(), any()) }
        coVerify(exactly = 0) { chatApi.send(any(), any()) }
        coVerify(exactly = 0) { familieApi.shoppingOps(any()) }
    }

    @Test
    fun `it keeps changing - after a few rounds it gives up with an error, nothing is stored`() = runBlocking {
        var asked = 0
        val always = object : SignInSwitch {
            override suspend fun check(serverUrl: String, token: String?) = SignInSwitch.Check(false, Unsent(mapOf(UnsentKind.NOTES to 1)), setup.signIn())
            override suspend fun grown(check: SignInSwitch.Check) = true
        }
        val first = always.check(one, "gc_new").decide { UnsentAnswer.SWITCH }!!
        val r = runCatching { always.store(setup, first, { always.check(one, "gc_new") }, { asked++; UnsentAnswer.SWITCH }) { error("stored") } }
        assertEquals(com.gatecontrol.android.R.string.account_keeps_changing, (r.exceptionOrNull() as? SignInStopped)?.text)
        assertEquals(10, asked)
        assertEquals("gc_one", setup.getApiToken())
    }

    /** A send of which nobody could say whose it is when it was made. */
    private fun ownerless(id: String) = File(context.filesDir, "gatedrop/jobs/$id.json").apply { parentFile!!.mkdirs() }
        .writeText(com.gatecontrol.android.gatedrop.GateDropStoreJson.jobJson(GdJob(id = id, files = emptyList(), text = "Probe", link = null, note = null, to = GdRecipients(people = listOf("7")))).toString())

    @Test
    fun `a send without an owner - going on sending makes it theirs, not sending takes it away`() = runBlocking {
        val app = App()
        val vm = app.asked()
        ownerless("job-ohne0001")
        val first = vm.question()
        vm.answerUnsent(UnsentAnswer.SWITCH)
        // it came while the question was open: named now
        assertEquals(2, vm.question(before = first).counts[UnsentKind.TRANSFERS])
        vm.answerUnsent(UnsentAnswer.KEEP)
        withTimeout(5_000) { while (setup.getApiToken() != "gc_new" || app.drops.loadJob("job-ohne0001")?.owner == null) delay(20) }
        assertEquals(setup.signIn().owner, app.drops.loadJob("job-ohne0001")!!.owner)

        ownerless("job-ohne0002")
        val check = app.switch.check(one, "gc_else")!!
        app.switch.letGo(check)
        assertNull(app.drops.loadJob("job-ohne0002"))
        assertEquals("one with an owner is not touched here", setup.signIn().owner, app.drops.loadJob("job-ohne0001")!!.owner)
    }

    @Test
    fun `sends of an older version get their owner as soon as it can be read, never the next person's`() = runBlocking {
        ownerless("job-alt00001")
        unreadable = true
        val store = GateDropStore(context, setup)
        assertFalse(store.jobsOwned())
        assertNull("not touched meanwhile", store.loadJob("job-alt00001")?.owner)
        unreadable = false
        assertTrue(store.jobsOwned())
        assertEquals(setup.signIn().owner, store.loadJob("job-alt00001")!!.owner)

        // the next version starts afresh
        context.getSharedPreferences("gatedrop", 0).edit().clear().commit()
        ownerless("job-alt00002")
        store.changed()
        setup.save(two, "gc_two", 5)
        val next = GateDropStore(context, setup)
        assertTrue(next.jobsOwned())
        assertNull("it has none, and is given up with a word", next.loadJob("job-alt00002")!!.owner)
    }

    @Test
    fun `the question before the change gives an older version's send its owner - whatever comes first after it`() = runBlocking {
        ownerless("job-alt00003")
        unreadable = true
        val store = GateDropStore(context, setup)
        unreadable = false
        val before = setup.signIn().owner
        assertEquals(1, store.unsent())
        setup.save(two, "gc_two", 5)
        // its turn comes before the clean-up, or the app ended there and starts anew
        assertTrue(store.jobsOwned())
        GateDropStore(context, setup).jobsOwned()
        assertEquals(before, store.loadJob("job-alt00003")!!.owner)
    }
}
