package com.gatecontrol.android.remotefiles

import com.gatecontrol.android.R
import com.gatecontrol.android.remotefiles.FakeFilesServer.Companion.cut
import com.gatecontrol.android.remotefiles.FakeFilesServer.Companion.id
import com.gatecontrol.android.remotefiles.FakeFilesServer.Companion.ok
import com.gatecontrol.android.remotefiles.FakeFilesServer.Companion.refuse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The file area against a server of the test: parts and going on, stopping, downloads that only count when they are whole,
 * the codes and what they end, saving a text, „Als Administrator“. One thread stands for the main thread of the app.
 */
class FilesAreaTest {
    private val server = FakeFilesServer()
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(thread + Job())

    private class Saved(override var name: String) : FilesStore.Pending {
        val out = ByteArrayOutputStream()
        var state = "pending"
        override val uri = "content://downloads/1"
        override fun open(): OutputStream = out
        override fun publish(): Boolean { state = "there"; return true }
        override fun discard() { state = "gone" }
        override fun toString() = "$name $state ${out.size()}"
    }

    private class Store : FilesStore {
        val all = CopyOnWriteArrayList<Saved>()
        var full = false
        var room = Long.MAX_VALUE
        override fun room() = room
        override fun create(name: String): FilesStore.Pending {
            val s = object : FilesStore.Pending by Saved(name).also({ all += it }) {}
            if (!full) return s
            return object : FilesStore.Pending by s {
                override fun open() = object : OutputStream() {
                    override fun write(b: Int) = throw IOException("write failed: ENOSPC (No space left on device)")
                }
            }
        }
    }

    private class Bytes(override val name: String, val data: ByteArray, val says: Long = data.size.toLong()) : FilesSource {
        val opened = AtomicInteger()
        override fun size() = says
        override fun open() = ByteArrayInputStream(data).also { opened.incrementAndGet() }
    }

    private val store = Store()
    private val tickets = CopyOnWriteArrayList<String>()
    private var typed: String? = null

    private fun core(link: FilesLink? = server.link()) = FilesCore(7, "Debian-Server", link, scope) { Locale.GERMAN }

    private fun session(link: FilesLink? = server.link(), ticket: suspend () -> FilesLink? = { tickets += "t"; server.link() }) =
        FilesSession(core(link), store, ticket, terminal = { typed = it; true }, pictures = { _, _ -> null })

    private suspend fun <T> on(block: suspend () -> T): T = withContext(thread) { block() }

    private suspend fun until(what: String, cond: suspend () -> Boolean) {
        withTimeoutOrNull(25_000) { while (!on { cond() }) delay(15) } ?: throw AssertionError("timed out: $what, seen ${server.seen}")
    }

    private suspend fun opened(s: FilesSession = session()): FilesSession {
        on { s.begin() }
        until("open") { s.state.value.dir != null && !s.state.value.busy }
        return s
    }

    /** Waits for the next question and answers it. */
    private suspend inline fun <reified T : FilesAsk> FilesSession.reply(value: Any?): T {
        until("question ${T::class.simpleName}") { state.value.asks.firstOrNull() is T }
        val a = state.value.asks.first() as T
        on { core.answer(a.id, value) }
        until("answered") { state.value.asks.none { it.id == a.id } }
        return a
    }

    private suspend fun FilesSession.idle() = until("transfers") { state.value.transfers.isNotEmpty() && !state.value.transferring }
    private suspend fun FilesSession.send(vararg f: FilesSource, folders: List<String> = emptyList()) = on { transfers.add(f.map { UpItem(it, folders) }, core.here()) }
    private fun FilesSession.row() = state.value.transfers.single()
    private fun Words.id() = (this as? Words.Text)?.id ?: (this as? Words.Count)?.id

    @AfterEach
    fun tearDown() {
        scope.cancel()
        thread.close()
        server.close()
    }

    // ─── The line ───

    @Test
    fun `the ref is only in its header, never in an address, a body or a text`() = runBlocking {
        val s = opened()
        server.files["/home/demo/a.bin"] = ByteArray(10)
        s.send(Bytes("neu.txt", "hallo".toByteArray()))
        s.idle()
        on { s.transfers.download(FEntry(id("a.bin"), "a.bin", "file", 10)) }
        until("download") { s.state.value.transfers.size == 2 && !s.state.value.transferring }
        assertTrue(server.requests.size > 5)
        server.requests.forEach { r ->
            assertEquals(FakeFilesServer.REF, r.getHeader("X-GC-Remote-Ref"))
            assertNull(r.getHeader("Cookie"))
            assertFalse(r.path!!.contains("QQQ"))
        }
        assertFalse(server.bodies.toString().contains("QQQ"))
        assertFalse(server.link().toString().contains("QQQ"))
        assertFalse(s.state.value.toString().contains("QQQ"))
    }

    @Test
    fun `the header of the ref never reaches a log`() =
        assertTrue(com.gatecontrol.android.network.ApiClientProvider.SENSITIVE_HEADERS.contains(FilesLink.HEADER))

