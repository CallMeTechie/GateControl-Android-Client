package com.gatecontrol.android.ui.vault

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.ui.notizen.SafetyNumberDialog
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VVault
import com.gatecontrol.android.vault.VaultState
import com.gatecontrol.android.vault.VaultView
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** What the Vault says about a copy the server does not know. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp-xhdpi")
class VaultMissingUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val dropped = mutableListOf<String?>()

    private fun view(id: String, name: String, missing: Boolean = true, ended: Boolean = false) =
        VaultView(VVault(id, "shared", 1, "n", "manage", 1, "k", null, false, emptyList(), null, missing, ended), name)

    private fun show(dark: Boolean = false, content: @Composable () -> Unit) {
        rule.setContent {
            GateControlTheme(darkTheme = dark) {
                Surface(color = MaterialTheme.colorScheme.background) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } }
            }
        }
        rule.waitForIdle()
    }

    private fun shoot(name: String, dialog: Boolean = false) {
        val dir = System.getProperty("gc.filesShots")?.takeIf { it.isNotEmpty() } ?: return
        File(dir).mkdirs()
        val v = if (dialog) (rule.onNode(isDialog()).fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view.rootView else rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun entry(id: String, vault: String, title: String) = Entry(id, vault, 0, false, null, null, null, null, EntryData("note", title), pending = true)

    @Test
    fun `a missing and an ended vault are named, a listed one is not - what was never sent can be opened`() {
        val opened = mutableListOf<String>()
        show {
            VaultMissingNotices(
                null, listOf(view("a", "Familie"), view("b", "Verein", ended = true), view("c", "Arbeit", missing = false)),
                listOf(entry("1", "a", "Alarmcode"), entry("2", "b", "Kasse"), entry("3", "b", "Schlüssel")), { opened += it },
            ) { dropped += it }
        }
        rule.onNodeWithText("„Familie“ fehlt auf dem Server, deine Kopie ist noch da. Du kannst sie lesen, aber nicht ändern. Behalte sie: Ist der Tresor wieder da, geht alles von selbst weiter. 1 Änderung wurde nie gesendet.").assertIsDisplayed()
        rule.onNodeWithText("„Verein“ wurde beendet oder du bist nicht mehr dabei. 2 Änderungen wurden nie gesendet.").assertIsDisplayed()
        // removing is not offered at first sight
        rule.onNodeWithText("Kopie entfernen").assertDoesNotExist()
        shoot("vault-fehlt-hell")
        rule.onAllNodesWithText("Nie gesendete ansehen")[1].performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Alarmcode").assertDoesNotExist()
        rule.onNodeWithText("Schließen").assertIsDisplayed()
        shoot("vault-nie-gesendet-hell", dialog = true)
        rule.onNodeWithText("Kasse").performClick()
        assertEquals(listOf("2"), opened)
    }

    @Test
    fun `a copy goes only once the person ticked it, and the question names what was never sent`() {
        show { VaultMissingNotices(null, listOf(view("a", "Familie")), listOf(entry("1", "a", "Alarmcode")), {}) { dropped += it } }
        rule.onNodeWithText("Mehr").performClick()
        rule.onNodeWithText("Kopie entfernen").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Darunter ist 1 Änderung, die nie gesendet wurde. Sie ist danach weg.").assertIsDisplayed()
        rule.onAllNodesWithText("Kopie entfernen").onLast().assertIsNotEnabled()
        rule.onNodeWithText("Ich brauche diese Einträge nicht mehr").performClick()
        rule.waitForIdle()
        shoot("vault-entfernen-hell", dialog = true)
        rule.onAllNodesWithText("Kopie entfernen").onLast().assertIsEnabled().performClick()
        assertEquals(listOf<String?>("a"), dropped)
    }

    @Test
    fun `the whole account is missing - one notice, no vault is named`() {
        show(dark = true) { VaultMissingNotices(VaultState.GONE_NONE, emptyList(), emptyList(), {}) { dropped += it } }
        rule.onNodeWithText("Dein Vault fehlt auf dem Server, deine Kopie ist noch da. Du kannst sie lesen, aber gerade nichts ändern. Behalte sie: Ist er wieder da, geht alles von selbst weiter.").assertIsDisplayed()
        rule.onNodeWithText("Nie gesendete ansehen").assertDoesNotExist()
        shoot("vault-konto-fehlt-dunkel")
        rule.onNodeWithText("Mehr").performClick()
        rule.onNodeWithText("Kopie entfernen").performClick()
        rule.onNodeWithText("Abbrechen").performClick()
        assertEquals(emptyList<String?>(), dropped)
    }

    @Test
    fun `the safety number of this phone for the Tresor notebooks`() {
        show { SafetyNumberDialog("12345 67890 12345 67890") {} }
        rule.onNodeWithText("Sicherheitsnummer").assertIsDisplayed()
        rule.onNodeWithText("Zum Vergleichen, wenn ein anderes Gerät dieses bestätigt.").assertIsDisplayed()
        rule.onNodeWithText("12345 67890 12345 67890").assertIsDisplayed()
        shoot("notizen-sicherheitsnummer-hell", dialog = true)
    }
}
