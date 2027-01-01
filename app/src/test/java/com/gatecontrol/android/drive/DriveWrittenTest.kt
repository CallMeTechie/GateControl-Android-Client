package com.gatecontrol.android.drive

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.signIn
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A scan exists nowhere but here until Drive has it: no broken connection, sign-out or end of the app may lose it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DriveWrittenTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { putString(any(), any()) } answers { stored[firstArg()] = secondArg<String>() }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { clear(any()) } answers { stored.keys.retainAll(firstArg<Set<String>>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val last = object : com.gatecontrol.android.data.LastOwner { override var owner: String? = null }
    private val setup = SetupRepository(secure, last).apply { save("https://one.example", "gc_one", 1) }
    private val api = mockk<DriveApi>(relaxed = true)
    private val dir get() = File(context.noBackupFilesDir, "drive-written")

    private fun transfers() = DriveTransfers(
        context, api, mockk(relaxed = true), mockk(relaxed = true),
        mockk<DriveLive>(relaxed = true) { every { locked } returns MutableStateFlow(false); coEvery { supports(any()) } returns false },
        mockk(relaxed = true),
        mockk<DriveUploadNetwork>(relaxed = true) { every { allowed } returns MutableStateFlow(true); every { waitsForWifi() } returns false },
        mockk(relaxed = true), setup,
    )

    private fun DriveTransfers.scan() {
        val f = File(context.cacheDir, "drive-scan/s.pdf").apply { parentFile!!.mkdirs(); writeText("Probe") }
        uploadWritten(f, "Scan.pdf", "application/pdf", 5, DriveLogic.ON_CONFLICT_RENAME, text = "Probetext", scan = true)
    }

    private suspend fun DriveTransfers.until(what: (DriveTransfers.Upload) -> Boolean) =
        withTimeout(5_000) { while (uploads.value.none(what)) delay(20) }

    private fun there() { coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(exists = false, same = true, node = null)) }

    private fun files() = dir.listFiles().orEmpty().map { it.extension }.sorted()

    @Test
    fun `without a connection it waits, and the next start of the app sends it`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        val t = transfers()
        t.scan()
        t.until { it.state == DriveTransfers.State.QUEUED && it.code == "network_wait" }
        assertEquals(listOf("bin", "json"), files())
        assertEquals(1, t.unsent())

        there()
        val again = transfers()
        again.until { it.state == DriveTransfers.State.SAME && it.name == "Scan.pdf" }
        coVerify { api.uploadCheck(5, "Scan.pdf", any(), 5) }
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun `the next upload tries what waits at once`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("http_503", 503)
        val t = transfers()
        t.scan()
        t.until { it.code == "network_wait" }
        there()
        t.scan()
        withTimeout(5_000) { while (t.uploads.value.count { it.state == DriveTransfers.State.SAME } < 2) delay(20) }
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun `signed out while it was on its way - it goes on with the same person, somebody else never gets it`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } coAnswers { setup.expire(); DResult.Offline }
        val t = transfers()
        t.scan()
        withTimeout(5_000) { while (!setup.isExpired() || t.uploads.value.single().state != DriveTransfers.State.QUEUED) delay(20) }
        assertEquals(listOf("bin", "json"), files())
        there()
        setup.save("https://one.example", "gc_new", 1, samePerson = true)
        t.until { it.state == DriveTransfers.State.SAME }

        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        t.scan()
        t.until { it.code == "network_wait" }
        setup.save("https://two.example", "gc_two", 1)
        t.dropFormer(setup.signIn().owner)
        assertEquals(emptyList<String>(), files())
        assertEquals(0, t.unsent())
    }

    @Test
    fun `a single 401 without signing out - the next scan goes up again`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("unauthorized", 401)
        val t = transfers()
        t.scan()
        withTimeout(5_000) { while (t.uploads.value.firstOrNull()?.state != DriveTransfers.State.QUEUED || t.unsent() == 0) delay(20) }
        delay(200)
        there()
        t.scan()
        withTimeout(5_000) { while (t.uploads.value.count { it.state == DriveTransfers.State.SAME } < 2) delay(20) }
    }

    @Test
    fun `a scan Drive refuses stays for the next start, one with malware goes`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("quota", 409)
        val t = transfers()
        t.scan()
        t.until { it.state == DriveTransfers.State.FAILED }
        assertEquals(listOf("bin", "json", "refused"), files())

        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed(com.gatecontrol.android.scan.MediaScanJson.INFECTED, 422)
        val again = transfers()
        again.until { it.state == DriveTransfers.State.FAILED }
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun `a refused scan is asked about before a switch and gone after it`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("quota", 409)
        val t = transfers()
        t.scan()
        t.until { it.state == DriveTransfers.State.FAILED }
        assertEquals(1, t.unsent())
        setup.save("https://two.example", "gc_two", 1)
        t.dropFormer(setup.signIn().owner)
        assertEquals(0, t.unsent())
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun `cleared from the list it goes`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("quota", 409)
        val t = transfers()
        t.scan()
        t.until { it.state == DriveTransfers.State.FAILED }
        t.clearFinished()
        assertEquals(emptyList<String>(), files())
        assertEquals(0, t.unsent())
    }

    @Test
    fun `one the server always stumbles over does not hold up the next`() = runBlocking {
        coEvery { api.uploadCheck(any(), "Scan.pdf", any(), any()) } returns DResult.Failed("http_500", 500)
        coEvery { api.uploadCheck(any(), "Brief.pdf", any(), any()) } returns DResult.Ok(DUploadCheck(exists = false, same = true, node = null))
        val t = transfers()
        t.scan()
        t.until { it.code == "network_wait" }
        t.uploadWritten(File(context.cacheDir, "b.pdf").apply { writeText("x") }, "Brief.pdf", "application/pdf", 5, DriveLogic.ON_CONFLICT_RENAME)
        t.uploadWritten(File(context.cacheDir, "c.pdf").apply { writeText("x") }, "Brief.pdf", "application/pdf", 5, DriveLogic.ON_CONFLICT_RENAME)
        withTimeout(5_000) { while (t.uploads.value.count { it.state == DriveTransfers.State.SAME } < 2) delay(20) }
        assertEquals(1, t.unsent())
    }

    @Test
    fun `the folder does not grow without end`() {
        val w = DriveWritten(dir, maxBytes = 10)
        fun e(id: String, scan: Boolean) = DriveWritten.Entry(id, "x", null, 5, 1, "rename", null, false, scan, "me")
        fun f(name: String) = File(context.cacheDir, name).apply { writeText("12345678") }
        assertTrue(w.take(f("1"), e("a", false)) != null)
        assertEquals("no more room, it stays in the cache", null, w.take(f("2"), e("b", false)))
        assertTrue(File(context.cacheDir, "2").exists())
        assertTrue("a scan always", w.take(f("3"), e("c", true)) != null)
        w.refused("c")
        File(dir, "d.bin").writeText("x")
        val day = 24 * 3600_000L
        w.tidy()
        assertEquals(setOf("a", "c"), w.all().map { it.id }.toSet())
        w.tidy(System.currentTimeMillis() + 2 * day)
        assertFalse(File(dir, "d.bin").exists())
        assertEquals(2, w.all().size)
        w.tidy(System.currentTimeMillis() + 31 * day)
        assertEquals("what only waits for a connection has no end date", listOf("a"), w.all().map { it.id })
    }

    /** A little Drive: names with their revision and content, what the server does with `baseRev` and `onConflict`. */
    private inner class Server {
        val files = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, String>>()
        @Volatile var online = true
        @Volatile var loseAnswer = false
        private val media = java.util.concurrent.ConcurrentHashMap<String, String>()

        private fun node(name: String) = DNode(1, "mine:2", 5, name, false, 1, null, "m", files[name]!!.first, null, null, null)
        private fun sha(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        init {
            coEvery { api.uploadCheck(any(), any(), any(), any()) } answers {
                val there = files[secondArg<String>()]
                if (!online) DResult.Offline
                else DResult.Ok(DUploadCheck(there != null, there != null && sha(there.second) == thirdArg<String>(), there?.let { node(secondArg()) }))
            }
            coEvery { api.upload(any<File>(), any(), any()) } answers {
                if (!online) DResult.Offline else DResult.Ok("m${media.size}".also { media[it] = firstArg<File>().readText() })
            }
            coEvery { api.commit(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                var name = thirdArg<String>()
                val there = files[name]
                val version = there != null && (arg<Int?>(9) == there.first || arg<String>(4) == "version")
                if (there != null && !version) name = (2..9).map { DriveWritten.numbered(thirdArg(), it) }.first { !files.containsKey(it) }
                files[name] = ((files[name]?.first ?: 0) + 1) to media[firstArg<String>()]!!
                if (loseAnswer) DResult.Offline.also { loseAnswer = false } else DResult.Ok(node(name) to !version)
            }
        }

        fun put(id: String, text: String) { media[id] = text }
        fun opened() = node("Brief.txt")
        fun contents() = files.mapValues { it.value.second }.toSortedMap().toMap()
    }

    private fun DriveTransfers.change(of: DNode, text: String) =
        uploadWritten(File.createTempFile("save", ".txt", context.cacheDir).apply { writeText(text) }, "Brief.txt", "text/plain", 5, DriveLogic.ON_CONFLICT_VERSION, changeOf = of)

    private suspend fun DriveTransfers.ended(n: Int) = withTimeout(5_000) {
        while (uploads.value.count { it.state == DriveTransfers.State.DONE || it.state == DriveTransfers.State.SAME } < n) delay(20)
    }

    @Test
    fun `changed without a connection and on the computer meanwhile - both stay, the newer one keeps the name`() = runBlocking {
        val server = Server().apply { files["Brief.txt"] = 3 to "alt" }
        val t = transfers()
        val opened = server.opened()
        server.online = false
        t.change(opened, "vom Handy")
        t.until { it.code == "network_wait" }
        server.files["Brief.txt"] = 4 to "vom PC"
        server.online = true
        // also after a new start of the app
        val again = transfers()
        again.ended(1)
        assertEquals(mapOf("Brief.txt" to "vom PC", "Brief (2).txt" to "vom Handy"), server.contents())
        assertEquals("Brief (2).txt", again.uploads.value.single().beside)
    }

    @Test
    fun `the first save rests, the second goes through - the first does not come on top of it`() = runBlocking {
        val server = Server().apply { files["Brief.txt"] = 3 to "alt" }
        val t = transfers()
        val opened = server.opened()
        coEvery { api.upload(any<File>(), any(), any()) } returnsMany listOf(DResult.Failed("http_500", 500))
        t.change(opened, "eins")
        t.until { it.code == "network_wait" }
        val first = written().single()
        // from now on Drive answers again; the first is still resting
        val fresh = Server().apply { files["Brief.txt"] = 3 to "alt" }
        coEvery { api.upload(match<File> { it == first }, any(), any()) } returns DResult.Failed("http_500", 500)
        t.change(opened, "zwei")
        withTimeout(5_000) { while (fresh.contents()["Brief.txt"] != "zwei") delay(20) }
        coEvery { api.upload(match<File> { it == first }, any(), any()) } returns DResult.Ok("m0")
        fresh.put("m0", "eins")
        transfers().ended(1)
        assertEquals(mapOf("Brief.txt" to "zwei", "Brief (2).txt" to "eins"), fresh.contents())
    }

    @Test
    fun `saved twice in a row - the second is a version of the first, nothing beside`() = runBlocking {
        val server = Server().apply { files["Brief.txt"] = 3 to "alt" }
        val t = transfers()
        val opened = server.opened()
        server.online = false
        t.change(opened, "eins")
        t.until { it.code == "network_wait" }
        t.change(opened, "zwei")
        withTimeout(5_000) { while (written().size < 2) delay(20) }
        delay(100)
        server.online = true
        t.change(opened, "drei")
        t.ended(3)
        // one opened before the others were up
        t.change(opened, "vier")
        t.ended(4)
        assertEquals(mapOf("Brief.txt" to "vier"), server.contents())
        assertTrue(t.uploads.value.all { it.beside == null })
    }

    @Test
    fun `the answer after storing is lost - no second copy, not even under the free name`() = runBlocking {
        val server = Server()
        server.files["Scan.pdf"] = 1 to "ein anderer"
        server.loseAnswer = true
        val t = transfers()
        t.scan()
        t.until { it.code == "network_wait" }
        assertEquals("Probe", server.files["Scan (2).pdf"]?.second)
        val again = transfers()
        again.ended(1)
        assertEquals(setOf("Scan.pdf", "Scan (2).pdf"), server.files.keys.toSet())

        // the same for a change: it is there, once
        server.files["Brief.txt"] = 3 to "alt"
        server.loseAnswer = true
        again.change(server.opened(), "neu")
        again.until { it.code == "network_wait" }
        val last = transfers()
        last.ended(1)
        assertEquals(4 to "neu", server.files["Brief.txt"])
        assertEquals(null, server.files["Brief (2).txt"])
    }

    /** The sign-in gets lost during the upload and is back later: no change of it, nobody uploads anything meanwhile. */
    private fun lost(key: String, known: Boolean) = runBlocking {
        val before = stored[key]!!
        coEvery { api.uploadCheck(any(), any(), any(), any()) } answers {
            if (!known) last.owner = null
            stored.remove(key)
            DResult.NotConfigured
        }
        val t = transfers()
        t.retryMs = 50
        t.scan()
        withTimeout(5_000) { while (setup.isConfigured()) delay(20) }
        delay(300)
        assertEquals(DriveTransfers.State.QUEUED, t.uploads.value.single().state)
        assertEquals(listOf("bin", "json"), files())
        there()
        stored[key] = before
        t.until { it.state == DriveTransfers.State.SAME }
    }

    @Test
    fun `the token is not there for a moment - the scan stays and the queue goes on by itself`() = lost("api_token", known = true)

    @Test
    fun `the address is not there for a moment - the same`() = lost("server_url", known = true)

    @Test
    fun `and when not even the last sign-in is known`() = lost("server_url", known = false)

    private fun written() = dir.listFiles().orEmpty().filter { it.extension == "bin" }

    @Test
    fun `half written entries are not taken for a file`() {
        val w = DriveWritten(dir)
        dir.mkdirs()
        File(dir, "a.json").writeText("{}")
        File(dir, "b.bin").writeText("x")
        assertTrue(w.all().isEmpty())
        assertFalse(File(dir, "a.json").exists())
    }
}
