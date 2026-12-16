package com.gatecontrol.android.ui.drive

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.drive.DFolder
import com.gatecontrol.android.drive.DMe
import com.gatecontrol.android.drive.DNode
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DriveOffline
import com.gatecontrol.android.drive.DriveOfflineStore
import com.gatecontrol.android.drive.DriveOps
import com.gatecontrol.android.drive.DriveSettings
import com.gatecontrol.android.drive.DriveTransfers
import com.gatecontrol.android.drive.DriveUploadNetwork
import com.gatecontrol.android.drive.vault.DriveVaultLocalEdit
import com.gatecontrol.android.drive.vault.DriveVaultLocalFolder
import com.gatecontrol.android.drive.vault.DriveVaultLocalItem
import com.gatecontrol.android.drive.vault.DriveVaultLocalStore
import com.gatecontrol.android.drive.vault.DriveVaultLocalTrashEntry
import com.gatecontrol.android.drive.vault.DriveVaultLock
import com.gatecontrol.android.drive.vault.DriveVaultMove
import com.gatecontrol.android.drive.vault.DriveVaultSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File

/**
 * A folder of a vault kept only on this phone has no trash, whatever the server can (also without `vaultPurge`): a
 * delete there is at once and for good, never into a trash here, and what an older version of the app put into its
 * trash goes for good when the page opens.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DriveVaultLocalNoTrashViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeEach fun setUp() = Dispatchers.setMain(dispatcher)

    private val models = mutableListOf<DriveVaultViewModel>()

    /** The page's steps on Dispatchers.IO end while Main still is the test's dispatcher (as in the move test). */
    @AfterEach fun tearDown() {
        models.forEach { it.viewModelScope.cancel() }
        val until = System.currentTimeMillis() + 5_000
        while (models.any { !it.viewModelScope.coroutineContext.job.isCompleted } && System.currentTimeMillis() < until) {
            dispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(2)
        }
        Dispatchers.resetMain()
    }

    private val vault = DVault("v".repeat(22), 5L, "a1", 1L, "nc", 1, null, false, emptyList(), 0)
    private val vaultNode = DNode(5, "a1", 1, "abcd".repeat(8), true, 0, null, null, 1, null, null, null, vaultId = vault.id, nameCipher = "nc")

    private val api = mockk<DriveApi>(relaxed = true).also {
        coEvery { it.vault(vault.id) } returns DResult.Ok(vault)
        coEvery { it.folder(any(), any(), any(), any(), any(), any()) } returns DResult.Ok(DFolder(vaultNode, emptyList(), "write", emptyList(), 0, null))
    }
    private val session = mockk<DriveVaultSession>(relaxed = true).also {
        every { it.unlocked(any()) } returns true
        every { it.locks } returns MutableSharedFlow()
        coEvery { it.open(any()) } returns DResult.Ok(DriveVaultSession.Access.Open)
        every { it.nameOf(any<DNode>()) } returns "Ordner"
        every { it.nameOf(any<DVault>()) } returns "Tresor"
    }
    private val lock = mockk<DriveVaultLock>(relaxed = true).also {
        coEvery { it.busy<Any?>(any()) } coAnswers { firstArg<suspend () -> Any?>().invoke() }
    }

    /** An older server: no `vaultPurge`. */
    private val me = MutableStateFlow<DMe?>(null)
    private val live = mockk<DriveLive>(relaxed = true).also {
        every { it.vault } returns MutableSharedFlow()
        every { it.changed } returns MutableSharedFlow()
        every { it.me } returns me
        every { it.ops } returns MutableSharedFlow()
    }

    /** The folder 40 kept here: one file (41) and an entry an older version put into its trash (42). */
    private val localStore = kotlin.io.path.createTempDirectory("vault-local").toFile().let { d ->
        DriveVaultLocalStore(File(d, "data"), File(d, "keys")).also {
            it.put(
                DriveVaultLocalFolder(
                    "srv", vault.id, 40, 5, "a1", null, "dev", DriveVaultLocalFolder.State.LOCAL, since = 1000, changedAt = 1000,
                    items = listOf(DriveVaultLocalItem(41, 40, false, "n", size = 1000)),
                    trash = listOf(DriveVaultLocalTrashEntry(42, 40, 2000, listOf(DriveVaultLocalItem(42, 40, false, "n", size = 500)))),
                ),
            )
        }
    }
    private val localEdit = mockk<DriveVaultLocalEdit>(relaxed = true).also {
        every { it.purgeNow(any(), any()) } returns DResult.Ok(Unit)
    }

    private fun TestScope.model(): DriveVaultViewModel {
        val vm = DriveVaultViewModel(
            context = mockk<Context>(relaxed = true),
            savedStateHandle = SavedStateHandle(mapOf("vault" to vault.id, "folder" to "40")),
            api = api,
            session = session,
            live = live,
            lock = lock,
            settings = mockk<DriveSettings>(relaxed = true),
            network = mockk<DriveUploadNetwork>().also { every { it.waitsForWifi() } returns false },
            ops = mockk<DriveOps>(relaxed = true),
            transfers = mockk<DriveTransfers>(relaxed = true),
            marks = mockk<DriveOffline>(relaxed = true).also { every { it.ids } returns MutableStateFlow(emptySet()) },
            offlineStore = mockk<DriveOfflineStore>(relaxed = true).also { every { it.copies } returns MutableStateFlow(emptyMap()) },
            vaultMove = DriveVaultMove(api, mockk(relaxed = true), dispatcher),
            localStore = localStore,
            localJobs = mockk<com.gatecontrol.android.drive.vault.DriveVaultLocalJobs>(relaxed = true).also {
                every { it.progress } returns MutableStateFlow(emptyMap())
            },
            localEdit = localEdit,
            localBackup = mockk(relaxed = true),
            vaultDelete = mockk<com.gatecontrol.android.drive.vault.DriveVaultDelete>(relaxed = true).also {
                every { it.gone } returns MutableSharedFlow()
                every { it.deletedHere(any()) } returns false
            },
        )
        models += vm
        val until = System.currentTimeMillis() + 5_000
        while (vm.ui.value !is DriveVaultViewModel.Ui.Ready && System.currentTimeMillis() < until) {
            advanceUntilIdle()
            Thread.sleep(5)
        }
        advanceUntilIdle()
        return vm
    }

    @Test
    fun `opening the folder empties what an older version left in its trash, without vaultPurge`() = runTest(dispatcher) {
        val vm = model()
        val ready = vm.ui.value as? DriveVaultViewModel.Ui.Ready
        assertNotNull(ready?.local)
        assertTrue(localStore.get(40)!!.trash.isEmpty())
        assertEquals(listOf(41L), localStore.get(40)!!.items.map { it.id })
    }

    @Test
    fun `a delete in the folder is at once and for good, never into a trash, without vaultPurge`() = runTest(dispatcher) {
        val vm = model()
        val file = (vm.ui.value as DriveVaultViewModel.Ui.Ready).folder.items.first { it.id == 41L }
        vm.deleteLocal(file)
        val until = System.currentTimeMillis() + 5_000
        while (vm.message.value == null && System.currentTimeMillis() < until) {
            advanceUntilIdle()
            Thread.sleep(5)
        }
        verify(exactly = 1) { localEdit.purgeNow(40, 41) }
        verify(exactly = 0) { localEdit.delete(any(), any()) }
        assertEquals("done_purge", vm.message.value)
    }
}