    @Test
    fun `the goodbye to the server of before is not laid to the sign-in of now`() = runBlocking {
        val monitor = com.gatecontrol.android.network.MachineBindingMonitor()
        server.before = { _, _, _ -> refuse(403, "binding_mismatch") }
        val url = server.web.url("/").toString()
        val link = FilesLink(url, okhttp3.OkHttpClient.Builder().addInterceptor(monitor).build(), FakeFilesServer.REF, still = { false }, access = com.gatecontrol.android.remote.RemoteAccess(url, "alt"))
        link.bye()
        assertEquals("alt", server.requests.single().getHeader("X-API-Token"))
        assertNull(monitor.error.value)
        // any other request is still watched
        val now = FilesLink(url, okhttp3.OkHttpClient.Builder().addInterceptor(monitor).build(), FakeFilesServer.REF)
        try { now.act("list", false, json()) } catch (_: FilesFault) { }
        assertEquals(com.gatecontrol.android.network.MachineBindingError.MISMATCH, monitor.error.value)
    }

    @Test
    fun `refusals are told apart`() {
        fun f(status: Int, body: String?) = FilesLink.fault(status, body?.let { com.google.gson.JsonParser.parseString(it).asJsonObject }).code
        assertEquals("ended", f(410, """{"ok":false,"error":"ended"}"""))
        assertEquals("device_disabled", f(503, """{"ok":false,"error":"device_disabled"}"""))
        assertEquals("account_disabled", f(503, """{"ok":false,"code":"account_disabled","error":"Dein Konto ist gesperrt."}"""))
        assertEquals("offline", f(503, null))
        assertEquals("offline", f(502, null))
        assertEquals("closed", f(502, """{"ok":false,"error":"closed"}"""))
        assertEquals("unavailable", f(404, """{"error":"Not found"}"""))
        assertEquals("not_found", f(404, """{"ok":false,"error":"not_found"}"""))
        assertEquals("unauthorized", f(401, """{"ok":false,"error":"Invalid token"}"""))
        assertEquals("not_allowed", f(403, """{"ok":false,"error":"token_required"}"""))
        assertEquals("not_allowed", f(403, """{"ok":false,"error":"Machine binding mismatch"}"""))
        assertEquals("denied", f(403, """{"ok":false,"error":"denied"}"""))
        assertEquals("busy", f(429, null))
        assertEquals("other", f(302, null))
        assertEquals(3, FilesLink.fault(403, com.google.gson.JsonParser.parseString("""{"ok":false,"error":"password_wrong","left":3}""").asJsonObject).left)
    }

    @Test
    fun `no redirect is followed, the ref would go along`() = runBlocking {
        val other = okhttp3.mockwebserver.MockWebServer()
        other.start()
        server.before = { op, _, _ -> if (op == "list") MockResponse().setResponseCode(307).setHeader("Location", other.url("/x")) else null }
        val s = session()
        on { s.begin() }
        until("fault") { s.state.value.fault != null }
        assertEquals(0, other.requestCount)
        other.shutdown()
    }

    // ─── Uploads ───

    @Test
    fun `an upload goes in growing parts, in turn, and is there only at the end`() = runBlocking {
        val s = opened()
        val data = ByteArray(5 * 1024 * 1024) { (it * 7).toByte() }
        val f = Bytes("bild.png", data)
        s.send(f)
        s.idle()
        assertEquals(TransferUi.State.DONE, s.row().state)
        assertArrayEquals(data, server.files["/home/demo/bild.png"])
        assertEquals(listOf("PUT 0+1048576", "PUT 1048576+2097152", "PUT 3145728+2097152"), server.seen.filter { it.startsWith("PUT") })
        assertEquals(1, f.opened.get())
        until("shown") { s.state.value.entries.any { it.name == "bild.png" } }
    }

    @Test
    fun `a line that breaks off - the same part again, smaller, in the same upload`() = runBlocking {
        val s = opened()
        val data = ByteArray(3 * 1024 * 1024) { (it * 3).toByte() }
        val broken = AtomicInteger()
        server.before = { op, _, _ -> if (op.startsWith("PUT 1048576") && broken.incrementAndGet() <= 2) if (broken.get() == 1) cut() else MockResponse().setResponseCode(502) else null }
        s.send(Bytes("a.bin", data))
        until("says so") { s.state.value.transfers.firstOrNull()?.note?.id() == R.string.files_up_again }
        s.idle()
        assertArrayEquals(data, server.files["/home/demo/a.bin"])
        assertEquals(listOf("PUT 0+1048576", "PUT 1048576+2097152", "PUT 1048576+1048576", "PUT 1048576+524288"), server.seen.filter { it.startsWith("PUT") }.take(4))
        assertEquals(1, server.seen.count { it == "upload" })
    }

