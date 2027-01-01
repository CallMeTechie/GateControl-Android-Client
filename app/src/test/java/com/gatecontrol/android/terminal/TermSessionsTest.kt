package com.gatecontrol.android.terminal

import android.app.Application
import android.os.Looper
import com.gatecontrol.android.remote.RemoteApi
import com.gatecontrol.android.remote.RemoteResult
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * The one session against a test server speaking `gc-term.v1`: the subprotocol with the token (never in the URL),
 * `hello` with the size, `ready`, the terminal's bytes into the emulator, input out, a lost socket reconnecting
 * with a new token after 1 s, and `shell_refused` ending for good (no further token).
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], application = Application::class)
class TermSessionsTest {
    private val server = MockWebServer()
    private val api = mockk<RemoteApi>()
    private val received = CopyOnWriteArrayList<String>()
    private val serverSocket = AtomicReference<WebSocket?>()
    private val ref = "R".repeat(43)
    private val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    @Volatile private var access = com.gatecontrol.android.remote.RemoteAccess("https://eins.beispiel/", "eins")
    private var tokens = 0
    /** What the test server answers to `hello`. */
    @Volatile private var onHello: (WebSocket) -> Unit = { it.send("""{"t":"ready","tmux":{"available":true,"session":"tmux"},"recording":true,"mode":"control"}""") }

