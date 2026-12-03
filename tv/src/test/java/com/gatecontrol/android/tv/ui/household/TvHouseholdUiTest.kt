package com.gatecontrol.android.tv.ui.household

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.gatecontrol.android.quickactions.QuickActionItem
import com.gatecontrol.android.quickactions.QuickActionLookItem
import com.gatecontrol.android.quickactions.QuickActionLookStateItem
import com.gatecontrol.android.tv.home.TvTiles
import com.gatecontrol.android.notify.model.HouseholdNotice
import com.gatecontrol.android.tv.household.TvPerson
import com.gatecontrol.android.tv.household.TvSessionNotice
import com.gatecontrol.android.tv.security.TvPinCheck
import com.gatecontrol.android.tv.security.TvPinHash
import com.gatecontrol.android.tv.security.TvPinRules
import com.gatecontrol.android.tv.security.TvPinState
import com.gatecontrol.android.tv.household.TvPersonTile
import com.gatecontrol.android.tv.household.TvSigninProblem
import com.gatecontrol.android.tv.household.TvSigninQr
import com.gatecontrol.android.tv.household.TvSigninUi
import com.gatecontrol.android.tv.ui.components.TvPillTone
import com.gatecontrol.android.tv.ui.home.TvDestination
import com.gatecontrol.android.tv.ui.home.TvHome
import com.gatecontrol.android.tv.ui.home.TvStartRows
import com.gatecontrol.android.tv.ui.home.TvStartUi
import com.gatecontrol.android.tv.ui.home.TvTopStatus
import com.gatecontrol.android.tv.ui.theme.GateControlTvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The household mode of GateControl TV in German as the mockups „Haushalt“ 1–4 show it: nobody signed in (pill
 * „Haushalt · <Gerätename>“, only the household's pages, the hint line, „Anmelden“), „Wer bist du?“, „angemeldet als …“
 * and „Noch da?“. With `TV_SHOTS=<dir>` the screens are saved there (for a look, not part of CI). The TV has one
 * (dark) theme.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "de-w960dp-h540dp-land-xhdpi")
class TvHouseholdUiTest {

    @get:Rule
    val rule = createComposeRule()

    private val alex = TvPerson(7, "Alex", "A", "green")
    private val people = listOf(
        TvPersonTile(alex, false),
        TvPersonTile(TvPerson(8, "Sam", "S", "blue"), false),
        TvPersonTile(TvPerson(9, "Kim", "K", "yellow"), false),
        TvPersonTile(TvPerson(10, "Mika", "M", "purple"), true),
    )

