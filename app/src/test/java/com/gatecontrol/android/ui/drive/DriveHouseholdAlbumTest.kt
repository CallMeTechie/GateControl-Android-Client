package com.gatecontrol.android.ui.drive

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.drive.DAlbum
import com.gatecontrol.android.drive.DMe
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Drive 1.34: „Am Fernseher ohne Anmeldung zeigen“ for a family album — only with `canHousehold` and the feature
 * `householdAlbums`, whatever `canFrame` says; asked before switching on. With `SHOTS=<dir>` the card is saved there.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de")
class DriveHouseholdAlbumTest {

    @get:Rule
    val rule = createComposeRule()

    private fun album(canHousehold: Boolean = true, household: Boolean = false, canFrame: Boolean = false) =
        DAlbum("f1", "Familie", "family:1", 12, null, false, null, canEdit = false, canFrame = canFrame, household = household, canHousehold = canHousehold)

    private fun me(vararg features: String) = DMe(1, "x", "family", true, null, emptyList(), 0, null, null, emptyMap(), features = features.toSet())

    @Test
    fun `the switch shows with canHousehold and the feature, independent of canFrame`() {
        assertTrue(DriveHouseholdAlbum.shows(album(), me(DMe.FEATURE_HOUSEHOLD_ALBUMS)))
        assertTrue(DriveHouseholdAlbum.shows(album(canFrame = false), me(DMe.FEATURE_HOUSEHOLD_ALBUMS)))
        assertFalse(DriveHouseholdAlbum.shows(album(canHousehold = false, canFrame = true), me(DMe.FEATURE_HOUSEHOLD_ALBUMS, DMe.FEATURE_FRAME)))
        assertFalse(DriveHouseholdAlbum.shows(album(), me(DMe.FEATURE_FRAME)))
        assertFalse(DriveHouseholdAlbum.shows(album(), null))
    }

    @Test
    fun `the answer becomes a message - done, not allowed, else the Drive code`() {
        assertEquals("album_household_on", DriveHouseholdAlbum.message(DResult.Ok(album(household = true)), true))
        assertEquals("album_household_off", DriveHouseholdAlbum.message(DResult.Ok(album()), false))
        val body = JsonObject().apply { addProperty("code", "forbidden"); addProperty("field", "household") }
        assertEquals("album_household_forbidden", DriveHouseholdAlbum.message(DResult.Failed("forbidden", 403, body), true))
        assertEquals("offline", DriveHouseholdAlbum.message(DResult.Offline, true))
        assertEquals("not_found", DriveHouseholdAlbum.message(DResult.Failed("not_found", 404), true))
    }

    @Test
    fun `the card shows only the household switch without canFrame and asks before switching on`() {
        var asked = 0
        rule.setContent {
            GateControlTheme {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(16.dp).testTag("shot")) {
                    FrameCard(album(), onFrame = null, onHousehold = { on -> if (on) asked++ })
                }
            }
        }
        rule.onNodeWithText("Fotorahmen").assertDoesNotExist()
        rule.onNodeWithText("Am Fernseher ohne Anmeldung zeigen").assertExists()
        rule.onNodeWithText("Jeder vor dem Fernseher sieht die Bilder, auch ohne Anmeldung. Jedes Familienmitglied kann das zurücknehmen.").assertExists()
        shot("drive-album-haushalt")
        rule.onNodeWithText("Am Fernseher ohne Anmeldung zeigen").performClick()
        assertEquals(1, asked)
    }

    @Test
    fun `the question before switching on`() {
        var yes = 0
        rule.setContent { GateControlTheme { HouseholdAlbumDialog("Familie", onConfirm = { yes++ }, onDismiss = {}) } }
        rule.onNodeWithText("„Familie“ am Fernseher zeigen?").assertExists()
        rule.onNodeWithText("Am Fernseher zeigen").performClick()
        assertEquals(1, yes)
    }

    private fun shot(name: String) {
        val dir = System.getenv("SHOTS") ?: return
        val bmp: Bitmap = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
