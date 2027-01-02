package com.gatecontrol.android.ui.notizen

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
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Something typed waits while its Tresor is locked, and the page is closed. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp-xhdpi")
class NotizenWaitingUiTest {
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
        val v = if (dialog) (rule.onNode(isDialog()).fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view.rootView else rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val chosen = mutableListOf<String>()

    private fun ask(dark: Boolean) {
        show(dark) { NotizenWaitingDialog({ chosen += "unlock" }, { chosen += "discard" }, { chosen += "stay" }) }
        rule.onNodeWithText("Deine letzten Änderungen konnten nicht gespeichert werden, und der Tresor ist jetzt gesperrt. Entsperre ihn, um sie zu behalten.").assertIsDisplayed()
        shoot(if (dark) "notizen-wartet-dunkel" else "notizen-wartet-hell", dialog = true)
    }

    @Test
    fun `it can be kept by opening the Tresor, or given up`() {
        ask(dark = false)
        rule.onNodeWithText("Entsperren").performClick()
        rule.onNodeWithText("Verwerfen").performClick()
        assertEquals(listOf("unlock", "discard"), chosen)
    }

    @Test
    fun `the same in the dark`() = ask(dark = true)

    @Test
    fun `a task - what could not be saved can be read, saved again or given up`() {
        show { NotizenUnsavedCard(com.gatecontrol.android.notizen.NotizenRepository.Unsaved(7, "Einkaufen", "Milch und Brot", null), { chosen += "save" }, { chosen += "drop" }) }
        rule.onNodeWithText("Milch und Brot").assertIsDisplayed()
        shoot("aufgabe-nicht-gespeichert-hell")
        rule.onNodeWithText("Noch einmal speichern").performClick()
        rule.onNodeWithText("Verwerfen").performClick()
        assertEquals(listOf("save", "drop"), chosen)
    }

    @Test
    fun `a note of the logbook that was changed meanwhile - the person decides`() {
        show { com.gatecontrol.android.ui.logbook.LogbookUnsavedCard("Weber GmbH", { chosen += "mine" }, { chosen += "drop" }) }
        rule.onNodeWithText("Weber GmbH").assertIsDisplayed()
        shoot("fahrtenbuch-notiz-geaendert-hell")
        rule.onNodeWithText("Meinen Text nehmen").performClick()
        rule.onNodeWithText("Verwerfen").performClick()
        assertEquals(listOf("mine", "drop"), chosen)
    }
}
