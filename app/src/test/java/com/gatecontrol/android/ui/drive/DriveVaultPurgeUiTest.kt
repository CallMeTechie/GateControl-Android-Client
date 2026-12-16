package com.gatecontrol.android.ui.drive

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.drive.DMe
import com.gatecontrol.android.drive.DNode
import com.gatecontrol.android.drive.DTimeTravelPreview
import com.gatecontrol.android.drive.DTimeTravelResult
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DriveOps
import com.gatecontrol.android.drive.DriveTimeTravel
import com.gatecontrol.android.drive.DriveTransfers
import com.gatecontrol.android.ui.theme.GateControlTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Drive 1.37 (`vaultPurge`) on the phone: a delete in a vault is called "Endgültig löschen" and warns that there is no
 * trash and no undo — one item, a selection (and its snackbar without "Rückgängig"), a placeholder of "Nur auf diesem
 * Gerät", the time travel of a vault's folder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de")
class DriveVaultPurgeUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val vault = "Vt9bJm0n2QwErTyUiOpAsD"

    private fun node(id: Long, dir: Boolean = false) = DNode(id, "mine:1", 2, "a".repeat(32), dir, 100, null, null, 1, null, null, null, vaultId = vault, nameCipher = "c")

    @Test
    fun `one file - endgueltig loeschen, no trash, no undo`() {
        var yes = 0
        rule.setContent { GateControlTheme { VaultPurgeDialog("Pass.pdf", isDir = false, onConfirm = { yes++ }, onDismiss = {}) } }
        rule.onNodeWithText("„Pass.pdf“ endgültig löschen?").assertExists()
        rule.onNodeWithText("Im Tresor gibt es keinen Papierkorb", substring = true).assertExists()
        rule.onNodeWithText("nicht rückgängig machen", substring = true).assertExists()
        rule.onNodeWithText("In den Papierkorb").assertDoesNotExist()
        rule.onNodeWithText("Endgültig löschen").performClick()
        assertEquals(1, yes)
    }

    @Test
    fun `a folder - with everything in it`() {
        rule.setContent { GateControlTheme { VaultPurgeDialog("Steuer", isDir = true, onConfirm = {}, onDismiss = {}) } }
        rule.onNodeWithText("mit allem, was darin liegt", substring = true).assertExists()
    }

    @Test
    fun `kept only on this phone - no trash of its own any more`() {
        rule.setContent { GateControlTheme { VaultPurgeDialog("Scan.pdf", isDir = false, local = true, onConfirm = {}, onDismiss = {}) } }
        rule.onNodeWithText("keine Kopie auf dem Server", substring = true).assertExists()
        rule.onNodeWithText("30 Tage", substring = true).assertDoesNotExist()
    }

    private fun vaultBulk(): DriveBulkActions {
        val me = DMe(1, "Anna", "family", true, null, emptyList(), 0, null, null, emptyMap(), features = setOf(DMe.FEATURE_BULK, DMe.FEATURE_VAULT_PURGE))
        val live = mockk<DriveLive>(relaxed = true).also {
            every { it.me } returns MutableStateFlow<DMe?>(me)
            every { it.ops } returns MutableSharedFlow()
        }
        val items = listOf(node(10), node(11))
        return DriveBulkActions(
            context = ctx,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            api = mockk<DriveApi>(relaxed = true),
            ops = mockk<DriveOps>(relaxed = true),
            transfers = mockk<DriveTransfers>(relaxed = true),
            live = live,
            items = { items },
            vaultId = vault,
            nameOf = { "Datei ${it.id}" },
        )
    }

    @Test
    fun `a selection in a vault - asked first, endgueltig`() {
        val bulk = vaultBulk()
        bulk.allOrNone()
        bulk.delete()
        rule.setContent { GateControlTheme { DriveBulkHost(bulk, remember { SnackbarHostState() }) } }
        rule.onNodeWithText("2 Elemente endgültig löschen?").assertExists()
        rule.onNodeWithText("Im Tresor gibt es keinen Papierkorb", substring = true).assertExists()
        rule.onNodeWithText("Ohne Drive 1.12", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("bulk-delete-go").assertExists()
        rule.onNodeWithText("Endgültig löschen").assertExists()
    }

    @Test
    fun `the snackbar after it - endgueltig geloescht`() {
        assertEquals("2 Elemente endgültig gelöscht", snackText(ctx, DriveBulkActions.Snack(DriveBulkActions.KIND_PURGE, 2)))
        assertEquals("1 Element in den Papierkorb", snackText(ctx, DriveBulkActions.Snack("trash", 1)))
    }

    @Test
    fun `Platzhalter entfernen - for good`() {
        rule.setContent { GateControlTheme { VaultForgetDialog("Steuer", "Pixel 8", onConfirm = {}, onDismiss = {}, purge = true) } }
        rule.onNodeWithText("Der Platzhalter wird endgültig gelöscht", substring = true).assertExists()
    }

    @Test
    fun `the time travel of a vault's folder - the preview warns, new files go for good`() {
        val t = DriveTimeTravel(
            folder = node(3, dir = true).copy(name = "Tresor"),
            step = DriveTimeTravel.Step.PREVIEW,
            atMs = 1_700_000_000_000,
            preview = DTimeTravelPreview(null, null, restore = 1, revert = 0, trash = 2, move = 0, sample = emptyList(), limited = false, forGood = true),
        )
        rule.setContent { GateControlTheme { TimeTravelDialogs(t, onPick = {}, onRepick = {}, onRun = {}, onUndo = {}, onClose = {}) } }
        rule.onNodeWithText("• 2 seither neue Dateien werden endgültig gelöscht").assertExists()
        rule.onNodeWithText("Im Tresor gibt es keinen Papierkorb", substring = true).assertExists()
        rule.onNodeWithText("Nichts wird endgültig gelöscht", substring = true).assertDoesNotExist()
    }

    @Test
    fun `the time travel's result - endgueltig geloescht, Rueckgaengig brings it not back`() {
        val t = DriveTimeTravel(
            folder = node(3, dir = true).copy(name = "Tresor"),
            step = DriveTimeTravel.Step.DONE,
            atMs = 1_700_000_000_000,
            preview = DTimeTravelPreview(null, null, restore = 0, revert = 0, trash = 2, move = 0, sample = emptyList(), limited = false, forGood = true),
            result = DTimeTravelResult(at = null, before = "2026-12-01T10:00:00Z", restored = 0, reverted = 0, trashed = 2, moved = 0, failed = 0),
        )
        rule.setContent { GateControlTheme { TimeTravelDialogs(t, onPick = {}, onRepick = {}, onRun = {}, onUndo = {}, onClose = {}) } }
        rule.onNodeWithText("• Endgültig gelöscht: 2").assertExists()
        rule.onNodeWithText("Endgültig Gelöschtes bringt „Rückgängig“ nicht zurück.").assertExists()
    }
}
