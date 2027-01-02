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
import com.gatecontrol.android.vault.VVault
import com.gatecontrol.android.vault.VaultCheck
import com.gatecontrol.android.vault.VaultRepository
import com.gatecontrol.android.vault.VaultView
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The questions about a vault's keys. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp-xhdpi")
class VaultKeyUiTest {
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

    private val answers = mutableListOf<Boolean>()
    private fun view(check: VaultCheck, denied: Boolean = false) =
        VaultView(VVault("v", "shared", 7, "", "manage", 1, "", null, false, emptyList(), null), "Familie", check, denied)

    @Test
    fun `one line for each, with the way to the question`() {
        var opened = 0
        show {
            VaultKeyBar(view(VaultCheck.KEY)) { opened++ }
            VaultKeyBar(view(VaultCheck.KEY, denied = true)) { opened++ }
            VaultKeyBar(view(VaultCheck.MEMBERS)) { opened++ }
        }
        shoot("vault-schluessel-leisten-hell")
        for (b in listOf("Prüfen", "Ansehen", "Vergleichen")) rule.onNodeWithText(b).performClick()
        assertEquals(3, opened)
    }

    @Test
    fun `a new key - accepted only after asking, or nobody made it`() {
        show { VaultKeyDialog("Familie", VaultRepository.Question(VaultCheck.KEY, "c"), onLater = {}) { deny, _ -> answers += deny } }
        shoot("vault-schluessel-frage-hell", dialog = true)
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(emptyList<Boolean>(), answers)
        rule.onNodeWithText("Ich habe nachgefragt und weiß, wer den Schlüssel gewechselt hat").performClick()
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `the personal vault - nobody else to ask, the entries tell`() {
        show { VaultKeyDialog("Persönlich", VaultRepository.Question(VaultCheck.KEY, "c", own = VaultRepository.Own(1, listOf("Bank"))), onLater = {}) { deny, _ -> answers += deny } }
        shoot("vault-schluessel-persoenlich-hell", dialog = true)
        rule.onNodeWithText("Niemand war es").assertDoesNotExist()
        rule.onNodeWithText("Meine Einträge sind da").performClick()
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `the personal vault is empty - its own question`() {
        show { VaultKeyDialog("Persönlich", VaultRepository.Question(VaultCheck.KEY, "c", own = VaultRepository.Own(0, emptyList())), onLater = {}) { deny, _ -> answers += deny } }
        shoot("vault-schluessel-persoenlich-leer-hell", dialog = true)
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(emptyList<Boolean>(), answers)
        rule.onNodeWithText("Ich hatte hier noch keine Einträge").performClick()
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `the personal vault, the key does not open the entries - it cannot be accepted`() {
        show { VaultKeyDialog("Persönlich", VaultRepository.Question(VaultCheck.KEY, "c", own = VaultRepository.Own(2, emptyList())), onLater = {}) { deny, _ -> answers += deny } }
        shoot("vault-schluessel-persoenlich-falsch-hell", dialog = true)
        rule.onNodeWithText("Schlüssel übernehmen").assertDoesNotExist()
        rule.onNodeWithText("Meine Einträge sind da").assertDoesNotExist()
        rule.onNodeWithText("Später").assertIsDisplayed()
    }

    @Test
    fun `the personal vault, a part of the entries - how many and which, accepted only when they are one's own`() {
        val titles = listOf("Arzt", "Bank", "Bücherei", "E-Mail", "Fitness", "Garage", "Kino", "Laden", "Streaming", "Zug")
        show { VaultKeyDialog("Persönlich", VaultRepository.Question(VaultCheck.KEY, "c", own = VaultRepository.Own(11, titles)), onLater = {}) { deny, _ -> answers += deny } }
        shoot("vault-schluessel-persoenlich-teil-hell", dialog = true)
        rule.onNodeWithText("Der Schlüssel öffnet 10 von 11 Einträgen").assertExists()
        rule.onNodeWithText("1 Eintrag lässt sich nicht öffnen, er ist vielleicht beschädigt. Es kann aber auch ein fremder Schlüssel sein. Kennst du diese Titel nicht, stimm nicht zu und sag dem Administrator Bescheid. Gelöscht wird nichts.").assertExists()
        for (x in titles) rule.onNodeWithText(x, substring = true).assertExists()
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(emptyList<Boolean>(), answers)
        rule.onNodeWithText("Das sind meine Einträge").performScrollTo().performClick()
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `an earlier key is back - its own question`() {
        show { VaultKeyDialog("Familie", VaultRepository.Question(VaultCheck.EARLIER, "c"), onLater = {}) { deny, _ -> answers += deny } }
        shoot("vault-schluessel-frueher-hell", dialog = true)
        rule.onNodeWithText("Ich weiß, dass eine Sicherung eingespielt wurde").performScrollTo().performClick()
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `an earlier key is back - its own lines`() {
        show {
            VaultKeyBar(view(VaultCheck.EARLIER)) {}
            VaultKeyBar(view(VaultCheck.EARLIER, denied = true)) {}
        }
        shoot("vault-schluessel-frueher-leisten-hell")
        rule.onNodeWithText("und niemand weiß warum", substring = true).assertIsDisplayed()
    }

    @Test
    fun `another key by now - it says so, and this one can no longer be accepted`() {
        show { VaultKeyDialog("Familie", VaultRepository.Question(VaultCheck.KEY, "c"), onLater = {}) { deny, changed -> answers += deny; changed() } }
        rule.onNodeWithText("Niemand war es").performClick()
        rule.onNodeWithText("Der Schlüssel hat sich inzwischen noch einmal geändert.", substring = true).assertExists()
        rule.onNodeWithText("Niemand war es").performClick()
        assertEquals(listOf(true), answers)
    }

    @Test
    fun `before a change - every number has to be compared`() {
        val q = VaultRepository.Question(VaultCheck.MEMBERS, members = listOf(
            VaultRepository.Member(9, "Ben", "12345 67890 12345 67890 12345 67890", false, ""),
            VaultRepository.Member(4, "Anna", "09876 54321 09876 54321 09876 54321", true, ""),
        ))
        show { VaultKeyDialog("Familie", q, onLater = {}) { deny, _ -> answers += deny } }
        shoot("vault-schluessel-mitglieder-hell", dialog = true)
        rule.onNodeWithText("Stimmt mit der Nummer auf dem Gerät von Ben überein").performScrollTo().performClick()
        rule.onNodeWithText("Schlüssel wechseln").performClick()
        assertEquals(emptyList<Boolean>(), answers)
        rule.onNodeWithText("Stimmt mit der Nummer auf dem Gerät von Anna überein").performScrollTo().performClick()
        rule.onNodeWithText("Schlüssel wechseln").performClick()
        assertEquals(listOf(false), answers)
    }
}
