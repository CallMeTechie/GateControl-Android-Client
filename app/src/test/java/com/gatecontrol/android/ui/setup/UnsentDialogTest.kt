package com.gatecontrol.android.ui.setup

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.gatecontrol.android.account.Unsent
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

    private val answers = mutableListOf<Boolean>()

    private fun show(unsent: Unsent, dark: Boolean) {
        rule.setContent { GateControlTheme(darkTheme = dark) { UnsentDialog(unsent, { answers += true }, { answers += false }) } }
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
        assertEquals(listOf(true), answers)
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
        assertEquals(listOf(false), answers)
        rule.onNodeWithText("Trotzdem wechseln").performClick()
        assertEquals(listOf(false, true), answers)
    }

    @Test
    fun `several kinds are listed`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 1, UnsentKind.SHOPPING to 2, UnsentKind.NOTES to 1, UnsentKind.TRANSFERS to 1)), dark = true)
        rule.onNodeWithText("• 1 Nachricht").assertIsDisplayed()
        rule.onNodeWithText("• 2 Änderungen an Einkaufslisten").assertIsDisplayed()
        rule.onNodeWithText("Beim Wechsel geht das verloren. Trotzdem wechseln?").assertIsDisplayed()
        shoot("unsent-mehrere-dunkel")
        rule.onNodeWithText("Abbrechen").performClick()
        assertEquals(listOf(false), answers)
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
    fun `another name under the same number - the person reads why and can leave everything as it is`() {
        show(Unsent(mapOf(UnsentKind.MESSAGES to 1, UnsentKind.TRANSFERS to 2), personUnclear = true), dark = false)
        rule.onNodeWithText("Auf dem Server steht bei diesem Konto jetzt ein anderer Name als bisher.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Trotzdem wechseln").assertIsDisplayed()
        shoot("unsent-anderer-name-hell")
        rule.onNodeWithText("Abbrechen").performClick()
        assertEquals(listOf(false), answers)
    }
}