    private fun shot(name: String) {
        val dir = System.getenv("TV_SHOTS") ?: return
        val bmp = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val actions = listOf(
        QuickActionItem("gatecontrol-door", "Tür & Kamera", "1:open", "Haustür öffnen", subtitle = "Aufgesperrt"),
        QuickActionItem("gatecontrol-smarthome", "Smart Home", "light:1", "Licht Wohnzimmer", subtitle = "Licht", toggle = true, state = "on"),
        QuickActionItem(
            "gatecontrol-door", "Tür & Kamera", "mode:1", "Zuhause", subtitle = "Zuhause-Modus", toggle = true, state = "off",
            look = QuickActionLookItem(QuickActionLookStateItem(null, "good"), QuickActionLookStateItem(null, "neutral")), verbOn = "Abwesend", verbOff = "Zuhause",
        ),
        QuickActionItem("gatecontrol-smarthome", "Smart Home", "cover:1", "Rollläden", subtitle = "Offen"),
    )

    @Composable
    private fun Screen(
        bar: TvHouseholdBar,
        hidden: Set<TvDestination>,
        notice: TvSessionNotice? = null,
        overlay: (@Composable () -> Unit)? = null,
    ) {
        GateControlTvTheme {
            Box(Modifier.fillMaxSize().background(GateControlTvTheme.colors.bg).testTag("shot")) {
                TvHome(
                    status = TvTopStatus("VPN verbunden", TvPillTone.Accent),
                    startPage = { TvStartRows(TvStartUi(TvTiles.build(emptyList(), actions), emptySet(), emptyList(), emptyMap(), null, loading = false), {}, { _, _, _ -> }, {}) },
                    hidden = hidden,
                    household = bar,
                )
                TvSessionNoticeOverlay(notice)
                if (overlay != null) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) { overlay() }
                }
            }
        }
    }

    private val personal = setOf(TvDestination.Drive, TvDestination.Notes, TvDestination.Messages)

    @Test
    fun nobodySignedInShowsTheHouseholdPillOnlyTheHouseholdPagesAndTheHints() {
        var signIn = 0
        rule.setContent { Screen(TvHouseholdBar("Wohnzimmer-TV", null, 15, onSignIn = { signIn++ }, onSignOut = {}), personal) }
        rule.onNodeWithText("Haushalt · Wohnzimmer-TV").assertExists()
        rule.onNodeWithText("Niemand angemeldet: keine Mails, Chats, Notizen oder Drive auf diesem TV.").assertExists()
        for (page in listOf("Start", "Kameras", "GateDrop", "Zuhause", "Einstellungen")) rule.onNodeWithContentDescription(page).assertExists()
        for (page in listOf("Drive", "Notizen", "Nachrichten")) rule.onNodeWithContentDescription(page).assertDoesNotExist()
        // no server address anywhere
        rule.onNodeWithText("example", substring = true).assertDoesNotExist()
        // „Haustür öffnen“ without a PIN badge: the door opens without sign-in and without the TV PIN
        rule.onNodeWithText("Haustür öffnen").assertExists()
        rule.onNodeWithText("PIN").assertDoesNotExist()
        shot("tv-haushalt-start")
        rule.onNode(hasText("Anmelden") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithContentDescription("Anmelden").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(2, signIn)
    }

    @Test
    fun whoAreYouShowsTheQrCodeTheCodeAndThePeople() {
        val ui = TvSigninUi(
            qr = TvSigninQr.Code("AbCdEfGhIjKlMnOpQrSt_-", "x".repeat(43), "KXR7-M4PD", "gatecontrol://tv-signin?url=https%3A%2F%2Fgate.example.com&id=AbCdEfGhIjKlMnOpQrSt_-", System.currentTimeMillis() + 292_000L, 3_000L),
            people = people,
            chosen = 7,
        )
        var chosen: Long? = null
        rule.setContent {
            Screen(TvHouseholdBar("Wohnzimmer-TV", null, 15, {}, {}), personal) {
                TvSigninPanel(ui, TvSigninActions(onChoose = { chosen = it }, onPin = {}, onCancel = {}), idleMinutes = 15)
            }
        }
        rule.onNodeWithText("Wer bist du?").assertExists()
        rule.onNodeWithText("KXR7-M4PD").assertExists()
        rule.onNodeWithText("Mit dem Handy bestätigen").assertExists()
        rule.onNodeWithText("PIN von Alex").assertExists()
        rule.onNodeWithText("Kinder nur, wenn der Admin es freigegeben hat.").assertExists()
        shot("tv-haushalt-anmelden")
        rule.onNodeWithContentDescription("Sam").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(8L, chosen)
    }

    @Test
    fun aWrongPinSaysHowManyTriesAreLeft() {
        rule.setContent {
            Screen(TvHouseholdBar("Wohnzimmer-TV", null, 15, {}, {}), personal) {
                TvSigninPanel(TvSigninUi(qr = TvSigninQr.Loading, people = people, chosen = 8, problem = TvSigninProblem.WrongPin(3)), TvSigninActions({}, {}, {}), 15)
            }
        }
        rule.onNodeWithText("PIN falsch. Noch 3 Versuche.").assertExists()
        rule.onNodeWithText("PIN von Sam").assertExists()
    }

    @Test
    fun signedInShowsWhoAndHowToSignOut() {
        var out = 0
        rule.setContent { Screen(TvHouseholdBar("Wohnzimmer-TV", alex, 15, {}, onSignOut = { out++ }), emptySet()) }
        rule.onNodeWithText("angemeldet als Alex").assertExists()
        rule.onNodeWithText("Abmeldung nach 15 Min. ohne Taste").assertExists()
        rule.onNodeWithText("lang drücken: Abmelden").assertExists()
        rule.onNodeWithText("Haushalt · Wohnzimmer-TV").assertDoesNotExist()
        for (page in listOf("Drive", "Notizen", "Nachrichten")) rule.onNodeWithContentDescription(page).assertExists()
        shot("tv-haushalt-angemeldet")
        rule.onNode(hasText("Abmelden") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithContentDescription("Angemeldet als Alex, abmelden").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(2, out)
    }

    @Test
    fun stillThereCountsDownAndOffersBothWays() {
        var stayed = 0
        var out = 0
        var left by mutableStateOf(42)
        rule.setContent {
            Screen(TvHouseholdBar("Wohnzimmer-TV", alex, 15, {}, {}), emptySet()) {
                TvStillTherePanel(alex, left, onStay = { stayed++ }, onSignOut = { out++ })
            }
        }
        // The whole sentence, never a bare „0:05“ substring: the header clock (real time of day, e.g. „10:05“) would match too.
        fun desc(time: String) = "Ohne Tastendruck meldet der TV dich in $time ab. Danach zeigt er wieder nur die Haushaltsfunktionen."
        rule.onNodeWithText("Noch da, Alex?").assertExists()
        rule.onNodeWithText(desc("0:42")).assertExists()
        shot("tv-haushalt-noch-da")
        rule.onNodeWithText("Angemeldet bleiben").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Jetzt abmelden").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, stayed)
        assertEquals(1, out)
        left = 5
        rule.onNodeWithText(desc("0:05")).assertExists()
        rule.onNodeWithText(desc("0:42")).assertDoesNotExist()
    }

    @Test
    fun aNewMailOfThePersonSignedInAppearsAtTheBottomRightWithSenderAndSubjectOnly() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Screen(
                TvHouseholdBar("Wohnzimmer-TV", alex, 15, {}, {}),
                emptySet(),
                notice = TvSessionNotice(1, HouseholdNotice.Kind.MAIL, "Mila Muster", "Treffen morgen um 10 Uhr im Café", "Alex"),
            )
        }
        rule.mainClock.advanceTimeBy(2_000)
        rule.onNodeWithText("Neue Mail für Alex").assertExists()
        rule.onNodeWithText("Mila Muster").assertExists()
        rule.onNodeWithText("Treffen morgen um 10 Uhr im Café").assertExists()
        shot("tv-haushalt-hinweis-mail")
    }

    @Test
    fun aChatMessageWithoutPreviewShowsOnlyWhoWrote() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Screen(
                TvHouseholdBar("Wohnzimmer-TV", alex, 15, {}, {}),
                emptySet(),
                notice = TvSessionNotice(2, HouseholdNotice.Kind.CHAT, "Neue Nachricht von Sam", "", "Alex"),
            )
        }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Neue Nachricht für Alex").assertExists()
        rule.onNodeWithText("Neue Nachricht von Sam").assertExists()
        shot("tv-haushalt-hinweis-chat")
    }

    @Test
    fun nothingShowsWithoutANotice() {
        rule.setContent { Screen(TvHouseholdBar("Wohnzimmer-TV", null, 15, {}, {}), personal, notice = null) }
        rule.onNodeWithText("Neue Mail", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Neue Nachricht", substring = true).assertDoesNotExist()
    }

    @Test
    fun theTvPinOfAHouseholdTvIsOnlyForTheSettings() {
        rule.setContent {
            GateControlTvTheme {
                Column(Modifier.fillMaxSize().background(GateControlTvTheme.colors.bg).padding(24.dp).testTag("shot")) {
                    com.gatecontrol.android.tv.ui.settings.TvSecurityOptions(
                        pin = TvPinRules.setPin(TvPinState(), TvPinHash.hash("1357")),
                        checkPin = { TvPinCheck.Ok },
                        onSetPin = {},
                        onRemovePin = {},
                        onRequired = { _, _ -> },
                        household = true,
                    )
                }
            }
        }
        rule.onNodeWithText("Einstellungen öffnen").assertExists()
        rule.onNodeWithText("Tür öffnen, auf- und zusperren").assertDoesNotExist()
        rule.onNodeWithText("Drive").assertDoesNotExist()
        rule.onNodeWithText("Die Haustür öffnet ohne PIN", substring = true).assertExists()
        shot("tv-haushalt-tv-pin")
    }
}