    private val client = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) = Unit
        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onSessionFinished(finishedSession: TerminalSession) = Unit
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) = Unit
        override fun onPasteTextFromClipboard(session: TerminalSession?) = Unit
        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) = Unit
        override fun logWarn(tag: String?, message: String?) = Unit
        override fun logInfo(tag: String?, message: String?) = Unit
        override fun logDebug(tag: String?, message: String?) = Unit
        override fun logVerbose(tag: String?, message: String?) = Unit
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
        override fun logStackTrace(tag: String?, e: Exception?) = Unit
    }

    private fun upgrade() = MockResponse().setHeader("Sec-WebSocket-Protocol", TermProtocol.PROTOCOL).withWebSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            serverSocket.set(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received += text
            if (text.contains("\"hello\"")) onHello(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            received += "bin:" + bytes.utf8()
        }
    })

    @Before
    fun setUp() {
        repeat(4) { server.enqueue(upgrade()) }
        server.start()
        coEvery { api.termToken(ref) } answers {
            tokens++
            RemoteResult.Ok(TermToken("T$tokens".padEnd(43, 'x'), "/api/v1/remote/ssh-tunnel"))
        }
        every { api.accessRevision } returns revision
        every { api.access() } answers { access }
        every { api.still(any()) } answers { firstArg<com.gatecontrol.android.remote.RemoteAccess>() == access }
        every { api.relayClient() } returns (server.url("/").toString() to OkHttpClient())
    }

    private val created = mutableListOf<TermSessions>()

    private fun sessions() = TermSessions(api).also { created += it }

    @After
    fun tearDown() {
        created.forEach { it.disconnect() }
        serverSocket.get()?.close(1000, null)
        repeat(25) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        server.shutdown()
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        repeat(300) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(20)
        }
        throw AssertionError("timed out: $what")
    }

    private fun screen(s: TerminalSession) = s.emulator.screen.transcriptText

    @Test
    fun `connect, ready, output, input, reconnect with a new token, shell_refused ends`() {
        val sessions = sessions()
        sessions.start(TermTicket(ref, 0L, true, "tmux", 2, "pi-werkstatt"), "pi-werkstatt", access)
        val term = sessions.terminal(client)!!
        term.updateSize(80, 24, 10, 20)

        waitFor("ready") { sessions.ui.value?.phase is TermPhase.Ready }
        val first = server.takeRequest()
        assertEquals("/api/v1/remote/ssh-tunnel", first.path)
        assertEquals("gc-term.v1, token.T1".padEnd("gc-term.v1, token.".length + 43, 'x'), first.getHeader("Sec-WebSocket-Protocol"))
        assertEquals("""{"t":"hello","cols":80,"rows":24,"term":"xterm-256color"}""", received.first())
        assertTrue((sessions.ui.value!!.phase as TermPhase.Ready).recording)

        // output into the emulator, input out as binary
        serverSocket.get()!!.send("pi@pi-werkstatt:~ $ ".encodeUtf8())
        waitFor("output") { screen(term).contains("pi@pi-werkstatt") }
        term.write("ls\r")
        waitFor("input") { received.contains("bin:ls\r") }

        // a resize goes out at once
        term.updateSize(60, 20, 10, 20)
        waitFor("resize") { received.contains("""{"t":"resize","cols":60,"rows":20}""") }

        // lost without exit: reconnect after 1 s with a new token and a new hello
        received.clear()
        serverSocket.get()!!.close(1001, null)
        waitFor("reconnecting") { sessions.ui.value?.phase is TermPhase.Reconnecting }
        assertEquals(1, (sessions.ui.value!!.phase as TermPhase.Reconnecting).attempt)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100))
        waitFor("ready again") { sessions.ui.value?.phase is TermPhase.Ready && received.any { it.contains("hello") } }
        assertEquals(2, tokens)
        assertEquals("""{"t":"hello","cols":60,"rows":20,"term":"xterm-256color"}""", received.first { it.contains("hello") })

        // a refused shell: for good (design question 9), no further token
        onHello = { it.send("""{"t":"error","code":"shell_refused"}"""); it.close(1000, null) }
        serverSocket.get()!!.close(1001, null)
        waitFor("reconnecting again") { sessions.ui.value?.phase is TermPhase.Reconnecting }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100))
        waitFor("failed") { sessions.ui.value?.phase is TermPhase.Failed }
        assertEquals(TermPhase.Failed("shell_refused", TermProtocol.Verdict.FINAL), sessions.ui.value!!.phase)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        coVerify(exactly = 3) { api.termToken(ref) }

        sessions.disconnect()
        assertEquals(null, sessions.ui.value)
    }

    @Test
    fun `an expired ticket goes back to the list, a host key is asked and answered`() {
        coEvery { api.termToken(ref) } returns RemoteResult.Failed("not_found", 404)
        val sessions = sessions()
        sessions.start(TermTicket(ref, 0L, false, null, 2, "pi"), "pi", access)
        sessions.terminal(client)!!.updateSize(80, 24, 10, 20)
        waitFor("expired") { sessions.ui.value?.phase is TermPhase.Failed }
        assertEquals(TermProtocol.Verdict.EXPIRED, (sessions.ui.value!!.phase as TermPhase.Failed).verdict)

        coEvery { api.termToken(ref) } returns RemoteResult.Ok(TermToken("K".repeat(43), "/api/v1/remote/ssh-tunnel"))
        onHello = { it.send("""{"t":"hostkey","hostKey":{"alg":"ssh-ed25519","sha256":"q7Xv2mL0cR9sT4bN8kW1zE5yH3gJ6uA0pD2fK9iO7lM"}}""") }
        val again = sessions()
        again.start(TermTicket(ref, 0L, false, null, 2, "pi"), "pi", access)
        again.terminal(client)!!.updateSize(80, 24, 10, 20)
        waitFor("host key") { again.ui.value?.phase is TermPhase.HostKey }
        again.answerHostKey(false)
        waitFor("distrust") { received.contains("""{"t":"distrust"}""") || again.ui.value?.phase is TermPhase.Failed }
        assertEquals(TermPhase.Failed("host_key_rejected", TermProtocol.Verdict.FINAL), again.ui.value!!.phase)
    }

    @Test
    fun `back in the app - the old picture is called old, nothing typed is sent, a ready that never comes ends the attempt`() {
        val sessions = sessions()
        sessions.start(TermTicket(ref, 0L, false, "tmux", 2, "pi-werkstatt"), "pi-werkstatt", access)
        val term = sessions.terminal(client)!!
        term.updateSize(80, 24, 10, 20)
        assertEquals("the first time there is no picture", TermPhase.Connecting(0, again = false), sessions.ui.value!!.phase)
        waitFor("ready") { sessions.ui.value?.phase is TermPhase.Ready }
        serverSocket.get()!!.send("12:34 Probetext".encodeUtf8())
        waitFor("output") { screen(term).contains("Probetext") }

        // lost in the background; the server accepts the next connection, but the device says nothing more
        onHello = { }
        serverSocket.get()!!.close(1001, null)
        waitFor("reconnecting") { sessions.ui.value?.phase is TermPhase.Reconnecting }
        received.clear()
        sessions.onForeground()
        waitFor("hello") { received.any { it.contains("hello") } }
        assertEquals(TermPhase.Connecting(0, again = true), sessions.ui.value!!.phase)
        assertTrue("the picture from before", screen(term).contains("Probetext"))
        term.write("rm x\r")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        Thread.sleep(200)
        assertTrue(received.toString(), received.none { it.startsWith("bin:") })

        // pings are answered all the time
        pass(45)
        waitFor("given up, the next attempt") { sessions.ui.value?.phase.let { it is TermPhase.Reconnecting || (it is TermPhase.Connecting && it.attempt > 0) } }
        onHello = { it.send("""{"t":"ready","tmux":{"available":true,"session":"tmux"},"mode":"control"}""") }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100))
        waitFor("ready again") { sessions.ui.value?.phase is TermPhase.Ready }
        term.write("ls\r")
        waitFor("input") { received.contains("bin:ls\r") }
    }

    /** [seconds] pass; the server answers the pings meanwhile, as it does while it connects to the device. */
    private fun pass(seconds: Int) = repeat(seconds / 5) {
        serverSocket.get()?.send("""{"t":"pong"}""")
        Thread.sleep(30)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
    }

    @Test
    fun `the time to compare the fingerprint is not taken from the connection`() {
        onHello = { it.send("""{"t":"hostkey","hostKey":{"alg":"ssh-ed25519","sha256":"${"A".repeat(43)}"}}""") }
        val sessions = sessions()
        sessions.start(TermTicket(ref, 0L, false, null, 2, "pi-werkstatt"), "pi-werkstatt", access)
        sessions.terminal(client)!!.updateSize(80, 24, 10, 20)
        waitFor("question") { sessions.ui.value?.phase is TermPhase.HostKey }
        pass(55)
        assertTrue("still asked", sessions.ui.value?.phase is TermPhase.HostKey)
        sessions.answerHostKey(true)
        // from the answer on it counts anew
        pass(30)
        assertEquals(TermPhase.Connecting(0), sessions.ui.value?.phase)
        serverSocket.get()!!.send("""{"t":"ready","mode":"control"}""")
        waitFor("ready") { sessions.ui.value?.phase is TermPhase.Ready }
        pass(60)
        assertTrue("connected it does not count any more", sessions.ui.value?.phase is TermPhase.Ready)
        assertEquals(1, tokens)
    }

    @Test
    fun `a server that takes the connection and never answers it ends the attempt as well`() {
        val silent = MockWebServer().apply { dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE)
        } }
        silent.start()
        every { api.relayClient() } returns (silent.url("/").toString() to OkHttpClient())
        val sessions = sessions()
        sessions.start(TermTicket(ref, 0L, false, null, 2, "pi-werkstatt"), "pi-werkstatt", access)
        sessions.terminal(client)!!.updateSize(80, 24, 10, 20)
        waitFor("token") { tokens == 1 }
        pass(45)
        waitFor("the next attempt") { sessions.ui.value?.phase.let { it is TermPhase.Reconnecting || (it is TermPhase.Connecting && it.attempt > 0) } }
        sessions.disconnect()
        silent.shutdown()
    }

    @Test
    fun `a device that never answers - a few attempts, then not reachable and no more by itself`() {
        repeat(6) { server.enqueue(upgrade()) }
        onHello = { }
        val sessions = sessions()
        sessions.start(TermTicket(ref, 0L, false, null, 2, "pi-werkstatt"), "pi-werkstatt", access)
        sessions.terminal(client)!!.updateSize(80, 24, 10, 20)
        repeat(60) { if (sessions.ui.value?.phase != TermPhase.Offline) pass(10) }
        assertEquals(TermPhase.Offline, sessions.ui.value?.phase)
        assertEquals("the first and five more", 6, tokens)
        pass(120)
        assertEquals(6, tokens)
        // by hand it goes on
        onHello = { it.send("""{"t":"ready","mode":"control"}""") }
        sessions.reconnectNow()
        waitFor("ready") { sessions.ui.value?.phase is TermPhase.Ready }
    }

    @Test
    fun `open a window - after ready tmux shows it, a reconnect does not switch again`() {
        val sessions = sessions()
        sessions.start(TermTicket(ref, 0L, false, "tmux", 2, "pi"), "pi", access, window = 2)
        sessions.terminal(client)!!.updateSize(80, 24, 10, 20)
        waitFor("window") { received.contains("bin:\u00022") }

        received.clear()
        serverSocket.get()!!.close(1001, null)
        waitFor("reconnecting") { sessions.ui.value?.phase is TermPhase.Reconnecting }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100))
        waitFor("ready again") { sessions.ui.value?.phase is TermPhase.Ready && received.any { it.contains("hello") } }
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue(received.none { it.startsWith("bin:") })
    }

    @Test
    fun `another account or server ends the session, its ref goes nowhere`() {
        val s = sessions()
        s.start(TermTicket(ref, Long.MAX_VALUE, false, "tmux", 2, "appserver"), "appserver", access)
        s.terminal(client)!!.updateSize(80, 24, 10, 20)
        waitFor("ready") { s.ui.value?.phase is TermPhase.Ready }
        assertEquals(1, tokens)
        access = com.gatecontrol.android.remote.RemoteAccess("https://zwei.beispiel/", "zwei")
        revision.value++
        waitFor("ended") { s.ui.value == null }
        s.reconnectNow()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertEquals(1, tokens)

        // changed between two attempts, before anybody said so
        s.start(TermTicket(ref, Long.MAX_VALUE, false, "tmux", 2, "appserver"), "appserver", access)
        access = com.gatecontrol.android.remote.RemoteAccess("https://drei.beispiel/", "drei")
        s.terminal(client)?.updateSize(80, 24, 10, 20)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertEquals(1, tokens)
        assertEquals(null, s.ui.value)
    }

    @Test
    fun `a ticket asked for before the change does not start`() {
        val s = sessions()
        val before = access
        access = com.gatecontrol.android.remote.RemoteAccess("https://zwei.beispiel/", "zwei")
        org.junit.Assert.assertFalse(s.start(TermTicket(ref, Long.MAX_VALUE, false, "tmux", 2, "appserver"), "appserver", before))
        assertEquals(null, s.ui.value)
        assertEquals(null, s.terminal(client))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertEquals(0, tokens)
    }
}