    @Test
    fun `a lost answer - the server says where it stands`() = runBlocking {
        val s = opened()
        val data = ByteArray(2 * 1024 * 1024 + 5) { it.toByte() }
        val lost = AtomicInteger()
        server.before = { op, _, r ->
            if (op.startsWith("PUT 0+") && lost.incrementAndGet() == 1) {
                r.body.clone().readAll(server.uploads.values.single().data) // it arrived, only the answer did not
                cut()
            } else {
                null
            }
        }
        s.send(Bytes("a.bin", data))
        s.idle()
        assertArrayEquals(data, server.files["/home/demo/a.bin"])
        assertEquals(1, server.seen.count { it == "upload" })
    }

    @Test
    fun `the last answer lost - looked for, not sent again`() = runBlocking {
        val s = opened()
        val n = AtomicInteger()
        server.before = { op, _, _ ->
            if (op == "upload_finish" && n.incrementAndGet() == 1) {
                val u = server.uploads.values.single()
                server.files["/home/demo/" + u.name] = u.data.readByteArray()
                server.uploads.clear()
                cut()
            } else {
                null
            }
        }
        s.send(Bytes("a.txt", "hallo".toByteArray()))
        s.idle()
        assertEquals(TransferUi.State.DONE, s.row().state)
        assertEquals(1, server.seen.count { it.startsWith("PUT") })
    }

    @Test
    fun `an upload the server has forgotten begins anew, once`() = runBlocking {
        val s = opened()
        val n = AtomicInteger()
        server.before = { op, _, _ -> if (op.startsWith("PUT") && n.incrementAndGet() == 1) refuse(404, "not_found") else null }
        s.send(Bytes("a.txt", "hallo".toByteArray()))
        s.idle()
        assertEquals("hallo", String(server.files["/home/demo/a.txt"]!!))
        assertEquals(2, server.seen.count { it == "upload" })
    }

    @Test
    fun `stopped - nothing goes on, its part is taken away`() = runBlocking {
        val s = opened()
        server.before = { op, _, _ -> if (op.startsWith("PUT")) ok("at" to 1).setHeadersDelay(20, TimeUnit.SECONDS) else null }
        s.send(Bytes("a.bin", ByteArray(100)), Bytes("b.bin", ByteArray(100)))
        until("runs") { server.seen.any { it.startsWith("PUT") } }
        on { s.transfers.stopAll() }
        until("taken away") { "upload_cancel" in server.seen }
        assertTrue(s.state.value.transfers.all { it.state == TransferUi.State.STOPPED })
        assertEquals(1, server.seen.count { it == "upload" })
        assertNull(server.files["/home/demo/a.bin"])
    }

    @Test
    fun `a taken name is asked, for all the others too`() = runBlocking {
        listOf("a.txt", "b.txt", "c.txt").forEach { server.files["/home/demo/$it"] = "alt".toByteArray() }
        val s = opened()
        s.send(Bytes("a.txt", "neu".toByteArray()), Bytes("b.txt", "neu".toByteArray()), Bytes("c.txt", "neu".toByteArray()))
        assertEquals("a.txt", s.reply<FilesAsk.Taken>(TakenAnswer("skip", false)).name)
        assertTrue(s.reply<FilesAsk.Taken>(TakenAnswer("both", true)).many)
        s.idle()
        assertEquals(listOf("alt", "alt", "neu", "alt", "neu"), listOf("a.txt", "b.txt", "b (1).txt", "c.txt", "c (1).txt").map { String(server.files["/home/demo/$it"]!!) })
    }

    @Test
    fun `folders are made once, a bad name stays here`() = runBlocking {
        val s = opened()
        on { s.transfers.add(listOf(UpItem(Bytes("1", ByteArray(1)), listOf("fotos", "alt")), UpItem(Bytes("2", ByteArray(1)), listOf("fotos", "alt")), UpItem(null, listOf("leer")), UpItem(Bytes("x/y", ByteArray(1)))), s.core.here()) }
        s.idle()
        assertEquals(2, server.seen.count { it == "folders" })
        assertNotNull(server.files["/home/demo/fotos/alt/2"])
        assertTrue("/home/demo/leer" in server.folders)
        assertEquals(R.string.files_err_phone_name, s.state.value.transfers.single { it.state == TransferUi.State.FAILED }.note!!.id())
    }

    @Test
    fun `a file that is shorter or longer than it said is not finished`() = runBlocking {
        val s = opened()
        s.send(Bytes("kurz", ByteArray(5), says = 9), Bytes("lang", ByteArray(9), says = 5))
        s.idle()
        assertTrue(s.state.value.transfers.all { it.state == TransferUi.State.FAILED && it.note!!.id() == R.string.files_err_phone_changed })
        assertEquals(0, server.seen.count { it == "upload_finish" })
        until("taken away") { server.seen.count { it == "upload_cancel" } == 2 }
    }

