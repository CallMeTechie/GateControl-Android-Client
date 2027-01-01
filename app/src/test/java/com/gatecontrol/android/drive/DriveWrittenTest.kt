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
    private val setup = SetupRepository(secure).apply { save("https://one.example", "gc_one", 1) }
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
