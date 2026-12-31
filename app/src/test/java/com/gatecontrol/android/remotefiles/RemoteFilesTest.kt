package com.gatecontrol.android.remotefiles

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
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
    private val pi = FilesTarget(7, "Debian-Server", confirm = false)

    @Before
    fun setUp() {
        every { api.relayClient() } returns (server.web.url("/").toString() to OkHttpClient())
        coEvery { api.filesTicket(any(), any()) } returns RemoteResult.Ok(FakeFilesServer.REF)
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
