package com.gatecontrol.android.ui.drive

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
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

/** A vault folder that locked, with the confirmation switched off. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h300dp-xhdpi")
class DriveVaultGateUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun opensWithATapOnly(dark: Boolean, name: String) {
        var opened = 0
        rule.setContent {
            GateControlTheme(darkTheme = dark) {
                Surface(color = MaterialTheme.colorScheme.background) { Column(Modifier.padding(16.dp)) { VaultGate(noScreenLock = false, asksPerson = false) { opened++ } } }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Der Tresor hat sich gesperrt. Tippe auf „Entsperren“, um ihn wieder zu öffnen.").assertIsDisplayed()
        assertEquals("not by itself", 0, opened)
        System.getProperty("gc.filesShots")?.takeIf { it.isNotEmpty() }?.let { dir ->
            File(dir).mkdirs()
            val v = rule.activity.window.decorView
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
            File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        rule.onNodeWithText("Entsperren").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `it opens again with a tap, not by itself`() = opensWithATapOnly(false, "drive-tresor-gesperrt-hell")

    @Test
    fun `the same in the dark`() = opensWithATapOnly(true, "drive-tresor-gesperrt-dunkel")
}
