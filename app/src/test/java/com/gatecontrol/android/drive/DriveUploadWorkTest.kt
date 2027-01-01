package com.gatecontrol.android.drive

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.signIn
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The job against the real WorkManager: what it does when it is ended or replaced, and how often it comes back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DriveUploadWorkTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    @Volatile private var unreadable = false
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { if (unreadable) secondArg() else stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val setup = SetupRepository(secure).apply { save("https://one.example", "gc_one", 1) }
    private val api = mockk<DriveApi>(relaxed = true)
    @Volatile private var wifiOnly = false
    private val runs = AtomicInteger()
    private lateinit var transfers: DriveTransfers
    private val workers = Executors.newFixedThreadPool(4)

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(workers).setTaskExecutor(Executors.newSingleThreadExecutor()).build())
        transfers = DriveTransfers(
            context, api, mockk(relaxed = true), mockk(relaxed = true),
            mockk<DriveLive>(relaxed = true) { every { locked } returns MutableStateFlow(false); coEvery { supports(any()) } returns false }, mockk(relaxed = true),
            mockk<DriveUploadNetwork>(relaxed = true) {
                every { allowed } returns MutableStateFlow(true); every { better } returns MutableStateFlow(0)
                every { waitsForWifi() } answers { wifiOnly }; every { online() } returns true; every { unmetered() } returns true
            },
            mockk(relaxed = true), setup,
        )
        DriveUploadWork.transfers = { runs.incrementAndGet(); transfers }
    }

    @After
    fun tearDown() {
        workers.shutdownNow()
    }

    private val manager get() = WorkManager.getInstance(context)
    private fun jobs(): List<WorkInfo> = manager.getWorkInfosForUniqueWork(DriveUploadWork.NEXT).get()
    private fun planned(): WorkInfo? = jobs().firstOrNull { it.state == WorkInfo.State.ENQUEUED }
    /** Android has a network for whatever is planned (one replaced in this very moment is no longer known). */
    private fun network() = jobs().filter { it.state == WorkInfo.State.ENQUEUED }.forEach {
        try {
            WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(it.id)
        } catch (_: IllegalArgumentException) {
            Unit
        } catch (_: IllegalStateException) {
            // replaced a moment later, between being looked up and started
            Unit
        }
    }
    private fun scan(name: String) = transfers.uploadWritten(File(context.cacheDir, name).apply { writeText(name) }, name, null, 5, DriveLogic.ON_CONFLICT_RENAME, scan = true)
    private suspend fun until(what: () -> Boolean) = withTimeout(10_000) { while (!what()) delay(10) }
    private fun state(name: String) = transfers.uploads.value.firstOrNull { it.name == name }?.state

    @Test
    fun `another scan takes the place of the running job - the upload under way is not cut off`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        // what waited is first sent by the job itself
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("http_500", 500)
        scan("erster.pdf")
        until { transfers.uploads.value.singleOrNull()?.code == "network_wait" }
        coEvery { api.uploadCheck(any(), any(), any(), any()) } coAnswers {
            val name = secondArg<String>()
            if (name == "erster.pdf") gate.await()
            sent += name
            DResult.Ok(DUploadCheck(exists = false, same = true, node = null))
        }
        DriveWritten(File(context.noBackupFilesDir, "drive-written")).rest = 1 to 1L
        DriveUploadWork.plan(context, 0)
        network()
        until { jobs().any { it.state == WorkInfo.State.RUNNING } && state("erster.pdf") == DriveTransfers.State.RUNNING }
        scan("zweiter.pdf")
        network()
        delay(300)
        gate.complete(Unit)
        until { state("erster.pdf") == DriveTransfers.State.SAME && state("zweiter.pdf") == DriveTransfers.State.SAME }
        assertEquals("each once, in order", listOf("erster.pdf", "zweiter.pdf"), sent.toList())
        assertEquals(0, transfers.unsent())
    }

    @Test
    fun `Android ends the job in the middle - the upload goes on, the file is in the queue all the time`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val begun = AtomicInteger()
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.Failed("http_500", 500)
        scan("s.pdf")
        until { transfers.uploads.value.singleOrNull()?.code == "network_wait" }
        // its pause is over: now it is the job that starts the upload
        DriveWritten(File(context.noBackupFilesDir, "drive-written")).rest = 1 to 1L
        coEvery { api.uploadCheck(any(), any(), any(), any()) } coAnswers { begun.incrementAndGet(); gate.await(); DResult.Ok(DUploadCheck(exists = false, same = true, node = null)) }
        DriveUploadWork.plan(context, 0)
        network()
        until { begun.get() == 1 }
        manager.cancelUniqueWork(DriveUploadWork.NEXT).result.get()
        delay(300)
        assertEquals(1, transfers.unsent())
        assertEquals(DriveTransfers.State.RUNNING, state("s.pdf"))
        gate.complete(Unit)
        until { state("s.pdf") == DriveTransfers.State.SAME }
        assertEquals(1, begun.get())
    }

    /** With Android's conditions always met: how often the job runs in two seconds, and for when the next is planned. */
    private fun circle(): Pair<Int, Long> = runBlocking {
        runs.set(0)
        val end = System.nanoTime() + 2_000_000_000
        while (System.nanoTime() < end) { network(); delay(5) }
        runs.get() to (planned()?.initialDelayMillis ?: -1)
    }

    @Test
    fun `the sign-in stays unreadable - no circle of jobs`() {
        coEvery { api.uploadCheck(any(), any(), any(), any()) } returns DResult.NotConfigured
        unreadable = true
        scan("s.pdf")
        val (n, next) = circle()
        assertTrue("$n runs", n <= 2)
        assertTrue("$next", next >= 30_000)
        assertEquals(1, runBlocking { transfers.unsent() })
    }

    @Test
    fun `the app takes the network for one that costs, Android does not - no circle of jobs`() {
        wifiOnly = true
        scan("s.pdf")
        val (n, next) = circle()
        assertTrue("$n runs", n <= 2)
        assertTrue("$next", next >= 30_000)
        assertEquals(setup.signIn().owner, DriveWritten(File(context.noBackupFilesDir, "drive-written")).all().single().owner)
    }
}
