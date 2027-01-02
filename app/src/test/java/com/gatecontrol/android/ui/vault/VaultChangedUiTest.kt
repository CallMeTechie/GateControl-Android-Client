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
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The question when an entry changed while its form was open. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp-xhdpi")
class VaultChangedUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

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
        rule.waitForIdle()
        val v = if (dialog) (rule.onNode(isDialog()).fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view.rootView else rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val decided = mutableListOf<VaultRepository.Keep?>()
    private val mine = EntryData("login", "Streaming", fields = mapOf("username" to "anna", "password" to "neu-von-hier"))
    private val now = Entry("e", "v", 2, false, null, null, 8, "PC", mine.copy(fields = mapOf("username" to "anna.b", "password" to "neu-vom-pc")))

    private fun ask(changed: VaultRepository.Save.Changed, dark: Boolean = false) {
        show(dark) { VaultChangedDialog(changed, mine, "Anna hat diesen Eintrag geändert, während du ihn bearbeitet hast.", onLater = { decided += null }, onKeep = { decided += it }) }
    }

    @Test
    fun `both values are shown, the password only on request`() {
        ask(VaultRepository.Save.Changed(listOf("fields.username", "fields.password"), now))
        rule.onNodeWithText("anna.b").assertIsDisplayed()
        rule.onNodeWithText("neu-vom-pc").assertDoesNotExist()
        shoot("vault-inzwischen-geaendert-hell", dialog = true)
        rule.onNodeWithText("Anzeigen").performClick()
        rule.onNodeWithText("neu-vom-pc").assertIsDisplayed()
        rule.onNodeWithText("neu-von-hier").assertIsDisplayed()
        for (b in listOf("Beide behalten", "Meine Eingabe nehmen", "Weiter bearbeiten")) rule.onNodeWithText(b).performClick()
        assertEquals(listOf(VaultRepository.Keep.COPY, VaultRepository.Keep.MINE, null), decided)
    }

    @Test
    fun `the same in the dark`() {
        ask(VaultRepository.Save.Changed(listOf("fields.username", "fields.password"), now), dark = true)
        shoot("vault-inzwischen-geaendert-dunkel", dialog = true)
    }

    @Test
    fun `deleted meanwhile - the input can become an entry of its own`() {
        ask(VaultRepository.Save.Changed(emptyList(), null))
        rule.onNodeWithText("Der Eintrag wurde inzwischen endgültig gelöscht. Du kannst deine Fassung als neuen Eintrag sichern.").assertIsDisplayed()
        rule.onNodeWithText("Meine Eingabe nehmen").assertDoesNotExist()
        shoot("vault-inzwischen-geloescht-hell", dialog = true)
        rule.onNodeWithText("Als neuen Eintrag sichern").performClick()
        assertEquals(listOf<VaultRepository.Keep?>(VaultRepository.Keep.COPY), decided)
    }

    private val key = "ABCD-EFGH-JKMN-PQRS-TVWX-YZ23-4567-89AB"

    private val how = androidx.compose.runtime.mutableStateOf<String?>(VaultRepository.RECOVERY_OPEN)
    private val busy = androidx.compose.runtime.mutableStateOf(false)
    private val error = androidx.compose.runtime.mutableStateOf<String?>(null)
    private val offline = "Der Server ist gerade nicht erreichbar."

    private fun newKey(fontScale: Float = 1f, onFinish: () -> Unit = {}) = show {
        val d = androidx.compose.ui.platform.LocalDensity.current
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale)) {
            VaultNewRecoveryKey(key, 30, how.value, busy.value, error.value, onFinish)
        }
    }

    @Test
    fun `a new recovery key - holds only after it was kept and „Fertig“, without an answer nothing is said of the old one`() {
        var done = 0
        newKey { done++ }
        val old = "Bis dahin gelten dein altes Hauptpasswort und der alte Schlüssel."
        rule.onNodeWithText("Fertig").performClick()
        assertEquals("not before it is kept", 0, done)
        rule.onNodeWithText(rule.activity.getString(com.gatecontrol.android.R.string.vault_recovery_confirm)).performScrollTo().performClick()
        rule.onNodeWithText("Fertig").performClick()
        assertEquals(1, done)
        // refused for certain: no word of trying again
        rule.runOnIdle { how.value = VaultRepository.RECOVERY_NOT; error.value = "Abgelehnt." }
        rule.onNodeWithText("Abgelehnt.").assertIsDisplayed()
        // it was sent, and no answer came
        rule.runOnIdle { how.value = VaultRepository.RECOVERY_SENT; error.value = offline }
        rule.onNodeWithText(old, substring = true).assertDoesNotExist()
        rule.onNodeWithText("ist offen", substring = true).assertExists()
        rule.onNodeWithText("$offline Tippe noch einmal auf „Fertig“.").assertIsDisplayed()
        rule.onNodeWithText("ist offen", substring = true).performScrollTo()
        shoot("vault-neuer-schluessel-offen-hell")
        // tried again: it does not go back to the old sentence meanwhile
        rule.waitForIdle()
        rule.runOnIdle { busy.value = true; error.value = null }
        rule.onNodeWithText(old, substring = true).assertDoesNotExist()
    }

    @Test
    fun `a new recovery key - the title breaks only where the word may be divided`() {
        titleBreaks()
        shoot("vault-neuer-schluessel-hell")
    }

    @Test
    fun `a new recovery key in large letters - the same`() {
        titleBreaks(fontScale = 2f)
        shoot("vault-neuer-schluessel-gross-hell")
    }

    private fun titleBreaks(fontScale: Float = 1f) {
        newKey(fontScale)
        val title = rule.activity.getString(com.gatecontrol.android.R.string.vault_recovery_title)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        rule.onNodeWithText(title).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(layouts)
        val lines = layouts.single().let { l -> (0 until l.lineCount).map { title.substring(l.getLineStart(it), l.getLineEnd(it)) } }
        assertEquals(lines.toString(), emptyList<String>(), lines.dropLast(1).filterNot { it.endsWith(' ') || it.endsWith('\u00AD') })
        assertEquals(lines.toString(), true, lines.size > 1)
    }

    @Test
    fun `broken off - the lock screen says what holds`() {
        var seen = 0
        show {
            VaultRecoveryOpenBanner(VaultRepository.RECOVERY_OPEN) { seen++ }
            VaultRecoveryOpenBanner(VaultRepository.RECOVERY_SENT) { seen++ }
        }
        shoot("vault-schluessel-offen-hell")
        rule.onNodeWithText("OK", ignoreCase = true).performClick()
        assertEquals(1, seen)
    }
}
