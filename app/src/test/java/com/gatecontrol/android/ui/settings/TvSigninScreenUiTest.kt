package com.gatecontrol.android.ui.settings

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.gatecontrol.android.common.TvSigninLink
import com.gatecontrol.android.network.TvSessionItem
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * „Am TV anmelden“ in German, light and dark: the QR code of a household TV to confirm, the code to type, the
 * sign-ins with „Am TV abmelden“. With `TV_SIGNIN_SHOTS=<dir>` the screens are saved there (for a look, not part of CI).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h891dp")
class TvSigninScreenUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var dark by mutableStateOf(false)
    private var state by mutableStateOf(TvSigninViewModel.UiState())
    private var approved = 0
    private var cancelled = 0
    private val ended = mutableListOf<Long>()

    private val link = TvSigninLink("https://gate.example.com", "AbCdEfGhIjKlMnOpQrSt_-")
    private val sessions = listOf(TvSessionItem(4, "Wohnzimmer-TV", "phone", 1_790_000_000_000L, 1_790_000_100_000L, 1_790_014_400_000L))

    private fun show() {
        rule.setContent {
            GateControlTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().testTag("shot")) {
                    TvSigninContent(
                        state = state,
                        onBack = {},
                        onScan = {},
                        onCodeChange = { state = state.copy(code = it) },
                        onApprove = { approved++ },
                        onCancelLink = { cancelled++ },
                        onEnd = { ended += it },
                    )
                }
            }
        }
    }

    private fun shot(name: String) {
        val dir = System.getenv("TV_SIGNIN_SHOTS") ?: return
        rule.waitForIdle()
        val bmp = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name-${if (dark) "dunkel" else "hell"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun theQrCodeOfATvIsConfirmedWithItsName() {
        state = TvSigninViewModel.UiState(link = link, device = "Wohnzimmer-TV", sessions = sessions)
        show()
        for (d in listOf(false, true)) {
            dark = d
            rule.onNodeWithText("Am „Wohnzimmer-TV“ anmelden?").assertExists()
            rule.onNodeWithText("Nicht dieser Fernseher").assertExists()
            shot("handy-am-tv-anmelden")
        }
        rule.onNode(hasText("Am TV anmelden") and hasClickAction()).performClick()
        rule.onNodeWithText("Nicht dieser Fernseher").performClick()
        assertEquals(1, approved)
        assertEquals(1, cancelled)
    }

    @Test
    fun withoutAQrCodeTheCodeIsTypedAndTheSignInsCanBeEnded() {
        state = TvSigninViewModel.UiState(code = "KXR7M4PD", sessions = sessions, result = TvSigninResult.SignedIn("Wohnzimmer-TV"))
        show()
        for (d in listOf(false, true)) {
            dark = d
            rule.onNodeWithText("Du bist am „Wohnzimmer-TV“ angemeldet.").assertExists()
            rule.onNodeWithText("Angemeldet auf").assertExists()
            shot("handy-am-tv-angemeldet")
        }
        rule.onNodeWithText("Am TV abmelden").performClick()
        assertEquals(listOf(4L), ended)
        state = state.copy(sessions = emptyList(), result = TvSigninResult.Failed(TvSigninError.CHILD_NOT_ALLOWED))
        rule.onNodeWithText("Du bist an keinem Fernseher angemeldet.").assertExists()
        rule.onNodeWithText("Dein Konto darf sich noch nicht am Fernseher anmelden. Frag deinen Administrator.").assertExists()
    }
}
