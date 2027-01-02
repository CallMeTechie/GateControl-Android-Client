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
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.drive.DVaultDevice
import com.gatecontrol.android.drive.vault.DriveVaultCrypto
import com.gatecontrol.android.drive.vault.VaultKeyQuestion
import com.gatecontrol.android.drive.vault.VaultRotateQuestion
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.VaultCheck
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The questions about the keys of vault folders and Tresor notebooks. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp-xhdpi")
class FilesKeyUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show(dark: Boolean = false, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
        rule.setContent {
            GateControlTheme(darkTheme = dark) {
                Surface(color = MaterialTheme.colorScheme.background) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } }
            }
        }
        rule.waitForIdle()
    }

    private fun shoot(name: String, dialog: Boolean = true) {
        val dir = System.getProperty("gc.filesShots")?.takeIf { it.isNotEmpty() } ?: return
        File(dir).mkdirs()
        rule.waitForIdle()
        val v = if (dialog) (rule.onNode(isDialog()).fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view.rootView else rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun device(name: String?, seed: Byte): DVaultDevice {
        val pub = ByteArray(32) { (it + seed).toByte() }
        return DVaultDevice(DriveVaultCrypto.deviceId(pub), 7, name, null, DriveVaultCrypto.b64u(pub), "approved", null)
    }

    @Test
    fun `a new key - what the phone does meanwhile is said as it is here, the answer is about exactly this key`() {
        val answers = mutableListOf<Pair<String, Boolean>>()
        show { FilesKeyNotice("Familie", VaultKeyQuestion(VaultCheck.KEY, "c", false)) { q, deny, _ -> answers += q.code to deny } }
        rule.onNodeWithText("Prüfen").performClick()
        shoot("tresor-schluessel-frage-hell")
        rule.onNodeWithText("Neues kannst du auf diesem Handy so lange nicht speichern.", substring = true).assertExists()
        rule.onNodeWithText("Ich habe nachgefragt und weiß, wer den Schlüssel gewechselt hat").performScrollTo().performClick()
        rule.onNodeWithText("Schlüssel übernehmen").performClick()
        assertEquals(listOf("c" to false), answers)
    }

    @Test
    fun `an earlier key - it speaks of devices, not of members`() {
        show { FilesKeyNotice("Familie", VaultKeyQuestion(VaultCheck.EARLIER, "c", false)) { _, _, _ -> } }
        rule.onNodeWithText("Prüfen").performClick()
        shoot("tresor-schluessel-frueher-hell")
        rule.onNodeWithText("Sieh danach nach, welche Geräte freigegeben sind.").assertExists()
        rule.onNodeWithText("Mitglied", substring = true).assertDoesNotExist()
    }

    private val ok = mutableListOf<Triple<Int, String?, Boolean>>()

    /** The window's content (a text field in a window of its own does not come to rest here). */
    @Composable
    private fun androidx.compose.foundation.layout.ColumnScope.Devices(q: VaultRotateQuestion, notes: Boolean, wrong: Boolean) {
        val a = androidx.compose.runtime.remember { DevicesAnswer(q) }
        androidx.compose.material3.Text("Neuen Schlüssel erzeugen", style = MaterialTheme.typography.headlineSmall)
        androidx.compose.foundation.layout.Box(Modifier.weight(1f, fill = false)) { VaultDevicesBody("Familie", a, notes, wrong) }
        VaultDevicesButtons(a, false, {}) { c, key, fresh -> ok += Triple(c.size, key, fresh) }
    }

    @Test
    fun `before a new key - every number compared, and the recovery key typed once`() {
        val q = VaultRotateQuestion(listOf(device("Tablet", 1), device(null, 40)), "pub")
        show { Devices(q, notes = false, wrong = false) }
        shoot("tresor-neuer-schluessel-geraete-hell", dialog = false)
        rule.onNodeWithText("Erzeugen").performClick()
        for (i in 0..1) rule.onAllNodes(androidx.compose.ui.test.hasText("Die Nummern auf beiden Geräten sind gleich"))[i].performScrollTo().performClick()
        rule.onNodeWithText("Erzeugen").performClick()
        assertEquals("the recovery key is missing", 0, ok.size)
        rule.onNode(hasSetTextAction()).performScrollTo()
        shoot("tresor-neuer-schluessel-geraete-unten-hell", dialog = false)
        rule.onNode(hasSetTextAction()).performTextInput("A".repeat(52))
        rule.onNodeWithText("Erzeugen").performClick()
        assertEquals(listOf(Triple(2, "A".repeat(52), false)), ok)
    }

    @Test
    fun `the recovery key is lost - a new one instead`() {
        show(dark = true) { Devices(VaultRotateQuestion(emptyList(), "pub"), notes = true, wrong = true) }
        shoot("tresor-neuer-schluessel-notizen-falsch-dunkel", dialog = false)
        rule.onNodeWithText("Dieser Wiederherstellungsschlüssel passt nicht zu diesem Tresor.").assertExists()
        rule.onNodeWithText("Neuen Wiederherstellungsschlüssel erzeugen").performScrollTo().performClick()
        shoot("tresor-neuer-schluessel-notizen-neu-dunkel", dialog = false)
        rule.onNodeWithText("Erzeugen").performClick()
        assertEquals(listOf(Triple(0, null as String?, true)), ok)
    }

    @Test
    fun `waiting changes nothing opens - given up only after the question`() {
        val dropped = mutableListOf<Set<String>>()
        show { VaultStuckNotice(setOf("a", "b")) { dropped += it } }
        shoot("vault-liegengeblieben-hell", dialog = false)
        rule.onNodeWithText("2 Änderungen lassen sich nicht mehr öffnen und werden nicht gesendet. Sie bleiben auf diesem Handy.").assertExists()
        rule.onNodeWithText("Verwerfen").performClick()
        shoot("vault-liegengeblieben-frage-hell")
        assertEquals(0, dropped.size)
        rule.onNodeWithText("Behalten").performClick()
        rule.onNodeWithText("Verwerfen").performClick()
        rule.onAllNodes(androidx.compose.ui.test.hasText("Verwerfen"))[1].performClick()
        assertEquals(listOf(setOf("a", "b")), dropped)
    }
}
