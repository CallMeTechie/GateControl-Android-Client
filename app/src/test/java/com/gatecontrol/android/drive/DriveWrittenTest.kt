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
import kotlinx.coroutines.launch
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
    /** Android does not give the stored sign-in away. */
    @Volatile private var unreadable = false
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { if (unreadable) secondArg() else stored[firstArg<String>()] as? String ?: secondArg() }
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

    @Volatile private var metered = false
    private val better = MutableStateFlow(0)
    @Volatile private var online = true
    @Volatile private var wifiOnly = false
    @Volatile private var emptyFiles = false

    private fun transfers() = DriveTransfers(
        context, api, mockk(relaxed = true), mockk(relaxed = true),
        mockk<DriveLive>(relaxed = true) { every { locked } returns MutableStateFlow(false); coEvery { supports(any()) } answers { emptyFiles } },
        mockk(relaxed = true),
        mockk<DriveUploadNetwork>(relaxed = true) { every { allowed } returns MutableStateFlow(true); every { better } returns this@DriveWrittenTest.better; every { waitsForWifi() } answers { wifiOnly }; every { online() } answers { online }; every { unmetered() } answers { !metered } },
        mockk(relaxed = true), setup,
    ).apply {
        // no jobs of this class in the WorkManager of the process ([DriveUploadWorkTest])
        plan = {}; unplan = {}; ensurePlan = {}; daily = {}
    }

    private fun DriveTransfers.scan() {
        val f = File(context.cacheDir, "drive-scan/s.pdf").apply { parentFile!!.mkdirs(); writeText("Probe") }
        uploadWritten(f, "Scan.pdf", "application/pdf", 5, DriveLogic.ON_CONFLICT_RENAME, text = "Probetext", scan = true)
    }

    private suspend fun DriveTransfers.until(what: (DriveTransfers.Upload) -> Boolean) =
        withTimeout(5_000) { while (uploads.value.none(what)) { kotlinx.coroutines.yield(); if (uploads.value.none(what)) delay(1) } }

    private fun there() { coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(exists = false, same = true, node = null)) }

    private fun files() = dir.listFiles().orEmpty().filter { it.name !in setOf("rest", "offline", "idle") }.map { it.extension }.sorted()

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
        withTimeout(5_000) { while (!setup.isExpired() || t.uploads.value.singleOrNull()?.state != DriveTransfers.State.QUEUED) delay(20) }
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
        // the app starts often: not tried again each time, but by hand
        val again = transfers()
        again.until { it.state == DriveTransfers.State.FAILED && it.kept }
        coVerify(exactly = 1) { api.uploadCheck(any(), any(), any(), any()) }
        again.retry(again.uploads.value.single().id)
        again.until { it.state == DriveTransfers.State.FAILED && !it.kept }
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

    private fun entry(id: String, scan: Boolean = false) = DriveWritten.Entry(id, "x", null, 5, 1, "rename", null, false, scan, "me")
    private fun cached(name: String, text: String = "12345678") = File(context.cacheDir, name).apply { writeText(text) }

    @Test
    fun `the folder does not grow without end - another app is told before it saves, nothing taken is thrown away`() {
        val w = DriveWritten(dir, maxBytes = 10)
        assertTrue(w.take(cached("1"), entry("a")) != null)
        assertTrue(w.room())
        assertTrue(w.take(cached("2"), entry("b")) != null)
        assertFalse("full: said before the next one", w.room())
        assertTrue("what was written is taken all the same", w.take(cached("3"), entry("c", scan = true)) != null)
        w.refused("c", "forbidden")
        w.refused("b", "forbidden")
        assertTrue("what Drive refused takes no room", w.room())
        File(dir, "d.bin").writeText("x")
        val day = 24 * 3600_000L
        w.tidy()
        assertEquals(setOf("a", "b", "c"), w.all().map { it.id }.toSet())
        w.tidy(System.currentTimeMillis() + 2 * day)
        assertFalse(File(dir, "d.bin").exists())
        w.tidy(System.currentTimeMillis() + 31 * day)
        assertEquals("what only waits for a connection has no end date", listOf("a"), w.all().map { it.id })
    }

    @Test
    fun `the Files app is refused while too much waits`() {
        val t = transfers()
        assertTrue(t.roomToSave())
        dir.mkdirs()
        java.io.RandomAccessFile(File(dir, "x.bin"), "rw").use { it.setLength(DriveWritten.MAX_BYTES) }
        assertFalse(t.roomToSave())
    }

    @Test
    fun `a refusal that was only half written does not take the scan along`() {
        val w = DriveWritten(dir)
        w.take(cached("1"), entry("a", scan = true))
        File(dir, "a.refused").writeText("")
        w.tidy()
        assertEquals(listOf("a"), w.all().map { it.id })
        w.tidy(System.currentTimeMillis() + 29 * 24 * 3600_000L)
        assertEquals(1, w.all().size)
        w.tidy(System.currentTimeMillis() + 31 * 24 * 3600_000L)
        assertEquals(0, w.all().size)
    }

    @Test
    fun `what cannot be kept stays where it was, an interrupted taking over is finished`() {
        val w = DriveWritten(dir)
        // its note cannot be written under its name
        File(dir, "a.json/x").mkdirs()
        val from = cached("1")
        assertEquals(null, w.take(from, entry("a")))
        assertEquals("12345678", from.readText())
        assertFalse(w.file("a").exists())
        // the app ended just before the last step
        w.take(cached("2"), entry("b"))
        File(dir, "b.json").renameTo(File(dir, "b.tmp"))
        w.tidy()
        assertEquals(listOf("b"), w.all().map { it.id })
    }

    @Test
    fun `without a copy of its own it is said that the file is gone, for a picked one it is not`() = runBlocking {
        org.robolectric.Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val told = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        // nothing can be kept there
        dir.writeText("")
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("forbidden", 403)
        val t = transfers()
        t.save("eins")
        t.until { it.state == DriveTransfers.State.FAILED }
        told.becomes(1)
        val said = told.allNotifications.single().extras.getCharSequence("android.text").toString()
        assertTrue(said, "nicht mehr auf dem Handy" in said || "no longer on the phone" in said)

        val picked = android.net.Uri.fromFile(cached("foto.jpg"))
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(picked, "x".byteInputStream())
        t.upload(listOf(picked), 5)
        withTimeout(5_000) { while (t.uploads.value.count { it.state == DriveTransfers.State.FAILED } < 2) delay(20) }
        delay(200)
        told.becomes(1)
    }

    @Test
    fun `WLAN after mobile data ends the pause - once, not with every flicker`() = runBlocking {
        metered = true
        val count = java.util.concurrent.atomic.AtomicInteger()
        var heal = false
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(false, false, null))
        coEvery { api.uploadKept(any(), any(), any(), any(), any()) } answers { count.incrementAndGet(); if (heal) DResult.Ok("m") else DResult.Failed("http_500", 500) }
        coEvery { api.commit(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            DResult.Ok(DNode(1, "mine:2", 5, thirdArg(), false, 1, null, "m", 1, null, null, null) to true)
        }
        val t = transfers()
        t.retryMs = 20
        t.nudgeMs = 1_000
        t.save("eins")
        t.save("zwei")
        withTimeout(5_000) { while (count.get() < 4) delay(10) }
        delay(500)
        val before = count.get()
        // still mobile: back again, but it stays rare
        better.value++
        delay(200)
        assertEquals(before, count.get())
        metered = false
        repeat(20) { better.value++; delay(20) }
        assertTrue("${count.get() - before}", count.get() - before <= 1)
        heal = true
        // the flicker is over, the one that was due comes by itself and takes the other along
        withTimeout(5_000) { while (t.uploads.value.count { it.state == DriveTransfers.State.DONE } < 2) delay(20) }
    }

    @Test
    fun `back after no connection - at once`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        val t = transfers()
        t.scan()
        t.until { it.code == "network_wait" }
        there()
        better.value++
        t.until { it.state == DriveTransfers.State.SAME }
    }

    @Test
    fun `back just when the queue stops - the nudge is not lost`() = runBlocking {
        val t = transfers()
        t.nudgeMs = 0
        var online = true
        coEvery { api.uploadCheck(any(), any(), any(), any()) } answers {
            if (online) DResult.Ok(DUploadCheck(exists = false, same = true, node = null)) else DResult.Offline
        }
        // the moment between the last look of the queue and its end is short: many tries, each a little later
        repeat(400) { n ->
            online = false
            t.scan()
            t.until { it.code == "network_wait" }
            online = true
            val until = System.nanoTime() + n * 500L
            while (System.nanoTime() < until) Unit
            better.value++
            withTimeout(5_000) { while (t.uploads.value.any { it.state != DriveTransfers.State.SAME }) kotlinx.coroutines.yield() }
            t.clearFinished()
        }
    }

    @Test
    fun `tried again, also after a new start, a file keeps its upload id, another has its own`() = runBlocking {
        val used = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(false, false, null))
        coEvery { api.uploadKept(any(), any(), any(), any(), any()) } answers { used += firstArg<File>().readText() to thirdArg(); DResult.Offline }
        val t = transfers()
        t.retryMs = 50
        t.save("eins")
        withTimeout(5_000) { while (used.size < 2) delay(10) }
        // the app starts anew
        val before = used.size
        transfers()
        withTimeout(5_000) { while (used.size <= before) delay(10) }
        t.save("zwei")
        withTimeout(5_000) { while (used.none { it.first == "zwei" }) delay(10) }
        assertEquals(1, used.filter { it.first == "eins" }.map { it.second }.toSet().size)
        assertEquals(2, used.map { it.second }.toSet().size)
        assertTrue(used.all { Regex("[A-Za-z0-9_-]{8,64}").matches(it.second) })
    }

    @Test
    fun `taken over before the caller goes on`() {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        val t = transfers()
        t.scan()
        // no waiting here: the app may end now
        assertEquals(listOf("bin", "json"), files())
    }

    @Test
    fun `should Android end the app - planned at once, then with the pauses of the queue`() = runBlocking {
        val plans = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val days = java.util.concurrent.atomic.AtomicInteger()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("http_500", 500)
        val t = transfers()
        t.plan = { plans += it }
        t.daily = { days.incrementAndGet() }
        t.retryMs = 100
        t.scan()
        withTimeout(5_000) { while (plans.size < 4) delay(10) }
        assertEquals(0L, plans[0])
        // 100, 200, 400 ms, less what has gone by
        plans.drop(1).take(3).forEachIndexed { i, ms -> assertTrue("$plans", ms in (20L shl i)..(100L shl i)) }
        assertEquals(0, days.get())
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("forbidden", 403)
        t.until { it.kept }
        assertEquals(1, days.get())

        // nothing left: nothing planned
        there()
        plans.clear()
        t.retry(t.uploads.value.single().id)
        t.until { it.state == DriveTransfers.State.SAME }
        delay(200)
        assertEquals(emptyList<Long>(), plans.toList())
    }

    @Test
    fun `the worker stays as long as the queue works and goes when it waits`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        DriveWritten(dir).take(cached("s"), DriveWritten.Entry("e", "f.txt", null, 5, 1, "rename", null, false, true, owner = setup.signIn().owner))
        coEvery { api.uploadCheck(any(), any(), any(), any()) } coAnswers { calls.incrementAndGet(); gate.await(); DResult.Offline }
        // what the worker does in a new process: make the queue and wait for it; the app opened meanwhile has the same one
        val t = transfers()
        val worker = scopeLaunch { t.work() }
        withTimeout(5_000) { while (calls.get() == 0) delay(10) }
        delay(700)
        assertTrue(worker.isActive)
        gate.complete(Unit)
        withTimeout(5_000) { worker.join() }
        assertEquals("one run", 1, calls.get())
        assertEquals("network_wait", t.uploads.value.single().code)
    }

    /** What [DriveUploadWork] would have planned. */
    private class Plans(t: DriveTransfers) {
        val all = java.util.concurrent.CopyOnWriteArrayList<Long>()
        @Volatile var next: Long? = null
        init {
            t.plan = { all += it; next = it }
            t.unplan = { next = null }
            t.ensurePlan = { if (next == null) next = -1 }
        }
    }

    @Test
    fun `the app was frozen with its timers - the job does what is due and something is planned as long as anything waits`() = runBlocking {
        val answers = java.util.concurrent.ConcurrentHashMap<String, DResult<DUploadCheck>>()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } answers { calls += secondArg<String>(); answers[secondArg<String>()] ?: DResult.Offline }
        val t = transfers()
        // its own timers do not help here: they come in an hour
        t.retryMs = 3_600_000
        val plans = Plans(t)
        online = false
        t.save("eins")
        t.until { it.code == "network_wait" }
        t.work()
        assertTrue("without a network the job has that as its condition, and a pause of its own", plans.next!! >= 3_600_000)
        online = true
        answers["eins.txt"] = DResult.Ok(DUploadCheck(exists = false, same = true, node = null))
        t.work()
        assertEquals(DriveTransfers.State.SAME, t.uploads.value.single().state)
        assertEquals("nothing waits", null, plans.next)

        // one that rests after a 500: before its time the job leaves it alone and is planned for it, then it tries
        t.clearFinished()
        answers["zwei.txt"] = DResult.Failed("http_500", 500)
        t.save("zwei")
        t.until { it.code == "network_wait" }
        calls.clear()
        t.work()
        assertEquals(0, calls.size)
        assertTrue("${plans.next}", plans.next!! in 3_000_000L..6 * 3_600_000L)
        DriveWritten(dir).rest = 1 to System.currentTimeMillis() - 1
        answers["zwei.txt"] = DResult.Failed("forbidden", 403)
        t.work()
        assertEquals(listOf("zwei.txt"), calls.toList())
        assertTrue(t.uploads.value.single().kept)
        assertTrue(t.daysLeft())
        assertEquals("the daily one is a job of its own", null, plans.next)

        // refused: the next day
        t.work()
        assertEquals(1, calls.size)
        DriveWritten(dir).let { w -> File(dir, "${w.all().single().id}.refused").writeText("1 1 forbidden") }
        answers["zwei.txt"] = DResult.Ok(DUploadCheck(exists = false, same = true, node = null))
        t.work()
        assertEquals(DriveTransfers.State.SAME, t.uploads.value.single().state)
    }

    @Test
    fun `the job waits for a file whose way into the queue has just begun`() = runBlocking {
        there()
        val t = transfers()
        val plans = Plans(t)
        val big = File(context.cacheDir, "big").apply { java.io.RandomAccessFile(this, "rw").use { it.setLength(200L * 1024 * 1024) } }
        t.uploadWritten(big, "gross.bin", null, 5, DriveLogic.ON_CONFLICT_RENAME)
        t.work()
        assertEquals(DriveTransfers.State.SAME, t.uploads.value.single().state)
        assertEquals(null, plans.next)
    }

    @Test
    fun `only in WLAN, switched on after the plan - nothing goes, the next plan is there`() = runBlocking {
        there()
        wifiOnly = true
        val t = transfers()
        val plans = Plans(t)
        t.save("eins")
        t.work()
        assertTrue("${plans.next}", plans.next!! >= 30_000)
        val first = plans.next!!
        // Android takes this network for one without costs, the app does not: no circle without a pause
        repeat(3) { t.work() }
        assertTrue("${plans.next}", plans.next!! >= first * 8)
        coVerify(exactly = 0) { api.uploadCheck(any(), any(), any(), any()) }
        wifiOnly = false
        t.work()
        assertEquals(null, plans.next)
    }

    @Test
    fun `signed out by the server nothing is planned, the scan stays`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } coAnswers { setup.expire(); DResult.Failed("unauthorized", 401) }
        val t = transfers()
        val plans = Plans(t)
        t.scan()
        withTimeout(5_000) { while (!setup.isExpired()) delay(10) }
        t.work()
        assertEquals(null, plans.next)
        assertEquals(listOf("bin", "json"), files())
    }

    @Test
    fun `a network but no answer - the app is brought back less and less often, also over new starts`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        var last = 0L
        transfers().also { t -> t.scan(); t.until { it.code == "network_wait" }; t.work() }
        repeat(4) { n ->
            val t = transfers()
            val plans = Plans(t)
            withTimeout(5_000) { while (t.uploads.value.firstOrNull()?.code != "network_wait") delay(5) }
            t.work()
            assertTrue("start $n: ${plans.next} after $last", plans.next!! > last * 3 / 2 && plans.next!! > 50_000)
            last = plans.next!!
        }
        // a new file is tried at once, but takes nothing of the pause
        val t = transfers()
        val plans = Plans(t)
        t.save("neu")
        withTimeout(5_000) { while (t.uploads.value.size < 2 || t.uploads.value.any { it.code != "network_wait" && it.state != DriveTransfers.State.QUEUED }) delay(5) }
        t.work()
        // the pause of the silence, less the moment gone by
        assertTrue("${plans.next}", plans.next!! >= last - 5_000)
    }

    @Test
    fun `a new file before the earlier ones are read does not take the pauses back`() = runBlocking {
        DriveWritten(dir).run { dir.mkdirs(); offline = 6 to 0L; rest = 6 to 0L }
        coEvery { api.uploadCheck(any(), "eins.txt", any(), any()) } returns DResult.Failed("http_500", 500)
        coEvery { api.uploadCheck(any(), "zwei.txt", any(), any()) } returns DResult.Offline
        val t = transfers()
        t.save("eins")
        t.until { it.code == "network_wait" }
        assertEquals(7, DriveWritten(dir).rest.first)
        t.save("zwei")
        withTimeout(5_000) { while (DriveWritten(dir).offline.first != 7) delay(10) }
    }

    @Test
    fun `a copy that is gone never becomes an empty version`() = runBlocking {
        org.robolectric.Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val told = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        val server = Server().apply { files["Brief.txt"] = 3 to "alt" }
        coEvery { api.commitEmpty(any(), any(), any(), any(), any()) } answers { server.files["Brief.txt"] = 4 to ""; DResult.Ok(server.opened() to false) }
        emptyFiles = true
        server.online = false
        val t = transfers()
        t.change(server.opened(), "neu")
        t.until { it.code == "network_wait" }
        written().single().delete()
        server.online = true
        better.value++
        t.until { it.state == DriveTransfers.State.FAILED }
        assertEquals(mapOf("Brief.txt" to "alt"), server.contents())
        told.becomes(1)
    }

    @Test
    fun `Drive opened in the app - what waits is tried at once, after a 500 and without an answer, not with every look`() = runBlocking {
        metered = true
        val calls = java.util.concurrent.atomic.AtomicInteger()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } answers { calls.incrementAndGet(); DResult.Failed("http_500", 500) }
        DriveWritten(dir).run { dir.mkdirs(); rest = 5 to 0L }
        val t = transfers()
        t.retryMs = 3_600_000
        t.nudgeMs = 1_500
        t.scan()
        t.until { it.code == "network_wait" }
        assertEquals(1, calls.get())
        t.opened()
        withTimeout(5_000) { while (calls.get() < 2) delay(10) }
        repeat(10) { t.opened(); delay(20) }
        assertEquals(2, calls.get())
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        delay(1_600)
        t.opened()
        delay(300)
        there()
        delay(1_600)
        t.opened()
        t.until { it.state == DriveTransfers.State.SAME }
    }

    @Test
    fun `the job started at once finds the new file under way`() = runBlocking {
        there()
        val t = transfers()
        val plans = Plans(t)
        val seen = kotlinx.coroutines.CompletableDeferred<Int>()
        // the job runs as soon as it is planned, here even before the call returns
        t.plan = { ms ->
            if (ms == 0L) {
                scopeLaunch { t.work(); seen.complete(t.uploads.value.count { it.state == DriveTransfers.State.SAME }) }
                Thread.sleep(300)
            } else {
                plans.next = ms
            }
        }
        t.scan()
        assertEquals(1, withTimeout(5_000) { seen.await() })
    }

    @Test
    fun `what is said of a scan whose original could not be kept`() {
        assertEquals("done_scan_doc", com.gatecontrol.android.ui.drive.scanDone(null))
        val text = com.gatecontrol.android.ui.drive.driveText(context, com.gatecontrol.android.ui.drive.scanDone("phone_full"))
        assertTrue(text, "nicht behalten" in text || "not kept" in text)
    }

    @Test
    fun `after long pauses something new comes soon - a scan, the network, a look at Drive, the daily job does not count`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.NotConfigured
        val t = transfers()
        val plans = Plans(t)
        t.nudgeMs = 0
        t.scan()
        t.until { it.state == DriveTransfers.State.QUEUED }
        suspend fun long() {
            repeat(9) { t.work() }
            // a scan of today: an hour at most
            assertEquals(3_600_000L, plans.next)
        }
        long()
        val before = DriveWritten(dir).idle
        t.work(daily = true)
        assertEquals("the daily one does not count", before, DriveWritten(dir).idle)

        t.scan()
        assertEquals("tried at once", 0L, plans.all.last { it == 0L })
        t.work()
        assertTrue("${plans.next}", plans.next!! in 30_000L..15 * 60_000L)
        long()
        better.value++
        withTimeout(5_000) { while (plans.next!! > 15 * 60_000L) delay(10) }
        assertTrue("${plans.next}", plans.next!! >= 30_000)
        long()
        t.opened()
        withTimeout(5_000) { while (plans.next!! > 15 * 60_000L) delay(10) }
        assertTrue("${plans.next}", plans.next!! >= 30_000)
    }

    @Test
    fun `the server has it all and makes no file of it - another upload id after two tries and some time, also after a start`() = runBlocking {
        val used = java.util.concurrent.CopyOnWriteArrayList<String>()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(false, false, null))
        coEvery { api.uploadKept(any(), any(), any(), any(), any()) } answers { used += thirdArg<String>(); DResult.Failed("incomplete", 503) }
        val t = transfers()
        t.retryMs = 40
        t.stuckMs = 200
        t.save("eins")
        withTimeout(5_000) { while (used.toSet().size < 2) delay(5) }
        val first = used.first()
        assertTrue("$used", used.count { it == first } >= 3)
        assertEquals("$first-1", used.last())
        assertTrue(Regex("[A-Za-z0-9_-]{8,64}").matches(used.last()))
        // the next start goes on with it
        assertEquals(1, DriveWritten(dir).all().single().round)
        DriveWritten(dir).rest = 0 to 0L
        val n = used.size
        transfers()
        withTimeout(5_000) { while (used.size == n) delay(5) }
        assertEquals("$first-1", used[n])
    }

    @Test
    fun `the app ends while Drive stores it - the next start does not store it twice`() = runBlocking {
        val server = Server()
        server.files["Scan.pdf"] = 1 to "ein anderer"
        val never = kotlinx.coroutines.CompletableDeferred<Unit>()
        val t = transfers()
        // Drive has it, the answer never reaches this run of the app
        coEvery { api.commit(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            server.files["Scan (2).pdf"] = 1 to "Probe"
            never.await()
            DResult.Offline
        }
        t.scan()
        withTimeout(5_000) { while (!server.files.containsKey("Scan (2).pdf")) delay(10) }
        val again = transfers()
        again.until { it.state == DriveTransfers.State.SAME }
        assertEquals(setOf("Scan.pdf", "Scan (2).pdf"), server.files.keys.toSet())
    }

    @Test
    fun `no room on the phone - whoever wants to hear it keeps the file, scan and share stay open`() = runBlocking {
        dir.writeText("")
        val t = transfers()
        val file = cached("s")
        assertFalse(t.uploadWritten(file, "s.pdf", null, 5, DriveLogic.ON_CONFLICT_RENAME, scan = true, onlyKept = true))
        delay(300)
        assertTrue("the file is still the caller's", file.exists())
        assertEquals(0, t.uploads.value.size)

        // the scanner: three pages, the phone is full at the second; saved again the first is not taken twice
        val pages = (1..3).map { android.net.Uri.parse("content://scan/$it") }
        pages.forEach { u -> org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStreamSupplier(u) { "Seite".byteInputStream() } }
        val names = mutableListOf<String>()
        var room = 1
        val into = mockk<DriveTransfers> { every { uploadWritten(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers { if (room-- > 0) { names += secondArg<String>(); true } else false } }
        val scanner = DriveScanner(context, into)
        val scan = DriveScanner.Pages(pages, null)
        assertEquals("phone_full", scanner.save(scan, listOf(null, null, null), "Scan", false, 5))
        room = 10
        assertEquals(null, scanner.save(scan, listOf(null, null, null), "Scan", false, 5))
        assertEquals(3, names.size)
        assertEquals(3, names.toSet().size)
    }

    private fun scopeLaunch(block: suspend () -> Unit) = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { block() }

    @Test
    fun `right after a start nothing is called refused that is up`() = runBlocking {
        val server = Server()
        repeat(80) { n ->
            DriveWritten(dir).take(cached("s$n", "n$n"), DriveWritten.Entry("e$n", "f$n.txt", null, 5, 1, "rename", null, false, true, owner = setup.signIn().owner))
            val t = transfers()
            withTimeout(5_000) { while (t.uploads.value.none { it.state == DriveTransfers.State.DONE || it.state == DriveTransfers.State.SAME || it.state == DriveTransfers.State.FAILED }) delay(2) }
            assertEquals("start $n", DriveTransfers.State.DONE, t.uploads.value.single().state)
        }
        assertEquals(80, server.files.size)
    }

    @Test
    fun `a refused token again and again does not stop the queue for good`() = runBlocking {
        val count = java.util.concurrent.atomic.AtomicInteger()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } answers { count.incrementAndGet(); DResult.Failed("unauthorized", 401) }
        val t = transfers()
        t.retryMs = 1
        val busy = List(4) { kotlin.concurrent.thread { runBlocking { while (count.get() < 60) t.unsent() } } }
        t.scan()
        withTimeout(20_000) { while (count.get() < 60) delay(5) }
        busy.forEach { it.join(5_000) }
        there()
        t.until { it.state == DriveTransfers.State.SAME }
    }

    /** A little Drive: names with their revision and content, what the server does with `baseRev` and `onConflict`. */
    private inner class Server {
        val files = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, String>>()
        @Volatile var online = true
        @Volatile var loseAnswer = false
        /** The content it answers with a 500. */
        @Volatile var stumbles: String? = null
        private val media = java.util.concurrent.ConcurrentHashMap<String, String>()

        private fun node(name: String) = DNode(1, "mine:2", 5, name, false, 1, null, "m", files[name]!!.first, null, null, null)
        private fun sha(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        init {
            coEvery { api.uploadCheck(any(), any(), any(), any()) } answers {
                val there = files[secondArg<String>()]
                if (!online) DResult.Offline
                else DResult.Ok(DUploadCheck(there != null, there != null && sha(there.second) == thirdArg<String>(), there?.let { node(secondArg()) }))
            }
            coEvery { api.uploadKept(any(), any(), any(), any(), any()) } answers {
                val text = firstArg<File>().readText()
                if (!online) DResult.Offline else if (text == stumbles) DResult.Failed("http_500", 500) else DResult.Ok("m${media.size}".also { media[it] = text })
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
        t.retryMs = 50
        val opened = server.opened()
        server.stumbles = "eins"
        t.change(opened, "eins")
        t.until { it.code == "network_wait" }
        t.change(opened, "zwei")
        t.ended(1)
        assertEquals(mapOf("Brief.txt" to "zwei"), server.contents())
        // Drive takes it again
        server.stumbles = null
        t.ended(2)
        assertEquals(mapOf("Brief.txt" to "zwei", "Brief (2).txt" to "eins"), server.contents())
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

    private fun DriveTransfers.save(text: String, name: String = "$text.txt") =
        uploadWritten(File.createTempFile("save", ".txt", context.cacheDir).apply { writeText(text) }, name, "text/plain", 5, DriveLogic.ON_CONFLICT_RENAME)

    /** How often [n] files went out within two seconds while the server answers each with a 500 (the first pause is 50 ms). */
    private fun tries(n: Int): Int = runBlocking {
        val count = java.util.concurrent.atomic.AtomicInteger()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(false, false, null))
        coEvery { api.uploadKept(any(), any(), any(), any(), any()) } answers { count.incrementAndGet(); DResult.Failed("http_500", 500) }
        val t = transfers()
        t.retryMs = 50
        repeat(n) { t.save("datei$it") }
        withTimeout(5_000) { while (count.get() < n) delay(10) }
        delay(2_000)
        assertEquals(n, t.unsent())
        count.get()
    }

    @Test
    fun `a server that stumbles for long - one timer for all, one file at a time, longer and longer pauses`() {
        // 50, 100, 200, 400, 800 ms: some five rounds, whatever the number of files
        tries(2).let { assertTrue("$it", it in 4..9) }
        dir.deleteRecursively()
        tries(3).let { assertTrue("$it", it in 5..10) }
    }

    @Test
    fun `where data costs money it is hardly tried after a few failures, also not by a new start`() = runBlocking {
        metered = true
        tries(3).let { assertTrue("$it", it in 4..6) }
        delay(100)
        io.mockk.clearMocks(api, answers = false)
        transfers()
        delay(300)
        coVerify(exactly = 0) { api.uploadKept(any(), any(), any(), any(), any()) }
    }

    /** So many notifications, a moment after the list says it. */
    private suspend fun org.robolectric.shadows.ShadowNotificationManager.becomes(n: Int) {
        runCatching { withTimeout(5_000) { while (size() != n) delay(20) } }
        assertEquals(allNotifications.map { it.extras.getCharSequence("android.title").toString() }.toString(), n, size())
    }

    @Test
    fun `Drive is full - said, kept and not sent again and again`() = runBlocking {
        org.robolectric.Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val told = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Ok(DUploadCheck(false, false, null))
        for ((code, http) in listOf("quota" to 507, "quota_exceeded" to 413)) {
            coEvery { api.uploadKept(any(), any(), any(), any(), any()) } returns DResult.Failed(code, http)
            val t = transfers()
            t.retryMs = 20
            t.save("voll")
            t.until { it.state == DriveTransfers.State.FAILED }
            delay(300)
            assertEquals("quota", t.uploads.value.last().code)
            assertEquals(listOf("bin", "json", "refused"), files())
            told.becomes(1)
            // a start says it in the list, not once more as a notification, and does not send it
            val again = transfers()
            again.until { it.kept }
            delay(100)
            coVerify(exactly = 1) { api.uploadKept(any(), any(), any(), any(), any()) }
            again.clearFinished()
            assertEquals(emptyList<String>(), files())
            told.becomes(0)
            io.mockk.clearMocks(api, answers = false)
        }
    }

    @Test
    fun `a file saved through the Files app is kept like a scan, malware goes and is told`() = runBlocking {
        org.robolectric.Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val told = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("forbidden", 403)
        val t = transfers()
        t.save("eins")
        t.until { it.kept }
        told.becomes(1)
        there()
        val again = transfers()
        again.until { it.kept }
        again.retry(again.uploads.value.single().id)
        again.until { it.state == DriveTransfers.State.SAME }
        assertEquals(emptyList<String>(), files())

        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed(com.gatecontrol.android.scan.MediaScanJson.INFECTED, 422)
        again.save("zwei")
        again.until { it.state == DriveTransfers.State.FAILED }
        assertEquals(emptyList<String>(), files())
        told.becomes(1)
    }

    /** A scan made while the sign-in cannot be read and no earlier one is known (the first start after the update). */
    private suspend fun unknown(): DriveTransfers {
        last.owner = null
        unreadable = true
        coEvery { api.uploadCheck(any(), any(), any(), any()) } answers {
            if (unreadable) DResult.NotConfigured else DResult.Ok(DUploadCheck(exists = false, same = true, node = null))
        }
        val t = transfers()
        t.retryMs = 50
        t.scan()
        withTimeout(5_000) { while (files().size < 2) delay(20) }
        delay(200)
        return t
    }

    @Test
    fun `nobody known, then readable again - it goes up, the clean-up of a start takes nothing`() = runBlocking {
        val t = unknown()
        unreadable = false
        t.dropFormer(setup.signIn().owner)
        t.until { it.state == DriveTransfers.State.SAME }
    }

    @Test
    fun `nobody known, then another start - the person is asked`() = runBlocking {
        // what an earlier run left: no owner, no token
        val file = File(context.cacheDir, "s.pdf").apply { writeText("Probe") }
        DriveWritten(dir).take(file, DriveWritten.Entry("a", "Scan.pdf", "application/pdf", 5, 1, "rename", null, false, true, owner = ""))
        there()
        val t = transfers()
        t.until { it.code == DriveWritten.WHOSE && it.kept }
        t.dropFormer(setup.signIn().owner)
        t.changed()
        assertEquals(listOf("bin", "json", "refused"), files())
        t.retry(t.uploads.value.single().id)
        t.until { it.state == DriveTransfers.State.SAME }
        assertEquals("the person said it is theirs", "Scan.pdf", t.uploads.value.single().name)
    }

    @Test
    fun `nobody known, then another account - never sent by itself, never deleted silently`() = runBlocking {
        org.robolectric.Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val told = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        val t = unknown()
        setup.save("https://two.example", "gc_two", 1)
        unreadable = false
        t.dropFormer(setup.signIn().owner)
        t.changed()
        t.until { it.code == DriveWritten.WHOSE && it.kept }
        delay(200)
        // somebody else reads this: no name, neither in the list nor in the notification
        val row = t.uploads.value.single()
        assertEquals("", row.name)
        assertTrue(row.writtenMs != null && row.total == 5L)
        told.becomes(1)
        val said = told.allNotifications.single().extras.let { "${it.getCharSequence("android.title")} ${it.getCharSequence("android.text")} ${it.getCharSequence("android.bigText")}" }
        assertFalse(said, "Scan" in said)
        assertTrue(said, "noch nicht gesendet" in said || "not been sent" in said)
        assertEquals(1, t.unsent())
        assertEquals(DriveTransfers.State.FAILED, t.uploads.value.single().state)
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

    @Test
    fun `while a scan of today waits the silence lasts an hour at most, otherwise six`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        val hour = 3_600_000L
        DriveWritten(dir).run { dir.mkdirs(); offline = 12 to 0L }
        val t = transfers()
        val plans = Plans(t)
        t.save("eins")
        t.until { it.code == "network_wait" }
        t.work()
        assertTrue("${plans.next}", plans.next!! in 5 * hour..6 * hour)
        // a scan comes into the long silence, and its own try stays without an answer too
        t.scan()
        withTimeout(5_000) { while (t.uploads.value.size < 2) delay(5) }
        t.work()
        assertTrue("${plans.next}", plans.next!! in hour * 9 / 10..hour)
        // the jobs achieve nothing for long: still not more
        DriveWritten(dir).idle = 20 to 0L
        t.work()
        assertTrue("${plans.next}", plans.next!! <= hour)
        assertTrue(DriveWritten(dir).offline.second - System.currentTimeMillis() <= hour)
    }

    @Test
    fun `a scan that waits for more than a day has the long pauses again`() = runBlocking {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Offline
        transfers().also { t -> t.scan(); t.until { it.code == "network_wait" } }
        val w = DriveWritten(dir)
        w.update(w.all().single().id) { it.copy(mtime = System.currentTimeMillis() - 25 * 3_600_000L) }
        w.offline = 12 to 0L
        val t = transfers()
        val plans = Plans(t)
        withTimeout(5_000) { while (t.uploads.value.firstOrNull()?.code != "network_wait") delay(5) }
        t.work()
        assertTrue("${plans.next}", plans.next!! > 5 * 3_600_000L)
    }
}
