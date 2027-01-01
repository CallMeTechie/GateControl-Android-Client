package com.gatecontrol.android.remotefiles

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.remote.RemoteAccess
import com.gatecontrol.android.remote.RemoteApi
import com.gatecontrol.android.remote.RemoteResult
import com.gatecontrol.android.terminal.TermPhase
import com.gatecontrol.android.terminal.TermSessions
import com.gatecontrol.android.terminal.TermUi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * The one area of the app: a ticket only after the person's yes, the terminal's ticket beside it, transfers that go on when
 * the page closes, the end with the last of them, and what another app may hand over.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteFilesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val server = FakeFilesServer()
    private val api = mockk<RemoteApi>()
    private val terminals = mockk<TermSessions>()
    private val terminal = MutableStateFlow<TermUi?>(null)
    private lateinit var files: RemoteFiles
    private val revision = MutableStateFlow(0L)
    @Volatile private var access: RemoteAccess? = null

    /** Signed out, another server or another account. */
    private fun signIn(a: RemoteAccess?) {
        access = a
        revision.value++
    }
    private val pi = FilesTarget(7, "Debian-Server", confirm = false)

    @Before
    fun setUp() {
        every { api.relayClient() } returns (server.web.url("/").toString() to OkHttpClient())
        coEvery { api.filesTicket(any(), any()) } returns RemoteResult.Ok(FakeFilesServer.REF)
        access = RemoteAccess(server.web.url("/").toString(), "eins")
        every { api.accessRevision } returns revision
        every { api.access() } answers { access }
        every { api.still(any()) } answers { firstArg<RemoteAccess>() == access }
        every { terminals.ui } returns terminal
        every { terminals.filesRef() } returns null
        files = RemoteFiles(app, api, terminals, mockk())
    }

    @After
    fun tearDown() {
        files.end()
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        server.close()
    }

    private fun until(what: String, cond: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            if (cond()) return
            Thread.sleep(10)
        }
        throw AssertionError("timed out: $what ${server.seen}")
    }

    private fun state() = files.session.value!!.state.value
    private fun opened(t: FilesTarget = pi, terminal: Boolean = false, share: List<Uri> = emptyList()) {
        files.open(t, terminal, share)
        until("open") { state().dir != null && !state().busy }
    }

    private fun leave(): Boolean {
        var done: Boolean? = null
        CoroutineScope(Dispatchers.Main).launch { done = files.leave() }
        until("left") { done != null }
        return done!!
    }

    private fun file(name: String, text: String): Uri = Uri.parse("content://beispiel.app/$name").also { u ->
        shadowOf(app.contentResolver).registerInputStreamSupplier(u) { ByteArrayInputStream(text.toByteArray()) }
    }

    @Test
    fun `asked before every session, no is no`() {
        files.open(pi.copy(confirm = true))
        until("asked") { state().asks.isNotEmpty() }
        coVerify(exactly = 0) { api.filesTicket(any(), any()) }
        files.session.value!!.core.answer(state().asks.single().id, null)
        until("declined") { state().declined }
        coVerify(exactly = 0) { api.filesTicket(any(), any()) }
        files.end()

        // an older list did not say it: the plugin does
        coEvery { api.filesTicket(7, false) } returns RemoteResult.Failed("confirm_required", 409)
        files.open(pi)
        until("asked") { state().asks.isNotEmpty() }
        files.session.value!!.core.answer(state().asks.single().id, "yes")
        until("open") { state().dir != null }
        coVerify(exactly = 1) { api.filesTicket(7, true) }
    }

    @Test
    fun `no ticket - said why, not tried again`() {
        coEvery { api.filesTicket(any(), any()) } returns RemoteResult.Failed("code_required", 409)
        files.open(pi)
        until("said") { state().fault != null && !state().opening }
        assertEquals(Fault("code_required", null, plugin = true), state().fault)
        coVerify(exactly = 1) { api.filesTicket(any(), any()) }
        assertTrue(server.seen.isEmpty())
    }

    @Test
    fun `beside the terminal with its ticket, the path goes into its line`() {
        every { terminals.filesRef() } returns FakeFilesServer.REF
        every { terminals.insert(7, any()) } returns true
        opened(terminal = true)
        coVerify(exactly = 0) { api.filesTicket(any(), any()) }
        assertFalse(state().terminal)
        terminal.value = TermUi(7, "Debian-Server", "main", TermPhase.Ready("main", false, false, false))
        until("terminal") { state().terminal }
        assertTrue(files.session.value!!.insertPath(listOf(FEntry(FakeFilesServer.id("a"), "a", "file"))))
        verify { terminals.insert(7, "'/home/demo/a' ") }
        terminal.value = TermUi(8, "Anderes", null, TermPhase.Ready(null, false, false, false))
        until("another device") { !state().terminal }
    }

    @Test
    fun `leaving ends the area, with a transfer only after it`() {
        opened()
        assertTrue(leave())
        until("ended") { files.session.value == null }
        until("bye") { "bye" in server.seen }

        opened()
        server.before = { op, _, r ->
            if (op.startsWith("PUT")) {
                r.body.clone().readAll(server.uploads.values.single().data)
                FakeFilesServer.ok("at" to 5).setHeadersDelay(1, java.util.concurrent.TimeUnit.SECONDS)
            } else {
                null
            }
        }
        files.upload(listOf(file("a.txt", "hallo")), files.session.value!!.core.here())
        until("runs") { server.seen.any { it.startsWith("PUT") } }
        assertTrue(files.work.value)
        assertTrue(leave())
        assertNotNull(files.session.value)
        until("ended after it") { files.session.value == null }
        assertEquals(1, server.seen.count { it == "upload_finish" })
        assertEquals(TransferUi.State.DONE, files.lastRows.single().state)
        assertFalse(files.work.value)
    }

    @Test
    fun `swiped away nothing goes on, an old page does not end the new one`() {
        opened()
        val old = files.pageOpened()
        val new = files.pageOpened()
        files.pageClosed(old)
        assertNotNull(files.session.value)
        files.pageClosed(new)
        assertNull(files.session.value)
    }

    @Test
    fun `another device while something runs is asked`() {
        opened()
        server.before = { op, _, _ -> if (op.startsWith("PUT")) FakeFilesServer.ok("at" to 5).setHeadersDelay(20, java.util.concurrent.TimeUnit.SECONDS) else null }
        files.upload(listOf(file("a.txt", "hallo")), files.session.value!!.core.here())
        until("runs") { server.seen.any { it.startsWith("PUT") } }
        val first = files.session.value
        files.open(FilesTarget(9, "Zweites", false))
        until("asked") { state().asks.isNotEmpty() }
        assertEquals(first, files.session.value)
        first!!.core.answer(state().asks.single().id, "yes")
        until("the other") { state().deviceId == 9L && state().dir != null }
        assertTrue(first.state.value.transfers.none { it.active })
    }

    @Test
    fun `signed out or another account - area, text and transfers are gone at once, the ref goes nowhere`() {
        for (other in listOf(null, RemoteAccess(server.web.url("/").toString(), "zwei"), RemoteAccess("https://anderer.beispiel/", "eins"))) {
            access = RemoteAccess(server.web.url("/").toString(), "eins")
            opened()
            server.before = { op, _, _ -> if (op.startsWith("PUT")) FakeFilesServer.ok("at" to 5).setHeadersDelay(20, java.util.concurrent.TimeUnit.SECONDS) else null }
            files.upload(listOf(file("a.txt", "hallo")), files.session.value!!.core.here())
            until("runs") { server.seen.any { it.startsWith("PUT") } }
            val s = files.session.value!!
            server.seen.clear()
            signIn(other)
            until("ended") { files.session.value == null }
            assertTrue(s.state.value.transfers.none { it.active })
            until("bye") { "bye" in server.seen }
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            // one thing only: the area closes, said where it was and with the sign-in it was made for
            assertEquals(listOf("bye"), server.seen.toList())
            assertEquals("eins", server.requests.last().getHeader("X-API-Token"))
            server.before = { _, _, _ -> null }
        }
    }

    @Test
    fun `the same sign-in saved again changes nothing`() {
        opened()
        val s = files.session.value
        signIn(RemoteAccess(server.web.url("/").toString(), "eins"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(s, files.session.value)
    }

    @Test
    fun `an area of another sign-in is none to go back to, a ticket that comes late is not used`() {
        opened()
        val old = files.session.value
        access = RemoteAccess(server.web.url("/").toString(), "zwei") // not said yet
        files.open(pi)
        assertTrue(files.session.value !== old)
        files.end()

        coEvery { api.filesTicket(any(), any()) } answers {
            access = RemoteAccess("https://anderer.beispiel/", "drei")
            RemoteResult.Ok(FakeFilesServer.REF)
        }
        // what the sessions before still say (their goodbye) may come a moment later
        var before = -1
        while (before != server.seen.size) {
            before = server.seen.size
            Thread.sleep(300)
        }
        server.seen.clear()
        files.open(pi)
        until("said") { files.session.value?.state?.value?.fault != null }
        assertEquals(emptyList<String>(), server.seen.toList())
    }

    private fun root() {
        server.sudo = true
        server.before = { op, _, _ -> if (op == "root_on") FakeFilesServer.ok() else if (op.startsWith("PUT")) FakeFilesServer.ok("at" to 5).setHeadersDelay(100, java.util.concurrent.TimeUnit.SECONDS) else null }
        opened()
        files.front(true)
        files.session.value!!.becomeRoot()
        until("root") { state().root && !state().busy }
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))

    @Test
    fun `administrator behind another app - two minutes, then the role and its transfers end and the page says why`() {
        root()
        // choosing a file takes a while
        files.front(false)
        pass(100_000)
        files.front(true)
        pass(100_000)
        assertTrue(state().root)

        files.upload(listOf(file("a.txt", "hallo")), files.session.value!!.core.here())
        until("runs") { server.seen.any { it.startsWith("PUT") } }
        files.front(false)
        pass(RemoteFiles.ROOT_AWAY_MS + 100)
        assertFalse(state().root)
        val row = state().transfers.single()
        assertEquals(TransferUi.State.FAILED, row.state)
        assertEquals(com.gatecontrol.android.R.string.files_err_root_away, (row.note as Words.Text).id)
        until("told the server") { "root_off" in server.seen }
        val a = state().asks.single() as FilesAsk.Choice
        assertEquals(com.gatecontrol.android.R.string.files_err_root_away, (a.lines.single() as Words.Text).id)
    }

    @Test
    fun `a text of the administrator closes with the role, one with changes stays`() {
        server.files["/home/demo/n.txt"] = "geheim".toByteArray()
        root()
        val s = files.session.value!!
        for (changed in listOf(false, true)) {
            if (changed) {
                s.core.answer(state().asks.single().id, null)
                s.becomeRoot()
                until("root again") { state().root && !state().busy }
            }
            s.viewer.text(FEntry(FakeFilesServer.id("n.txt"), "n.txt", "file", 6))
            until("text") { state().text != null }
            if (changed) s.viewer.typed(state().text!!, "geheim, neu")
            files.front(false)
            pass(RemoteFiles.ROOT_AWAY_MS + 100)
            files.front(true)
            until("said") { !state().root && state().asks.isNotEmpty() }
            assertEquals(changed, state().text != null)
        }
        assertEquals("geheim, neu", state().text!!.live.toString())
    }

    @Test
    fun `no reception when the role ends - said again as soon as the page is in front`() {
        root()
        val before = server.before
        server.before = { op, b, r -> if (op == "root_off") FakeFilesServer.cut() else before(op, b, r) }
        files.front(false)
        pass(RemoteFiles.ROOT_AWAY_MS + 100)
        until("tried") { "root_off" in server.seen }
        assertFalse(state().root)
        // minutes later every try was in vain
        repeat(40) {
            pass(30_000)
            Thread.sleep(5)
        }
        server.seen.clear()
        server.before = before
        pass(120_000)
        assertFalse("root_off" in server.seen)
        files.front(true)
        until("said") { "root_off" in server.seen }
    }

    @Test
    fun `administrator on a phone that slept - over when it wakes, and by Android's clock`() {
        root()
        files.front(false)
        val alarm = shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.single()
        assertTrue(alarm.operation!!.isBroadcast)
        // the time went on, the app's own clock did not
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(RemoteFiles.ROOT_AWAY_MS))
        files.front(true)
        until("over") { !state().root }
        assertTrue(shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.isEmpty())
    }

    @Test
    fun `transfers of the account go on behind another app`() {
        opened()
        server.before = { op, _, _ -> if (op.startsWith("PUT")) FakeFilesServer.ok("at" to 5).setHeadersDelay(100, java.util.concurrent.TimeUnit.SECONDS) else null }
        files.upload(listOf(file("a.txt", "hallo")), files.session.value!!.core.here())
        until("runs") { server.seen.any { it.startsWith("PUT") } }
        files.front(false)
        pass(RemoteFiles.ROOT_AWAY_MS * 2)
        assertTrue(state().transferring)
    }

    /** A place of another app: the list breaks off in the middle. */
    class BrokenPlace : android.content.ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): android.database.Cursor =
            object : android.database.MatrixCursor(projection) {
                override fun getString(column: Int): String = throw IllegalStateException("Couldn't read row 0, col 0 from CursorWindow")
            }.apply { addRow(projection!!.map { "a" }) }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    @Test
    fun `a folder whose list breaks off is said, the app lives on`() {
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("kaputt.beispiel", BrokenPlace())
        opened()
        files.uploadFolder(android.provider.DocumentsContract.buildTreeDocumentUri("kaputt.beispiel", "top"), files.session.value!!.core.here())
        until("said") { state().asks.isNotEmpty() }
        assertEquals(com.gatecontrol.android.R.string.files_err_phone_folder, ((state().asks.single() as FilesAsk.Choice).lines.single() as Words.Text).id)
        assertFalse("upload" in server.seen)
        until("done") { !files.work.value }
    }

    @Test
    fun `stopping from the notification needs the phone unlocked`() = assertTrue(FilesService.stopAction(app, "Abbrechen").isAuthenticationRequired)

    @Test
    fun `another device while a text is not saved is asked`() {
        server.files["/home/demo/n.txt"] = "alt".toByteArray()
        opened()
        val s = files.session.value!!
        s.viewer.text(FEntry(FakeFilesServer.id("n.txt"), "n.txt", "file", 3))
        until("text") { state().text != null }
        s.viewer.typed(state().text!!, "neu")
        files.open(FilesTarget(9, "Zweites", false))
        until("asked") { state().asks.isNotEmpty() }
        s.core.answer(state().asks.single().id, null)
        until("answered") { state().asks.isEmpty() }
        assertEquals(s, files.session.value)
        assertEquals("neu", state().text!!.live.toString())
    }

    @Test
    fun `shared files - only of other apps, only after the button, no name that is a path`() {
        val good = file("x", "hallo")
        opened(share = listOf(Uri.parse("file:///data/data/${app.packageName}/files/geheim"), Uri.parse("content://${app.packageName}.provider/x"), Uri.parse("content://${app.packageName}.drive.documents/x"), good))
        assertEquals(1, state().share!!.count)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertFalse("upload" in server.seen)
        files.uploadShared()
        until("there") { server.files.isNotEmpty() }
        // the other app gave no name
        assertEquals(setOf("/home/demo/" + app.getString(com.gatecontrol.android.R.string.files_share_unnamed)), server.files.keys.toSet())
        assertNull(state().share)
    }
}