    @Test
    fun `a source that never answers - stopped, it is closed and the others go on`() = runBlocking {
        val s = opened()
        val closed = java.util.concurrent.CountDownLatch(1)
        val hangs = object : FilesSource {
            override val name = "haengt.bin"
            override fun size() = 10L
            override fun open() = object : java.io.InputStream() {
                // an app that hears nothing, also no interrupt
                override fun read(): Int {
                    while (true) try { Thread.sleep(60_000) } catch (_: InterruptedException) { }
                }
                override fun close() = closed.countDown()
            }
        }
        s.send(hangs, Bytes("b.txt", "hallo".toByteArray()))
        until("hangs") { server.seen.any { it == "upload" } }
        delay(300)
        on { s.transfers.stop(s.state.value.transfers.first { it.name == "haengt.bin" }.id) }
        until("the other") { server.files["/home/demo/b.txt"] != null }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        s.idle()
        assertEquals(TransferUi.State.STOPPED, s.state.value.transfers.single { it.name == "haengt.bin" }.state)
    }

    @Test
    fun `many that hang take no thread from the rest of the app`() {
        val stop = java.util.concurrent.CountDownLatch(1)
        val hung = List(80) { scope.launch { onPhone("phone_read", 60_000, foreign = true) { while (stop.count > 0) try { stop.await() } catch (_: InterruptedException) { } } } }
        Thread.sleep(500)
        hung.forEach { it.cancel() }
        // the threads all of the app shares are free, and so is the phone's own storage
        val shared = java.util.concurrent.CountDownLatch(1)
        val own = java.util.concurrent.CountDownLatch(1)
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { shared.countDown() }
        scope.launch { onPhone("phone_write", 30_000) { own.countDown() } }
        try {
            assertTrue(shared.await(3, TimeUnit.SECONDS))
            assertTrue(own.await(3, TimeUnit.SECONDS))
        } finally {
            stop.countDown()
        }
    }

    // ─── Downloads ───

    @Test
    fun `no room - said before the first byte, an endless file ends at what fits`() = runBlocking {
        server.files["/home/demo/a.bin"] = ByteArray(300_000)
        store.room = 200_000
        val s = opened()
        on { s.transfers.download(FEntry(id("a.bin"), "a.bin", "file", 300_000)) }
        s.idle()
        assertEquals(R.string.files_err_phone_space, s.row().note!!.id())
        assertFalse("download" in server.seen)
        assertTrue(store.all.isEmpty())

        // nobody says how much it is
        on { s.transfers.clear() }
        server.length = false
        on { s.transfers.download(FEntry(id("a.bin"), "a.bin", "link", link = FLink("/proc/x", "file"))) }
        s.idle()
        assertEquals(R.string.files_err_phone_space, s.row().note!!.id())
        assertEquals("gone", store.all.single().state)
        assertTrue(store.all.single().out.size() <= 200_000)
    }

    @Test
    fun `an answer that is far too large is refused, the app lives on`() = runBlocking {
        for (chunked in listOf(false, true)) {
            val huge = "{\"ok\":true,\"x\":\"" + "a".repeat(FilesLink.MAX_JSON) + "\"}"
            server.before = { op, _, _ -> if (op == "list") MockResponse().apply { if (chunked) setChunkedBody(huge, 60_000) else setBody(huge) } else null }
            val s = session()
            on { s.begin() }
            until("said") { s.state.value.fault != null }
            assertEquals("payload_too_large", s.state.value.fault!!.code)
        }
    }

    @Test
    fun `a download is there when every byte came`() = runBlocking {
        val data = ByteArray(300_000) { (it * 5).toByte() }
        server.files["/home/demo/a.bin"] = data
        val s = opened()
        on { s.transfers.download(FEntry(id("a.bin"), "a.bin", "file", 300_000)) }
        s.idle()
        assertArrayEquals(data, store.all.single().out.toByteArray())
        assertEquals("a.bin there 300000", store.all.single().toString())
        assertEquals("content://downloads/1", s.row().saved)
    }

