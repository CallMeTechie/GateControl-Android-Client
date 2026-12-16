package com.gatecontrol.android.ui.drive

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.drive.DArea
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultSummary
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Tresor löschen" on the phone (the approved draft without a trash): the vault's sheet from the menu, the question with
 * the name to type ("Endgültig löschen" only once it fits), the shared vault, the recovery key, and "Noch nicht
 * möglich".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h891dp")
class DriveVaultDeleteUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val vaultId = "Vt9bJm0n2QwErTyUiOpAsD"
    private val vault = DVault(vaultId, 3, "mine:1", null, null, 1, null, false, emptyList(), 0)

    private fun summary(scope: String = "mine", people: Int = 1, keyless: Boolean = false) =
        DVaultSummary(vaultId, 3, "$scope:1", scope, 214, 9, 1_800_000_000, people, 2, keyless, true, setOf("device", "recovery"), emptyList())

    private fun page(block: @Composable () -> Unit) {
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                Column(Modifier.testTag("shot").background(MaterialTheme.colorScheme.background).padding(16.dp)) { block() }
            }
        }
        settle()
    }

    private fun settle() = rule.waitForIdle()

    @Test
    fun `1 the sheet of a vault - open, export, delete in red`() {
        val clicked = mutableListOf<String>()
        page {
            VaultActionsContent(
                title = "Alte Unterlagen",
                subtitle = "Privat · gesperrt",
                onOpen = { clicked += "open" },
                onExport = { clicked += "export" },
                onDelete = { clicked += "delete" },
                onDismiss = { clicked += "dismiss" },
            )
        }
        rule.onNodeWithText("Öffnen").assertExists()
        rule.onNodeWithText("Sicherung exportieren").assertExists()
        rule.onNodeWithText("Sofort und unwiderruflich").assertExists()
        rule.onNodeWithText("Tresor löschen …").performClick()
        assertEquals(listOf("dismiss", "delete"), clicked)
    }

    @Test
    fun `1b without the feature and without folders here - open only`() {
        page { VaultActionsContent("Ausweise", "Mit Familie geteilt · gesperrt", onOpen = {}, onExport = null, onDelete = null, onDismiss = {}) }
        rule.onNodeWithText("Öffnen").assertExists()
        rule.onNodeWithText("Tresor löschen …").assertDoesNotExist()
        rule.onNodeWithText("Sicherung exportieren").assertDoesNotExist()
    }

    /**
     * The question's body and its button, as the dialog shows them (a text field inside a dialog window never lets
     * Compose get idle under Robolectric, so the parts are drawn on the page itself).
     */
    @Composable
    private fun Question(step: DriveVaultDeleteViewModel.Step.Confirm, area: DArea? = null, onType: (String) -> Unit = {}, onSend: () -> Unit = {}) {
        Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
            VaultDeleteContent(step, area, byName = com.gatecontrol.android.drive.vault.DriveVaultDeleteLogic.byName(step.way) && step.name != null, onType = onType, onRecovery = {})
            VaultDeleteGoButton(step, onSend)
        }
    }

    private fun nameField() = rule.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("vault-delete-name")))

    @Test
    fun `2 private - the name typed enables Endgueltig loeschen, no trash is promised`() {
        var step by mutableStateOf(DriveVaultDeleteViewModel.Step.Confirm(vault, summary(), "device", "Alte Unterlagen", "Alte Unterlagen"))
        var sent = 0
        page {
            Question(step, onType = { step = step.copy(typed = it) }, onSend = { sent++ })
        }
        rule.onNodeWithText("Zur Bestätigung den Namen eintippen").assertExists()
        rule.onNodeWithText("214 Dateien", substring = true).assertExists()
        rule.onNodeWithText("Privat · nur deine Geräte haben den Schlüssel").assertExists()
        rule.onNodeWithText("sofort und unwiderruflich", substring = true).assertExists()
        rule.onNodeWithText("30 Tage", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Papierkorb", substring = true).assertExists() // "Es gibt keinen Papierkorb"
        rule.onNodeWithText("Endgültig löschen").assertIsNotEnabled()
        nameField().performTextInput("Alte Unterlagen")
        settle()
        rule.onNodeWithText("Endgültig löschen").assertIsEnabled().performClick()
        assertEquals(1, sent)
    }

    @Test
    fun `3 shared - for everyone, with the number of people`() {
        page {
            Question(
                DriveVaultDeleteViewModel.Step.Confirm(vault, summary("family", people = 4), "device", "Ausweise", "Ausweise", typed = "Auswei"),
                area = DArea("family:1", "family", "Familie", "write", "member", 1, false),
            )
        }
        rule.onNodeWithText("Mit Familie geteilt · 4 Personen mit freigegebenem Gerät").assertExists()
        rule.onNodeWithText("für alle", substring = true).assertExists()
        rule.onNodeWithText("Endgültig löschen").assertIsNotEnabled()
    }

    @Test
    fun `without the key - the recovery key and LOESCHEN, the error said`() {
        page {
            Question(DriveVaultDeleteViewModel.Step.Confirm(vault, summary(), "recovery", null, "LÖSCHEN", typed = "LÖSCHEN", error = "vault_delete_recovery"))
        }
        rule.onNodeWithText("Zur Bestätigung „LÖSCHEN“ eintippen").assertExists()
        rule.onNodeWithText("Wiederherstellungsschlüssel").assertExists()
        rule.onNodeWithText("Dieser Wiederherstellungsschlüssel passt nicht zu diesem Tresor.").assertExists()
        // the key's field is empty: not yet
        rule.onNodeWithText("Endgültig löschen").assertIsNotEnabled()
    }

    @Test
    fun `a manager without devices - the keyless text`() {
        page {
            Question(DriveVaultDeleteViewModel.Step.Confirm(vault, summary(keyless = true).copy(ways = setOf("manage")), "manage", null, "LÖSCHEN", typed = "LÖSCHEN"))
        }
        rule.onNodeWithText("Kein Gerät ist mehr freigegeben").assertExists()
        rule.onNodeWithText("Als Verwalter", substring = true).assertExists()
        rule.onNodeWithText("Offline-Kopien", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Endgültig löschen").assertIsEnabled()
    }

    @Test
    fun `Drive 1_37 - member - LOESCHEN typed is enough, this phone need not be approved`() {
        page {
            Question(DriveVaultDeleteViewModel.Step.Confirm(vault, summary().copy(ways = setOf("device", "member")), "member", null, "LÖSCHEN", typed = "LÖSCHEN"))
        }
        rule.onNodeWithText("Zur Bestätigung „LÖSCHEN“ eintippen").assertExists()
        rule.onNodeWithText("Eines deiner Geräte ist für diesen Tresor freigegeben", substring = true).assertExists()
        rule.onNodeWithText("Wiederherstellungsschlüssel").assertDoesNotExist()
        rule.onNodeWithText("Endgültig löschen").assertIsEnabled()
    }

    @Test
    fun `Drive 1_37 - member with the vault open here - its name is typed`() {
        page {
            Question(DriveVaultDeleteViewModel.Step.Confirm(vault, summary().copy(ways = setOf("member")), "member", "Ausweise", "Ausweise"))
        }
        rule.onNodeWithText("Zur Bestätigung den Namen eintippen").assertExists()
        rule.onNodeWithText("Endgültig löschen").assertIsNotEnabled()
    }

    @Test
    fun `Drive 1_37 - a manager while devices are approved - for everyone, not the keyless text`() {
        page {
            Question(DriveVaultDeleteViewModel.Step.Confirm(vault, summary("family", people = 3).copy(ways = setOf("manage")), "manage", null, "LÖSCHEN", typed = "LÖSCHEN"))
        }
        rule.onNodeWithText("Als Verwalter dieses Bereichs kannst du den Tresor löschen", substring = true).assertExists()
        rule.onNodeWithText("Für diesen Tresor ist kein Gerät mehr freigegeben", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Offline-Kopien", substring = true).assertExists()
        rule.onNodeWithText("Endgültig löschen").assertIsEnabled()
    }

    @Test
    fun `5 not possible yet - the folders and their devices, Zu den Ordnern`() {
        var went = false
        page {
            VaultDeleteBlockedDialog(
                listOf(
                    DriveVaultDeleteViewModel.BlockedFolder(12, 3, "Steuer 2019", "Pixel 8", here = false),
                    DriveVaultDeleteViewModel.BlockedFolder(13, 3, "Kontoauszüge", "Handy", here = true),
                    DriveVaultDeleteViewModel.BlockedFolder(14, 3, null, null, here = false),
                ),
                onFolders = { went = true },
                onDismiss = {},
            )
        }
        rule.onNodeWithText("Noch nicht möglich").assertExists()
        rule.onNodeWithText("nur auf Pixel 8").assertExists()
        rule.onNodeWithText("nur auf diesem Gerät").assertExists()
        rule.onNodeWithText("Verschlüsselter Ordner").assertExists()
        rule.onNodeWithText("nur auf einem Gerät").assertExists()
        rule.onNodeWithText("Zu den Ordnern").performClick()
        assertTrue(went)
    }
}
