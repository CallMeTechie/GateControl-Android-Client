package com.gatecontrol.android.ui.setup

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.gatecontrol.android.account.Unclear
import com.gatecontrol.android.account.Unsent
import com.gatecontrol.android.account.UnsentAnswer
import com.gatecontrol.android.account.UnsentKind
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The question before another sign-in takes the place of this one. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp-xhdpi")
class UnsentDialogTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val answers = mutableListOf<UnsentAnswer>()

    private fun show(unsent: Unsent, dark: Boolean) {
        rule.setContent { GateControlTheme(darkTheme = dark) { UnsentDialog(unsent) { answers += it } } }
        rule.waitForIdle()
    }

    private fun shoot(name: String) {
        val dir = System.getProperty("gc.filesShots")?.takeIf { it.isNotEmpty() } ?: return
        File(dir).mkdirs()
        val v = (rule.onNode(isDialog()).fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view.rootView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `messages alone are asked about in one sentence`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 3, UnsentKind.NOTES to 0)), dark = false)
        rule.onNodeWithText("3 Nachrichten sind noch nicht gesendet. Beim Wechsel gehen sie verloren. Trotzdem wechseln?").assertIsDisplayed()
        shoot("unsent-nachrichten-hell")
        rule.onNodeWithText("Wechseln").performClick()
        assertEquals(listOf(UnsentAnswer.SWITCH), answers)
    }

    @Test
    fun `one message is asked about in the singular`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 1)), dark = false)
        rule.onNodeWithText("1 Nachricht ist noch nicht gesendet. Beim Wechsel geht sie verloren. Trotzdem wechseln?").assertIsDisplayed()
    }

    @Test
    fun `while the server does not say whose it is, later is offered`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 3), personUnknown = true), dark = false)
        rule.onNodeWithText("Der Server sagt gerade nicht, ob das noch dein Konto ist.", substring = true).assertIsDisplayed()
        shoot("unsent-spaeter-hell")
        rule.onNodeWithText("Später noch einmal").performClick()
        assertEquals(listOf(UnsentAnswer.LATER), answers)
        rule.onNodeWithText("Trotzdem wechseln").performClick()
        assertEquals(listOf(UnsentAnswer.LATER, UnsentAnswer.SWITCH), answers)
    }

    @Test
    fun `several kinds are listed`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 1, UnsentKind.SHOPPING to 2, UnsentKind.NOTES to 1, UnsentKind.TRANSFERS to 1)), dark = true)
        rule.onNodeWithText("• 1 Nachricht").assertIsDisplayed()
        rule.onNodeWithText("• 2 Änderungen an Einkaufslisten").assertIsDisplayed()
        rule.onNodeWithText("Beim Wechsel geht das verloren. Trotzdem wechseln?").assertIsDisplayed()
        shoot("unsent-mehrere-dunkel")
        rule.onNodeWithText("Abbrechen").performClick()
        assertEquals(listOf(UnsentAnswer.LATER), answers)
    }

    @Test
    fun `downloads alone are not called unsent`() {
        show(Unsent(mapOf(UnsentKind.DOWNLOADS to 2)), dark = false)
        rule.onNodeWithText("Wird vom Handy gelöscht").assertIsDisplayed()
        rule.onNodeWithText("• 2 heruntergeladene Titel aus Medien").assertIsDisplayed()
        shoot("unsent-downloads-hell")
    }

    @Test
    fun `open entries and downloads are named`() {
        show(Unsent(mapOf(UnsentKind.INPUTS to 1, UnsentKind.DOWNLOADS to 1)), dark = true)
        rule.onNodeWithText("Noch nicht gesendet").assertIsDisplayed()
        rule.onNodeWithText("• 1 angefangene Eingabe").assertIsDisplayed()
        rule.onNodeWithText("• 1 heruntergeladener Titel aus Medien").assertIsDisplayed()
        shoot("unsent-eingaben-dunkel")
    }

    @Test
    fun `the server was set up anew - the person says whether it is theirs`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 1, UnsentKind.SHOPPING to 3, UnsentKind.DOWNLOADS to 2), unclear = Unclear(null)), dark = false)
        rule.onNodeWithText("Gehört das zu dir?").assertIsDisplayed()
        rule.onNodeWithText("Das liegt noch auf diesem Handy:").assertIsDisplayed()
        rule.onNodeWithText("• 1 Nachricht").assertIsDisplayed()
        rule.onNodeWithText("Der Server wurde neu aufgesetzt oder aus einer älteren Sicherung wiederhergestellt.").assertIsDisplayed()
        shoot("unsent-neuer-server-hell")
        rule.onNodeWithText("Weiter senden").performClick()
        rule.onNodeWithText("Nicht senden").performClick()
        rule.onNodeWithText("Später").performClick()
        assertEquals(listOf(UnsentAnswer.KEEP, UnsentAnswer.SWITCH, UnsentAnswer.LATER), answers)
    }

    @Test
    fun `another name under the same number - the person reads which one it is now`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 1, UnsentKind.TRANSFERS to 2), unclear = Unclear("Ben Muster")), dark = true)
        rule.onNodeWithText("Gespeichert wurde es unter einem anderen Namen. Angemeldet wird jetzt Ben Muster.").assertIsDisplayed()
        rule.onNodeWithText("„Nicht senden“ löscht es von diesem Handy.").assertIsDisplayed()
        shoot("unsent-anderer-name-dunkel")
    }

    @Test
    fun `only downloads are unclear - kept or deleted`() {
        show(Unsent(mapOf(UnsentKind.DOWNLOADS to 2), unclear = Unclear(null)), dark = false)
        rule.onNodeWithText("Behalten").performClick()
        rule.onNodeWithText("Löschen").performClick()
        assertEquals(listOf(UnsentAnswer.KEEP, UnsentAnswer.SWITCH), answers)
    }

    @Test
    fun `another number with the same name - both reasons are named`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 2, UnsentKind.SHOPPING to 3, UnsentKind.TRANSFERS to 1), unclear = Unclear(null, newNumber = true)), dark = false)
        rule.onNodeWithText("Das liegt noch auf diesem Handy und ist nicht gesendet:").assertIsDisplayed()
        rule.onNodeWithText("Auf dem Server gibt es zwei Konten mit diesem Namen, oder deins hat eine neue Nummer bekommen.").assertIsDisplayed()
        shoot("unsent-neue-nummer-hell")
    }

    @Test
    fun `the server does not say its installation - it may just not answer`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 1), unclear = Unclear(null, unnamed = true)), dark = false)
        rule.onNodeWithText("Der Server wurde neu aufgesetzt oder aus einer älteren Sicherung wiederhergestellt, oder er antwortet gerade nicht.").assertIsDisplayed()
    }
}
