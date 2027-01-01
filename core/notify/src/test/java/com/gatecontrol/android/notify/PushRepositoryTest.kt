package com.gatecontrol.android.notify

import com.gatecontrol.android.notify.model.PushAction
import com.gatecontrol.android.notify.model.PushActionType
import com.gatecontrol.android.notify.model.PushState
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class PushRepositoryTest {

    @TempDir lateinit var dir: File

    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    @Volatile private var ackStatus = 200
    @Volatile private var inboxBody = """{"ok":true,"items":[],"unread":0}"""
    @Volatile private var prefsGet: MockResponse = MockResponse().setBody("""{"ok":true,"enabled":true}""")

    private lateinit var store: PushPrefsStore
    private lateinit var inbox: InboxCache
    private val presenter = FakePresenter()
    private val platform = FakePlatform()
    private lateinit var repo: PushRepository

    private lateinit var endpoint: TestEndpoint

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += path to request.body.readUtf8()
                return when {
                    path.startsWith("/api/v1/client/push/ack") -> MockResponse().setResponseCode(ackStatus).setBody("""{"ok":${ackStatus == 200}}""")
                    path.startsWith("/api/v1/client/push/inbox") -> MockResponse().setBody(inboxBody)
                    path.startsWith("/api/v1/client/push/prefs") && request.method == "GET" -> prefsGet
                    path.startsWith("/api/v1/client/push/prefs") -> MockResponse().setBody("""{"ok":true}""")
                    path.startsWith("/api/v1/client/push/test") -> MockResponse().setBody("""{"ok":true,"seq":130}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        store = testStore(dir)
        inbox = InboxCache(File(dir, "inbox.json"))
        endpoint = TestEndpoint(server.url("/").toString())
        repo = PushRepository(endpoint, store, inbox, presenter, platform)
        runBlocking { store.setEnabled(true) }
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun acks(): List<Pair<List<Long>, String>> = requests.filter { it.first.startsWith("/api/v1/client/push/ack") }.map { (_, body) ->
        val o = JsonParser.parseString(body).asJsonObject
        o.getAsJsonArray("seqs").map { it.asLong } to (o.get("state").asString + (o.get("action")?.let { ":" + it.asString } ?: ""))
    }

    @Test
    fun `the message hook sees a message once, also when its topic is muted, never a replay`() = runBlocking {
        store.setTopicMuted("devices", true)
        repo.onNotification(message(id = 46, seq = 200))
        repo.onNotification(message(id = 46, seq = 200))
        repo.onNotification(message(id = 47, seq = 201, state = "read"))

        assertEquals(listOf(46L), presenter.fresh.map { it.id })
        assertTrue(presenter.shown.isEmpty())
    }

    @Test
    fun `a data push consumed by the app is acknowledged but never shown or stored`() = runBlocking {
        presenter.consumeIf = { it.id == 60L }
        repo.onNotification(message(id = 60, seq = 300))

        assertEquals(listOf(60L), presenter.consumed.map { it.id })
        assertTrue(presenter.shown.isEmpty())
        assertTrue(presenter.fresh.isEmpty())
        assertTrue(inbox.items.value.isEmpty())
        assertEquals(300L, store.lastSeq())
        assertEquals(listOf(listOf(300L) to "delivered"), acks())
    }

    @Test
    fun `a data push is never shown or stored, even when no feature takes it`() = runBlocking {
        repo.onNotification(message(id = 61, seq = 301).copy(kind = com.gatecontrol.android.notify.model.PushMessage.KIND_DATA, title = ""))

        assertTrue(presenter.shown.isEmpty())
        assertTrue(presenter.fresh.isEmpty())
        assertTrue(inbox.items.value.isEmpty())
        assertEquals(listOf(listOf(301L) to "delivered"), acks())
    }

    @Test
    fun `a notification is shown, stored, remembered and acknowledged as delivered`() = runBlocking {
        repo.onNotification(message(id = 45, seq = 123, priority = "critical"))

        assertEquals(1, presenter.shown.size)
        assertEquals(PushChannels.CRITICAL, presenter.shown[0].channel.id)
        assertEquals(45L, inbox.items.value.single().id)
        assertEquals(123L, store.lastSeq())
        assertEquals(listOf(listOf(123L) to "delivered"), acks())
        assertTrue(store.pendingAcks().isEmpty())
    }

    @Test
    fun `failed acks stay pending and are sent later`() = runBlocking {
        ackStatus = 503
        repo.onNotification(message(id = 1, seq = 10))
        repo.onNotification(message(id = 2, seq = 11))
        assertEquals(listOf(10L, 11L), store.pendingAcks().map { it.seq })

        ackStatus = 200
        assertTrue(repo.flushAcks())
        assertTrue(store.pendingAcks().isEmpty())
        assertEquals(listOf(10L, 11L) to "delivered", acks().last())
    }

    @Test
    fun `same collapse key replaces the shown notification`() = runBlocking {
        repo.onNotification(message(id = 1, seq = 10, collapseKey = "waf:ban"))
        repo.onNotification(message(id = 2, seq = 11, collapseKey = "waf:ban"))
        assertEquals(2, presenter.shown.size)
        assertEquals(presenter.shown[0].id, presenter.shown[1].id)
    }

    @Test
    fun `a bundled notification under a new seq replaces its inbox entry`() = runBlocking {
        repo.onNotification(message(id = 7, seq = 10, collapseKey = "waf:ban"))
        repo.onNotification(message(id = 7, seq = 14, collapseKey = "waf:ban").copy(title = "3× IP gesperrt"))
        val items = inbox.items.value
        assertEquals(1, items.size)
        assertEquals(14L, items[0].seq)
        assertEquals("3× IP gesperrt", items[0].title)
    }

    @Test
    fun `read elsewhere cancels the notification and marks it read`() = runBlocking {
        repo.onNotification(message(id = 45, seq = 123))
        repo.onRead(listOf(45))
        assertEquals(listOf(PushChannels.notificationId(45, null)), presenter.cancelled)
        assertFalse(inbox.get(45)!!.isUnread)
    }

    @Test
    fun `revoke removes it from inbox and shade`() = runBlocking {
        repo.onNotification(message(id = 45, seq = 123, collapseKey = "gateway:3"))
        repo.onRevoke(listOf(45))
        assertTrue(inbox.items.value.isEmpty())
        assertEquals(listOf(PushChannels.notificationId(45, "gateway:3")), presenter.cancelled)
    }

    @Test
    fun `revoking an older message keeps the newer one of the same collapse key in the shade`() = runBlocking {
        repo.onNotification(message(id = 1, seq = 10, collapseKey = "gateway:3"))
        repo.onNotification(message(id = 2, seq = 11, collapseKey = "gateway:3"))
        repo.onRevoke(listOf(1))
        assertTrue(presenter.cancelled.isEmpty())
        repo.onRevoke(listOf(2))
        assertEquals(1, presenter.cancelled.size)
    }

    @Test
    fun `muted topics land in the inbox but not in the shade, critical and admin notices go through`() = runBlocking {
        store.setTopicMuted("services", true)
        store.setTopicMuted("devices", true)
        repo.onNotification(message(id = 1, seq = 1, topic = "services"))
        repo.onNotification(message(id = 2, seq = 2, topic = "devices", priority = "critical"))
        repo.onNotification(message(id = 3, seq = 3, topic = "admin_notice"))
        assertEquals(listOf(2L, 3L), presenter.shown.map { it.message.id })
        assertEquals(3, inbox.items.value.size)
    }

    @Test
    fun `mute for an hour posts the topic quietly and acks read with the action`() = runBlocking {
        repo.onNotification(message(id = 1, seq = 1, topic = "devices"))
        repo.runAction(1, PushAction("mute_1h", "1 h stumm", PushActionType.MUTE_1H))
        repo.onNotification(message(id = 2, seq = 2, topic = "devices"))
        repo.onNotification(message(id = 3, seq = 3, topic = "services"))
        assertTrue(presenter.shown.first { it.message.id == 2L }.quiet)
        assertFalse(presenter.shown.first { it.message.id == 3L }.quiet)
        assertTrue(acks().contains(listOf(1L) to "read:mute_1h"))
    }

    @Test
    fun `mark read and done send read acks with the action`() = runBlocking {
        repo.onNotification(message(id = 1, seq = 5))
        repo.onNotification(message(id = 2, seq = 6))
        repo.runAction(2, PushAction("done", "Erledigt", PushActionType.DONE))
        repo.markAllRead()
        assertEquals(listOf(6L) to "read:done", acks()[2])
        assertEquals(listOf(5L) to "read", acks()[3])
        assertTrue(inbox.items.value.none { it.isUnread })
    }

    @Test
    fun `a read message replayed after reconnect is not shown again`() = runBlocking {
        ackStatus = 503
        repo.onNotification(message(id = 1, seq = 5))
        repo.markRead(listOf(1))
        repo.onNotification(message(id = 1, seq = 5))
        assertEquals(1, presenter.shown.size)
        assertEquals(PushState.READ, inbox.get(1)!!.state)
    }

    @Test
    fun `inbox refresh replaces the cache and clears notifications read elsewhere`() = runBlocking {
        repo.onNotification(message(id = 1, seq = 5))
        repo.onNotification(message(id = 2, seq = 6))
        inboxBody = """{"ok":true,"unread":1,"items":[
            {"seq":6,"id":2,"topic":"devices","priority":"normal","title":"Title 2","state":"delivered"},
            {"seq":5,"id":1,"topic":"devices","priority":"normal","title":"Title 1","state":"read"}]}"""
        assertTrue(repo.refreshInbox())
        assertEquals(listOf(PushChannels.notificationId(1, null)), presenter.cancelled)
        assertEquals(listOf(true, false), inbox.items.value.map { it.isUnread })
    }

    @Test
    fun `prefs are sent once per change, only after push was switched on`() = runBlocking {
        platform.restricted = true
        assertTrue(repo.syncPrefs())
        assertTrue(repo.syncPrefs())
        val prefs = requests.filter { it.first.startsWith("/api/v1/client/push/prefs") }
        assertEquals(1, prefs.size)
        val body = JsonParser.parseString(prefs[0].second).asJsonObject
        assertTrue(body.get("enabled").asBoolean)
        assertEquals("always", body.get("mode").asString)
        assertTrue(body.get("restricted").asBoolean)

        platform.restricted = false
        repo.syncPrefs()
        assertEquals(2, requests.count { it.first.startsWith("/api/v1/client/push/prefs") })
    }

    @Test
    fun `nothing is reported for a device that never enabled push`() = runBlocking {
        val fresh = testStore(File(dir, "fresh").apply { mkdirs() })
        val r = PushRepository(TestEndpoint(server.url("/").toString()), fresh, InboxCache(File(dir, "i2.json")), presenter, platform)
        assertTrue(r.syncPrefs())
        assertTrue(requests.none { it.first.startsWith("/api/v1/client/push/prefs") })
    }

    @Test
    fun `test message returns its seq`() = runBlocking {
        assertEquals(130L, repo.requestTest().getOrNull())
    }

    @Test
    fun `quiet hours come from GET push prefs and older servers change nothing`() = runBlocking {
        prefsGet = MockResponse().setBody(
            """{"ok":true,"enabled":true,"mode":"always","muted_topics":[],"restricted":false,
               "quiet":{"from":"22:00","to":"07:00","tz":"Europe/Berlin","critical_bypass":false}}""",
        )
        assertTrue(repo.refreshQuiet())
        val known = store.quiet.first()
        assertEquals("07:00", known.hours?.to)
        assertFalse(known.hours!!.criticalBypass)
        assertTrue(requests.any { it.first == "/api/v1/client/push/prefs" })

        // Server without quiet hours (field missing) or without the route: what is known stays.
        prefsGet = MockResponse().setBody("""{"ok":true,"enabled":true}""")
        assertFalse(repo.refreshQuiet())
        prefsGet = MockResponse().setResponseCode(404)
        assertFalse(repo.refreshQuiet())
        assertEquals(known, store.quiet.first())

        // Removed in the portal: none.
        prefsGet = MockResponse().setBody("""{"ok":true,"quiet":null}""")
        assertTrue(repo.refreshQuiet())
        assertEquals(com.gatecontrol.android.notify.model.QuietInfo.NONE, store.quiet.first())
    }

    @Test
    fun `e-mail channel - read with the prefs, one topic changed by PUT email_topics`() = runBlocking {
        // older server: unknown, nothing is sent
        assertFalse(repo.email.value.known)
        assertFalse(repo.setEmailTopic("plugin:gatecontrol-mail:resource_request", false))
        assertTrue(requests.none { it.first.startsWith("/api/v1/client/push/prefs") })

        prefsGet = MockResponse().setBody(
            """{"ok":true,"quiet":null,"email_topics":[{"id":"plugin:gatecontrol-mail:resource_request","label":"Mail","enabled":true}],
               "email_to":"anna@example.com","email_ready":true}""",
        )
        repo.refreshQuiet()
        assertEquals(mapOf("plugin:gatecontrol-mail:resource_request" to true), repo.email.value.topics)
        assertEquals("anna@example.com", repo.email.value.to)

        assertTrue(repo.setEmailTopic("plugin:gatecontrol-mail:resource_request", false))
        val put = requests.last { it.first.startsWith("/api/v1/client/push/prefs") }
        assertEquals("""{"email_topics":[{"id":"plugin:gatecontrol-mail:resource_request","enabled":false}]}""", put.second)
        assertEquals(false, repo.email.value.topics["plugin:gatecontrol-mail:resource_request"])

        // a topic without an e-mail channel is never sent
        val before = requests.size
        assertFalse(repo.setEmailTopic("plugin:gatecontrol-mail:mail", true))
        assertEquals(before, requests.size)
    }

    // ─── Hausalarm (core docs/feature-wlan-guard.md § 3/4) ───────────────

    private fun wlan(id: Long, seq: Long, level: String, priority: String, silent: Boolean = false, ck: String = "wlan:12") =
        message(id = id, seq = seq, topic = "alarm", priority = priority, collapseKey = ck, silent = silent)
            .copy(dataJson = """{"route":"gateways","wlan":{"v":1,"level":"$level","kind":"attack","state":"active","gateway":"Gateway Zuhause"}}""")

    @Test
    fun `alarm high rings on the alarm channel, without break-through when switched off`() = runBlocking {
        repo.onNotification(wlan(1, 10, "high", "critical"))
        assertEquals(PushChannels.ALARM, presenter.shown.last().channel.id)
        store.setAlarmBypass(false)
        assertFalse(store.current().alarmBypass)
        repo.onNotification(wlan(2, 11, "high", "critical", ck = "wlan:13"))
        assertEquals(PushChannels.ALARM_STD, presenter.shown.last().channel.id)
    }

    @Test
    fun `the break-through is on by default`() = runBlocking {
        assertTrue(store.current().alarmBypass)
    }

    @Test
    fun `an update of the same alarm (new seq) replaces it in shade and inbox`() = runBlocking {
        repo.onNotification(wlan(7, 10, "high", "critical"))
        repo.onNotification(wlan(7, 12, "high", "critical").copy(body = "3 von 4 Geräten weg"))
        assertEquals(2, presenter.shown.size)
        assertEquals(presenter.shown[0].id, presenter.shown[1].id)
        assertEquals(1, inbox.items.value.size)
        assertEquals(12L, inbox.get(7)!!.seq)
    }

    @Test
    fun `medium to high - the medium is withdrawn, the high one rings in its place`() = runBlocking {
        repo.onNotification(wlan(1, 10, "medium", "high"))
        assertEquals("push_topic_alarm", presenter.shown.last().channel.id)
        // server order: revoke of the „mittel“ first, then the new „hoch“
        repo.onRevoke(listOf(1))
        repo.onNotification(wlan(2, 12, "high", "critical"))
        val nid = PushChannels.notificationId(2, "wlan:12")
        assertEquals(listOf(nid), presenter.cancelled)
        assertEquals(PushChannels.ALARM, presenter.shown.last().channel.id)
        assertEquals(nid, presenter.shown.last().id)
        assertEquals(listOf(2L), inbox.items.value.map { it.id })
    }

    @Test
    fun `a late revoke of the medium leaves the high alarm in the shade`() = runBlocking {
        repo.onNotification(wlan(1, 10, "medium", "high"))
        repo.onNotification(wlan(2, 12, "high", "critical"))
        repo.onRevoke(listOf(1))
        assertTrue(presenter.cancelled.isEmpty())
        assertEquals(listOf(2L), inbox.items.value.map { it.id })
    }

    @Test
    fun `the all-clear withdraws the alarm and takes its place silently`() = runBlocking {
        repo.onNotification(wlan(2, 12, "high", "critical"))
        repo.onRevoke(listOf(2))
        repo.onNotification(wlan(3, 13, "clear", "info", silent = true))
        val clear = presenter.shown.last()
        assertEquals(3L, clear.message.id)
        assertEquals(PushChannels.INFO, clear.channel.id)
        assertFalse(clear.channel.sound)
        assertEquals(PushChannels.notificationId(2, "wlan:12"), clear.id, "the same notification as the alarm")
        assertEquals(listOf(3L), inbox.items.value.map { it.id })
    }

    @Test
    fun `1 h stumm of a medium alarm never silences the high one`() = runBlocking {
        repo.onNotification(wlan(1, 10, "medium", "high", ck = "wlan:12:sensor"))
        repo.runAction(1, PushAction("mute_1h", "1 h stumm", PushActionType.MUTE_1H))
        repo.onNotification(wlan(2, 11, "medium", "high"))
        repo.onNotification(wlan(3, 12, "high", "critical", ck = "wlan:14"))
        assertTrue(presenter.shown.first { it.message.id == 2L }.quiet)
        assertFalse(presenter.shown.first { it.message.id == 3L }.quiet)
    }

    @Test
    fun `gesehen acknowledges read with the action ack`() = runBlocking {
        repo.onNotification(wlan(2, 12, "high", "critical"))
        repo.runAction(2, PushAction("ack", "Gesehen", PushActionType.ACK))
        assertTrue(acks().contains(listOf(12L) to "read:ack"))
        // again from the detail screen (already read): still sent, the server marks the incident
        repo.runAction(2, PushAction("ack", "Gesehen", PushActionType.ACK))
        assertEquals(2, acks().count { it == (listOf(12L) to "read:ack") })
    }

    @Test
    fun `the topic alarm is reported to the server when switched off`() = runBlocking {
        store.setTopicMuted("alarm", true)
        repo.syncPrefs(force = true)
        val body = requests.last { it.first.startsWith("/api/v1/client/push/prefs") }.second
        assertTrue(body.contains("\"alarm\""), body)
    }

    private suspend fun kept(): Triple<Int, Long?, Int> = Triple(inbox.items.value.size, store.lastSeq(), store.pendingAcks().size)

    /** Two messages and a report the server has not taken. */
    private suspend fun fill() {
        ackStatus = 500
        repo.onNotification(message(id = 1, seq = 5))
        repo.onNotification(message(id = 2, seq = 6))
        store.saveLastSeq(6)
    }

    @Test
    fun `another sign-in at the same server - messages and reports of the former one go`() = runBlocking {
        endpoint.owner = "a"
        repo.bind(endpoint.url)
        fill()
        // the same one again, and one nobody can read: nothing goes
        repo.bind(endpoint.url)
        repo.bind(endpoint.url, null)
        repo.dropFormer("a")
        repo.changed()
        assertEquals(Triple(2, 6L, 2), kept())
        endpoint.owner = "b"
        repo.dropFormer("b")
        assertEquals(Triple(0, null, 0), kept())
        // what the new one got meanwhile is not cleared by the connection or the end of the clean-up
        fill()
        repo.bind(endpoint.url)
        repo.changed()
        assertEquals(Triple(2, 6L, 2), kept())
    }

    @Test
    fun `messages kept by an older version go with the first change`() = runBlocking {
        store.bindServer(endpoint.url)
        fill()
        endpoint.owner = "b"
        repo.dropFormer("b")
        assertEquals(2, inbox.items.value.size, "nobody knows whose they are")
        repo.changed()
        assertEquals(Triple(0, null, 0), kept())
    }

    @Test
    fun `a refused sign-in - the texts go, the reports wait`() = runBlocking {
        fill()
        repo.signedOut()
        assertEquals(Triple(0, 6L, 2), kept())
    }

    @Test
    fun `a list that comes after the change is not stored`() = runBlocking {
        val late = object : PushEndpoint by endpoint {
            var asked = 0
            override fun owner() = if (asked++ == 0) "a" else "b"
        }
        inboxBody = """{"ok":true,"unread":1,"items":[{"seq":6,"id":2,"topic":"devices","priority":"normal","title":"Title 2","state":"delivered"}]}"""
        assertFalse(PushRepository(late, store, inbox, presenter, platform).refreshInbox())
        assertEquals(0, inbox.items.value.size)
    }

    @Test
    fun `the last message of a former connection is neither kept nor shown nor counted`() = runBlocking {
        endpoint.owner = "b"
        repo.bind(endpoint.url)
        ackStatus = 500
        repo.onNotification(message(id = 1, seq = 50), from = "a")
        assertEquals(Triple(0, null, 0), kept())
        assertEquals(0, presenter.shown.size)
        repo.onNotification(message(id = 2, seq = 6), from = "b")
        assertEquals(Triple(1, 6L, 1), kept())
    }

    @Test
    fun `somebody else signs in while a message is taken - nothing of it stays`() = runBlocking {
        endpoint.owner = "a"
        repo.bind(endpoint.url)
        ackStatus = 500
        val during = object : PushPresenter by presenter {
            override fun consume(message: com.gatecontrol.android.notify.model.PushMessage): Boolean = false.also { endpoint.owner = "b" }
        }
        PushRepository(endpoint, store, inbox, during, platform).onNotification(message(id = 1, seq = 5), from = "a")
        assertEquals(Triple(0, null, 0), kept())
        assertEquals(0, presenter.shown.size)
    }
}
