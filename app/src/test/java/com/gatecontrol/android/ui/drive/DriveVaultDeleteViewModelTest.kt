package com.gatecontrol.android.ui.drive

import android.content.Context
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultBlocking
import com.gatecontrol.android.drive.DVaultDeleted
import com.gatecontrol.android.drive.DVaultSummary
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DriveSettings
import com.gatecontrol.android.drive.DriveSettingsValues
import com.gatecontrol.android.drive.vault.DriveVaultDelete
import com.gatecontrol.android.drive.vault.DriveVaultDeleteLogic
import com.gatecontrol.android.drive.vault.DriveVaultSession
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The dialog of "Tresor löschen": the summary decides the way (this device after unlocking, the manager's word, the
 * recovery key), folders kept on one device stop it, the button follows what is typed, and the outcome closes it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DriveVaultDeleteViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeEach fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach fun tearDown() = Dispatchers.resetMain()

    private val vaultId = "Vt9bJm0n2QwErTyUiOpAsD"
    private val me = "a7K-bh8_xeRZDI08-8JcCw"
    private val vault = DVault(vaultId, 3, "mine:1", null, "nc", 1, null, false, emptyList(), 0)

    private fun summary(ways: Set<String>, keyless: Boolean = false, local: List<DVaultBlocking> = emptyList()) =
        DVaultSummary(vaultId, 3, "mine:1", "mine", 214, 9, 1_800_000_000, 1, 2, keyless, true, ways, local)

    private val delete = mockk<DriveVaultDelete>(relaxed = true)
    private val session = mockk<DriveVaultSession>(relaxed = true).also {
        every { it.deviceId() } returns me
        every { it.nameOf(any<DVault>()) } returns "Alte Unterlagen"
        every { it.unlocked(vaultId) } returns true
        every { it.deviceKeyNeedsAuth() } returns true
    }
    private val settings = mockk<DriveSettings>().also { every { it.current } returns DriveSettingsValues() }
    private val live = mockk<DriveLive>(relaxed = true).also { every { it.me } returns MutableStateFlow(null) }

    private fun model(secure: Boolean = true) = DriveVaultDeleteViewModel(mockk<Context>(relaxed = true), delete, session, settings, live).also { it.secure = { secure } }

    @Test
    fun `this device, open - the name is typed, then it goes`() = runTest(dispatcher) {
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("device", "recovery")))
        coEvery { delete.approvedHere(vault) } returns true
        coEvery { delete.delete(vault, "device", null) } returns DriveVaultDelete.Outcome.Deleted(DVaultDeleted(vaultId, 3, 214, 9, 1, "device"))
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        val c = vm.step.value as DriveVaultDeleteViewModel.Step.Confirm
        assertEquals("device", c.way)
        assertEquals("Alte Unterlagen", c.word)
        assertFalse(c.ready)
        vm.type("Alte Unterl")
        assertFalse((vm.step.value as DriveVaultDeleteViewModel.Step.Confirm).ready)
        vm.send()
        coVerify(exactly = 0) { delete.delete(any(), any(), any()) }
        vm.type("Alte Unterlagen")
        assertTrue((vm.step.value as DriveVaultDeleteViewModel.Step.Confirm).ready)
        assertTrue(vm.needsAuthToSend())
        vm.send()
        assertTrue((vm.step.value as DriveVaultDeleteViewModel.Step.Confirm).sending)
        // no closing while it is under way
        vm.dismiss()
        assertTrue(vm.step.value is DriveVaultDeleteViewModel.Step.Confirm)
        advanceUntilIdle()
        assertNull(vm.step.value)
        assertEquals(DriveVaultDeleteViewModel.Done("Alte Unterlagen"), vm.done.value)
    }

    @Test
    fun `this device, locked - unlocked as usual first`() = runTest(dispatcher) {
        every { session.unlocked(vaultId) } returns false
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("device")))
        coEvery { delete.approvedHere(vault) } returns true
        coEvery { session.open(vault) } returns DResult.Ok(DriveVaultSession.Access.Open)
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        assertTrue(vm.step.value is DriveVaultDeleteViewModel.Step.Unlock)
        vm.unlocked()
        advanceUntilIdle()
        coVerify { session.protectDeviceKey(true) }
        assertEquals("Alte Unterlagen", (vm.step.value as DriveVaultDeleteViewModel.Step.Confirm).word)
    }

    @Test
    fun `Drive 1_37 - this phone not approved, another device of mine is - LOESCHEN, no key, no proof`() = runTest(dispatcher) {
        every { session.nameOf(any<DVault>()) } returns null
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("device", "member", "recovery")))
        coEvery { delete.approvedHere(vault) } returns false
        coEvery { delete.delete(vault, "member", null) } returns DriveVaultDelete.Outcome.Deleted(DVaultDeleted(vaultId, 3, 214, 9, 1, "member"))
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        val c = vm.step.value as DriveVaultDeleteViewModel.Step.Confirm
        assertEquals("member", c.way)
        assertEquals("LÖSCHEN", c.word)
        vm.type("LÖSCHEN")
        assertTrue((vm.step.value as DriveVaultDeleteViewModel.Step.Confirm).ready)
        assertFalse(vm.needsAuthToSend())
        vm.send()
        advanceUntilIdle()
        coVerify { delete.delete(vault, "member", null) }
        assertNull(vm.step.value)
    }

    @Test
    fun `no key here - the recovery key and LOESCHEN`() = runTest(dispatcher) {
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("device", "recovery")))
        coEvery { delete.approvedHere(vault) } returns false
        coEvery { delete.delete(vault, "recovery", any()) } returns DriveVaultDelete.Outcome.Failed(DriveVaultDeleteLogic.ERR_RECOVERY)
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        val c = vm.step.value as DriveVaultDeleteViewModel.Step.Confirm
        assertEquals("recovery", c.way)
        assertNull(c.name)
        assertEquals("LÖSCHEN", c.word)
        vm.type("LÖSCHEN")
        assertFalse((vm.step.value as DriveVaultDeleteViewModel.Step.Confirm).ready)
        vm.typeRecovery("R30W-5GY4")
        assertFalse(vm.needsAuthToSend())
        vm.send()
        advanceUntilIdle()
        val after = vm.step.value as DriveVaultDeleteViewModel.Step.Confirm
        assertEquals(DriveVaultDeleteLogic.ERR_RECOVERY, after.error)
        assertFalse(after.sending)
        coVerify { delete.delete(vault, "recovery", "R30W-5GY4") }
        // typing again clears the error
        vm.typeRecovery("R30W-5GY5")
        assertNull((vm.step.value as DriveVaultDeleteViewModel.Step.Confirm).error)
    }

    @Test
    fun `a manager of a vault without devices types LOESCHEN`() = runTest(dispatcher) {
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("manage"), keyless = true))
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        val c = vm.step.value as DriveVaultDeleteViewModel.Step.Confirm
        assertEquals("manage", c.way)
        assertEquals("LÖSCHEN", c.word)
    }

    @Test
    fun `folders kept on one device - Noch nicht moeglich with their names and devices`() = runTest(dispatcher) {
        every { session.nameOfCipherOrNull(vaultId, "c1") } returns "Steuer 2019"
        every { session.nameOfCipherOrNull(vaultId, "c2") } returns null
        val local = listOf(
            DVaultBlocking(12, 3, "c1", 1, "b".repeat(22), "Pixel 8", "android", "local"),
            DVaultBlocking(13, 3, "c2", 1, me, "Dieses Handy", "android", "local"),
        )
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("device"), local = local))
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        val b = vm.step.value as DriveVaultDeleteViewModel.Step.Blocked
        assertEquals(listOf("Steuer 2019", null), b.folders.map { it.name })
        assertEquals(listOf(false, true), b.folders.map { it.here })
        assertEquals("Pixel 8", b.folders[0].device)
        vm.dismiss()
        assertNull(vm.step.value)
    }

    @Test
    fun `no way for this person - said plainly`() = runTest(dispatcher) {
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("device")))
        coEvery { delete.approvedHere(vault) } returns true
        val vm = model(secure = false)
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        assertEquals(DriveVaultDeleteViewModel.Step.Refused(DriveVaultDeleteViewModel.NOT_ALLOWED), vm.step.value)
    }

    @Test
    fun `the vault gone already - forgotten and said`() = runTest(dispatcher) {
        coEvery { delete.summary(vaultId) } returns DResult.Failed("not_found", 404)
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        assertEquals(DriveVaultDeleteViewModel.Step.Refused(DriveVaultDeleteLogic.ERR_GONE), vm.step.value)
        coVerify { delete.forget(vaultId) }
    }

    @Test
    fun `local_only at the delete itself - the folders`() = runTest(dispatcher) {
        coEvery { delete.summary(vaultId) } returns DResult.Ok(summary(setOf("manage"), keyless = true))
        coEvery { delete.delete(vault, "manage", null) } returns DriveVaultDelete.Outcome.Blocked(listOf(DVaultBlocking(12, 3, null, 1, null, null, null, "moving")))
        val vm = model()
        vm.start(vault, "LÖSCHEN")
        advanceUntilIdle()
        vm.type("LÖSCHEN")
        vm.send()
        advanceUntilIdle()
        assertEquals(12L, (vm.step.value as DriveVaultDeleteViewModel.Step.Blocked).folders.single().nodeId)
    }
}