    @Test
    fun `cut off in the middle - thrown away, a new number, from the start`() = runBlocking {
        for (length in listOf(true, false)) {
            server.length = length
            server.seen.clear()
            store.all.clear()
            server.files["/home/demo/a.bin"] = ByteArray(200_000) { it.toByte() }
            val n = AtomicInteger()
            server.before = { op, _, _ ->
                if (op != "GET" || n.incrementAndGet() > 1) null
                else MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY).apply { if (length) setBody(Buffer().write(ByteArray(200_000))) else setChunkedBody(Buffer().write(ByteArray(200_000)), 1000) }
            }
            val s = opened(session())
            on { s.transfers.download(FEntry(id("a.bin"), "a.bin", "file", 200_000)) }
            s.idle()
            assertEquals(TransferUi.State.DONE, s.row().state)
            assertEquals(listOf("gone", "there"), store.all.map { it.state }, "length $length")
            assertArrayEquals(server.files["/home/demo/a.bin"], store.all.last().out.toByteArray())
            assertEquals(2, server.seen.count { it == "download" })
        }
    }

    @Test
    fun `a stopped download leaves nothing, a full phone says so`() = runBlocking {
        server.files["/home/demo/a.bin"] = ByteArray(100_000)
        server.before = { op, _, _ -> if (op == "GET") MockResponse().setBody(Buffer().write(ByteArray(100_000))).throttleBody(1000, 200, TimeUnit.MILLISECONDS) else null }
        val s = opened()
        on { s.transfers.download(FEntry(id("a.bin"), "a.bin", "file", 100_000)) }
        until("runs") { s.row().done > 0 }
        on { s.transfers.stop(s.row().id) }
        until("gone") { store.all.single().state == "gone" }
        assertEquals(TransferUi.State.STOPPED, s.row().state)
        on { s.transfers.clear() }
        server.before = { _, _, _ -> null }
        store.full = true
        on { s.transfers.download(FEntry(id("a.bin"), "a.bin", "file", 100_000)) }
        s.idle()
        assertEquals(R.string.files_err_phone_space, s.row().note!!.id())
        assertEquals("gone", store.all.last().state)
    }

    @Test
    fun `a ZIP as root through a link asks first, what is missing is said`() = runBlocking {
        val s = opened()
        server.before = { op, b, _ ->
            when {
                op != "zip" -> null
                b!!.has("to") -> ok("download" to "a".repeat(24), "name" to "www.zip", "size" to 9, "left" to 2, "links" to com.google.gson.JsonArray()).also { server.downloads["a".repeat(24)] = ByteArray(9) }
                else -> ok("ask" to com.google.gson.JsonParser.parseString("""{"name":"www","to":"/var/www","id":"Zm9v"}"""))
            }
        }
        on { s.transfers.download(FEntry(id("www"), "www", "link", link = FLink("/var/www", "dir"))) }
        val a = s.reply<FilesAsk.Choice>("yes")
        assertEquals("/var/www", (a.lines[1] as Words.Plain).text)
        s.idle()
        assertEquals("www.zip there 9", store.all.single().toString())
        assertEquals("Zm9v", server.bodies.last { it["op"].asString == "zip" }["to"].asString)
        assertEquals("""["link"]""", server.bodies.last { it["op"].asString == "zip" }["seen"].toString())
        assertEquals(R.plurals.files_zip_left, s.reply<FilesAsk.Choice>(null).lines.single().id())
    }

    // ─── The end ───

    @Test
    fun `switched off - the area closes at once and is not asked again`() = runBlocking {
        for (code in listOf("device_disabled" to 503, "account_disabled" to 503, "ended" to 410)) {
            val s = opened(session())
            val before = AtomicInteger()
            server.before = { _, _, _ ->
                before.incrementAndGet()
                refuse(code.second, code.first).setHeader("Retry-After", "60")
            }
            s.send(Bytes("a.bin", ByteArray(10)))
            until("over") { s.state.value.over && !s.state.value.transferring }
            assertEquals(code.first, s.state.value.fault!!.code)
            delay(1500)
            assertEquals(1, before.get(), code.first)
            assertEquals(0, tickets.size)
            server.before = { _, _, _ -> null }
        }
    }

    @Test
    fun `ended - only the person opens it again, the text stays and can be saved`() = runBlocking {
        server.files["/home/demo/n.txt"] = "alt".toByteArray()
        val s = opened()
        on { s.viewer.text(FEntry(id("n.txt"), "n.txt", "file", 3)) }
        until("text") { s.state.value.text != null }
        val t = s.state.value.text!!
        on { s.viewer.typed(t, "neu") }
        server.ref = "N".repeat(43)
        on { s.viewer.save() }
        s.reply<FilesAsk.Choice>(null)
        assertTrue(s.state.value.over)
        assertEquals(0, tickets.size)
        server.ref = FakeFilesServer.REF
        on { s.reopen() }
        until("open again") { !s.state.value.over && !s.state.value.opening && s.state.value.fault == null }
        assertEquals(1, tickets.size)
        assertTrue(s.state.value.text === t)
        on { s.viewer.save() }
        until("saved") { String(server.files["/home/demo/n.txt"]!!) == "neu" }
    }

    @Test
    fun `beside a terminal whose files are over - one ticket of its own, not two`() = runBlocking {
        server.ref = "N".repeat(43)
        val s = session(server.link(terminal = true)) {
            tickets += "t"
            server.link(ref = "O".repeat(43))
        }
        on { s.begin() }
        until("over") { s.state.value.over && !s.state.value.opening }
        assertEquals(1, tickets.size)
        assertEquals(listOf("start", "start"), server.seen.toList())
    }

    @Test
    fun `leaving says bye and answers every open question with no`() = runBlocking {
        val s = opened()
        on { s.newFolder() }
        until("asked") { s.state.value.asks.isNotEmpty() }
        on { s.bye() }
        until("bye") { "bye" in server.seen }
        assertTrue(s.state.value.asks.isEmpty())
        assertFalse("mkdir" in server.seen)
    }

    // ─── Changing ───

    @Test
    fun `without a bin deleting is for good, and only after that was said`() = runBlocking {
        server.files["/home/demo/a.txt"] = ByteArray(1)
        server.bin = false
        val s = opened()
        val e = s.state.value.entries.single()
        on { s.remove(listOf(e)) }
        assertTrue(s.reply<FilesAsk.Choice>(null).warn)
        assertFalse("remove" in server.seen)
        on { s.remove(listOf(e)) }
        s.reply<FilesAsk.Choice>("yes")
        until("gone") { s.state.value.entries.isEmpty() }
        assertTrue(server.bodies.last { it["op"].asString == "remove" }["forever"].asBoolean)
    }

    @Test
    fun `as administrator in the folder of an account - its bin is named, without one it may go for good`() = runBlocking {
        server.sudo = true
        server.files["/home/demo/a.txt"] = ByteArray(1)
        var has = ok("bin" to true, "forever" to true, "whose" to "mia")
        server.before = { op, _, _ -> if (op == "root_on") ok() else if (op == "has_bin") has else null }
        val s = opened()
        on { s.becomeRoot() }
        until("root") { s.state.value.root && !s.state.value.busy }
        val file = s.state.value.entries.single()
        on { s.remove(listOf(file)) }
        assertEquals("mia", s.reply<FilesAsk.Delete>(null).whose)
        // a folder of somebody else goes into the bin of root
        on { s.remove(listOf(file, FEntry(id("x"), "x", "dir", owner = "root"))) }
        assertNull(s.reply<FilesAsk.Delete>(null).whose)
        on { s.remove(listOf(file, FEntry(id("x"), "x", "dir", owner = "mia"))) }
        assertEquals("mia", s.reply<FilesAsk.Delete>(null).whose)

        // „for good“ is not offered where the server says it does not go; an older one does not say
        has = ok("bin" to true, "forever" to false)
        on { s.remove(listOf(file)) }
        assertFalse(s.reply<FilesAsk.Delete>(null).mayForever)
        has = ok("bin" to true)
        on { s.remove(listOf(file)) }
        assertTrue(s.reply<FilesAsk.Delete>(null).mayForever)

        // no bin there: with the rights of the account it may be asked
        has = ok("bin" to false, "forever" to true, "whose" to "mia")
        on { s.remove(listOf(file)) }
        assertTrue(s.reply<FilesAsk.Choice>("yes").warn)
        until("gone") { server.files.isEmpty() }
        assertTrue(server.bodies.last { it["op"].asString == "remove" }["forever"].asBoolean)

        // an older server says nothing of it: as before, root never deletes for good
        has = ok("bin" to false)
        on { s.remove(listOf(file)) }
        assertTrue(s.reply<FilesAsk.Choice>(null).actions.isEmpty())
        assertEquals(1, server.seen.count { it == "remove" })
    }

    @Test
    fun `two bins - whose an entry is, one that cannot be read is said and not emptied`() = runBlocking {
        val items = """[{"id":"1000~a.1","name":"a.txt","from":"/home/mia","at":1798748000000,"type":"file","size":1,"whose":"mia"},{"id":"b.2","name":"b.txt","type":"file","whose":"root"},{"id":"c.3","name":"c.txt","type":"file"}]"""
        server.before = { op, b, _ ->
            when {
                op == "bin" -> ok("items" to com.google.gson.JsonParser.parseString(items), "unread" to "account_lost")
                op == "bin_do" && b!!["what"].asString == "empty" -> refuse(409, "account_lost")
                op == "bin_do" -> ok("done" to b!!["ids"].asJsonArray)
                else -> null
            }
        }
        val s = opened()
        on { s.openBin() }
        until("bin") { s.state.value.bin != null }
        assertEquals(listOf("mia", "root", null), s.state.value.bin!!.map { it.whose })
        assertEquals("account_lost", s.state.value.unread)
        on { s.restore(s.state.value.bin!!.first()) }
        until("restored") { "bin_do" in server.seen }
        assertEquals("1000~a.1", server.bodies.last { it["op"].asString == "bin_do" }["ids"].asJsonArray.single().asString)
        until("idle") { !s.state.value.busy && s.core.running == 0 }
        on { s.emptyBin() }
        s.reply<FilesAsk.Choice>("yes")
        assertEquals(R.string.files_err_account_lost, s.reply<FilesAsk.Choice>(null).lines.single().id())

        // an older server
        server.before = { op, _, _ -> if (op == "bin") ok("items" to com.google.gson.JsonParser.parseString(items)) else null }
        on { s.reload() }
        until("all of it") { s.state.value.unread == null }
    }

    @Test
    fun `no bin of the account, no further channel - each says what it is`() {
        val s = session()
        assertEquals(s.core.why("no_trash", false).id(), s.core.why("no_own_trash", false).id())
        // as administrator too: not the advice to end it
        assertEquals(R.string.files_err_no_trash, s.core.why("no_own_trash", true).id())
        assertEquals(R.string.files_err_exec_refused, s.core.why("exec_refused", true).id())
        assertEquals(R.string.files_err_exec_failed, s.core.why("exec_failed", false).id())
    }

    @Test
    fun `uploads that lost their group are said once, counted together`() = runBlocking {
        val s = opened()
        server.before = { op, b, _ ->
            if (op == "upload_finish") {
                server.uploads.remove(b!!["upload"].asString)
                ok("id" to "YQ", "group" to 1)
            } else {
                null
            }
        }
        s.send(Bytes("a.txt", "a".toByteArray()), Bytes("b.txt", "b".toByteArray()))
        val line = s.reply<FilesAsk.Choice>(null).lines.single() as Words.Count
        assertEquals(R.plurals.files_group_gone, line.id)
        assertEquals(2, line.n)
    }

    @Test
    fun `the lost rights of an account - as administrator another way out than as root himself`() {
        val s = session()
        assertEquals(R.string.files_err_account_lost_root, s.core.why("account_lost", true).id())
        assertEquals(R.string.files_err_account_lost, s.core.why("account_lost", false).id())
        assertEquals(R.string.files_err_account_unclear, s.core.why("account_unclear", true).id())
        assertEquals(R.string.files_err_account_trash, s.core.why("account_trash", false).id())
    }

    @Test
    fun `something of the system wants its name typed`() = runBlocking {
        server.files["/home/demo/.ssh"] = ByteArray(1)
        server.before = { op, b, _ -> if (op == "remove" && b!!["confirm"]?.asString != ".ssh") ok("done" to com.google.gson.JsonArray(), "failed" to com.google.gson.JsonParser.parseString("""[{"id":"${id(".ssh")}","code":"system"}]""")) else null }
        val s = opened()
        on { s.remove(s.state.value.entries) }
        s.reply<FilesAsk.Delete>(false)
        s.reply<FilesAsk.TypeName>("ssh")
        assertNotNull(server.files["/home/demo/.ssh"])
        on { s.remove(s.state.value.entries) }
        s.reply<FilesAsk.Delete>(false)
        s.reply<FilesAsk.TypeName>(".ssh")
        until("gone") { server.files.isEmpty() }
    }

    @Test
    fun `copying asks on while the person thinks and goes on after a dead spot`() = runBlocking {
        server.files["/home/demo/a.txt"] = ByteArray(1)
        val step = AtomicInteger()
        server.before = { op, b, _ ->
            when (op) {
                "paste" -> ok("job" to "b".repeat(24))
                "paste_go" -> when (step.incrementAndGet()) {
                    1 -> ok("state" to "run", "at" to 0, "of" to 1, "bytes" to 5, "all" to 10)
                    2 -> cut()
                    3 -> ok("state" to "ask", "at" to 0, "of" to 1, "asks" to com.google.gson.JsonParser.parseString("""{"id":"${id("a.txt")}"}"""))
                    else -> {
                        assertEquals("replace", b!!["answer"].asJsonObject["taken"].asString)
                        ok("state" to "done", "at" to 1, "of" to 1, "done" to com.google.gson.JsonParser.parseString("""["${id("a.txt")}"]"""), "tight" to 1, "given" to 2)
                    }
                }
                else -> null
            }
        }
        val s = opened()
        on { s.paste(s.state.value.entries, false) }
        s.reply<FilesAsk.Folder>(id("/home"))
        assertEquals("a.txt", s.reply<FilesAsk.Taken>(TakenAnswer("replace", false)).name)
        assertEquals(listOf(R.plurals.files_paste_tight, R.plurals.files_paste_given), s.reply<FilesAsk.Choice>(null).lines.map { it.id() })
        assertFalse(s.state.value.transferring)
        assertEquals(id("/home"), server.bodies.last { it["op"].asString == "paste" }["to"].asString)
    }

    @Test
    fun `rights - setuid is agreed to in the window, a lock-out is asked`() = runBlocking {
        server.files["/home/demo/a.sh"] = ByteArray(1)
        val n = AtomicInteger()
        server.before = { op, _, _ ->
            when (op) {
                "rights" -> ok("type" to "file", "mode" to 420, "owner" to "demo", "group" to "demo", "mine" to true)
                "chmod" -> if (n.incrementAndGet() == 1) refuse(409, "login") else ok("mode" to 2541)
                else -> null
            }
        }
        val s = opened()
        on { s.rights(s.state.value.entries.single()) }
        s.reply<FilesAsk.RightsOf>(2541)
        s.reply<FilesAsk.Choice>("yes")
        until("done") { n.get() == 2 }
        val b = server.bodies.last { it["op"].asString == "chmod" }
        assertEquals(listOf(2541, 420), listOf(b["mode"].asInt, b["seen"].asInt))
        assertTrue(b["special"].asBoolean && b["login"].asBoolean)
    }

    // ─── Text ───

    @Test
    fun `saving a text that somebody changed asks, a copy lies beside it`() = runBlocking {
        server.files["/home/demo/n.txt"] = "eins\r\nzwei\r\n".toByteArray()
        val s = opened()
        on { s.viewer.text(FEntry(id("n.txt"), "n.txt", "file", 12)) }
        until("text") { s.state.value.text != null }
        val t = s.state.value.text!!
        assertEquals("eins\nzwei\n", t.live.toString())
        on { s.viewer.typed(t, "eins\ndrei\n") }
        server.files["/home/demo/n.txt"] = "anders".toByteArray()
        on { s.viewer.save() }
        assertEquals(listOf("copy", "reload", "replace"), s.reply<FilesAsk.Choice>("copy").actions.map { it.value })
        until("copy") { server.files["/home/demo/n (1).txt"] != null && !t.ui.value.saving }
        assertEquals("eins\r\ndrei\r\n", String(server.files["/home/demo/n (1).txt"]!!))
        assertEquals("anders", String(server.files["/home/demo/n.txt"]!!))
        assertEquals("n (1).txt", t.name)
        // the next saving goes into the copy
        on { s.viewer.typed(t, "vier") }
        on { s.viewer.save() }
        until("saved") { String(server.files["/home/demo/n (1).txt"]!!) == "vier" }
    }

    @Test
    fun `a new file, and leaving a text that is not saved`() = runBlocking {
        val s = opened()
        on { s.viewer.newFile() }
        s.reply<FilesAsk.Name>("neu.txt")
        until("open") { s.state.value.text != null }
        val t = s.state.value.text!!
        on { s.viewer.typed(t, "x") }
        on { s.viewer.leaveText() }
        s.reply<FilesAsk.Choice>(null)
        assertTrue(s.state.value.text === t)
        on { s.viewer.leaveText() }
        s.reply<FilesAsk.Choice>("save")
        until("closed") { s.state.value.text == null }
        assertEquals("x", String(server.files["/home/demo/neu.txt"]!!))
    }

    // ─── „Als Administrator“ ───

    @Test
    fun `the password goes out once, is wiped and never sent again by itself`() = runBlocking {
        server.sudo = true
        server.before = { op, b, _ ->
            when {
                op != "root_on" -> null
                !b!!.has("password") -> refuse(409, "password_needed")
                b["password"].asString == "falsch" -> refuse(403, "password_wrong", "left" to 2)
                b["password"].asString == "netz" -> cut()
                else -> ok()
            }
        }
        val s = opened()
        on { s.becomeRoot() }
        val wrong = "falsch".toCharArray()
        assertNull(s.reply<FilesAsk.Password>(wrong).wrong)
        assertNotNull(s.reply<FilesAsk.Password>("netz".toCharArray()).wrong)
        s.reply<FilesAsk.Choice>(null) // no line: said, not tried again
        assertTrue(wrong.all { it == '\u0000' })
        assertEquals(3, server.seen.count { it == "root_on" })
        assertFalse(s.state.value.root)
        on { s.becomeRoot() }
        val odd = "ri\"ch\\tig ä€\uD83D\uDE00"
        s.reply<FilesAsk.Password>(odd.toCharArray())
        until("root") { s.state.value.root && !s.state.value.busy }
        assertEquals("root", server.bodies.last()["as"].asString)
        assertEquals(odd, server.bodies.last { it["op"].asString == "root_on" }["password"].asString)
    }

    @Test
    fun `root that is over ends its transfers and nothing goes on as the account`() = runBlocking {
        server.sudo = true
        server.before = { op, _, _ -> if (op == "root_on") ok() else if (op.startsWith("PUT")) ok("at" to 1).setHeadersDelay(20, TimeUnit.SECONDS) else null }
        val s = opened()
        on { s.becomeRoot() }
        until("root") { s.state.value.root && !s.state.value.busy }
        s.send(Bytes("a", ByteArray(9)))
        until("runs") { server.seen.any { it.startsWith("PUT") } }
        assertTrue(server.requests.last { it.method == "PUT" }.path!!.endsWith("&as=root"))
        server.before = { op, b, _ -> if (b?.get("as")?.asString == "root" && op == "list") refuse(409, "root_over") else null }
        on { s.reload() }
        until("over") { !s.state.value.root && s.state.value.fault?.code == "root_over" }
        assertEquals(TransferUi.State.STOPPED, s.row().state)
        until("cancel") { "upload_cancel" in server.seen }
        assertEquals("root", server.bodies.last { it["op"].asString == "upload_cancel" }["as"].asString)
    }

    @Test
    fun `a question asked as the account is no answer as root`() = runBlocking {
        server.sudo = true
        server.before = { op, _, _ -> if (op == "root_on") ok() else null }
        val s = opened()
        on { s.newFolder() }
        until("asked") { s.state.value.asks.isNotEmpty() }
        on { s.becomeRoot() }
        until("root") { s.state.value.root }
        until("the question is gone") { s.state.value.asks.isEmpty() }
        assertFalse("mkdir" in server.seen)
        on { s.endRoot() }
        until("account") { !s.state.value.root }
        assertTrue("root_off" in server.seen)
    }

    // ─── Terminal ───

    @Test
    fun `paths go into the terminal quoted and without a line end`() = runBlocking {
        val s = opened()
        assertTrue(on { s.insertPath(listOf(FEntry(id("a b"), "a b", "file"), FEntry(id("x\ny"), "x y", "file"))) })
        assertEquals("'/home/demo/a b' $'/home/demo/x\\012y' ", typed)
    }
}
