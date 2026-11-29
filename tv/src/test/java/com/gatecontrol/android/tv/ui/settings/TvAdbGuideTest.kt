package com.gatecontrol.android.tv.ui.settings

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.quickactions.QuickActionItem
import com.gatecontrol.android.quickactions.QuickActionLookItem
import com.gatecontrol.android.quickactions.QuickActionLookStateItem
import com.gatecontrol.android.tunnel.TunnelState
import com.gatecontrol.android.tv.cameras.TvCamerasLine
import com.gatecontrol.android.tv.cameras.TvLiveUi
import com.gatecontrol.android.tv.doorbell.DoorbellSettings
import com.gatecontrol.android.tv.home.TvTiles
import com.gatecontrol.android.tv.ui.cameras.TvCamerasPage
import com.gatecontrol.android.tv.ui.components.TvPillTone
import com.gatecontrol.android.tv.ui.home.TvHome
import com.gatecontrol.android.tv.ui.home.TvStartRows
import com.gatecontrol.android.tv.ui.home.TvStartUi
import com.gatecontrol.android.tv.ui.home.TvTopStatus
import com.gatecontrol.android.tv.ui.theme.GateControlTvTheme
import com.gatecontrol.android.tv.update.TvUpdateCheck
import com.gatecontrol.android.update.ApkUpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The TV fixes of the test on the Fire TV, in German as the person sees them: the ADB guide behind „Einmal per ADB“,
 * the camera page's line without an answer, the quick action tiles without „An“ / „Aus“, no server address on the
 * screen. With `TV_SHOTS=<dir>` the screens are saved there (for a look, not part of CI).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "de-w960dp-h540dp-land-xhdpi")
class TvAdbGuideTest {

    @get:Rule
    val rule = createComposeRule()

    private fun shot(name: String) {
        val dir = System.getenv("TV_SHOTS") ?: return
        val bmp = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Composable
    private fun Frame(content: @Composable () -> Unit) {
        GateControlTvTheme {
            Box(Modifier.fillMaxSize().background(GateControlTvTheme.colors.bg).testTag("shot")) { content() }
        }
    }

    @Test
    fun theStepsNameTheCommandTheCheckAndTurningAdbOffAgain() {
        val overlay = TvAdbSteps.of(TvAdbTask.OVERLAY)
        assertEquals(9, overlay.size)
        val code = overlay.flatMap { it.code }
        assertTrue(code.contains("adb connect ${TvAdbSteps.EXAMPLE_IP}:5555"))
        assertTrue(code.contains("adb shell appops set com.gatecontrol.client.tv SYSTEM_ALERT_WINDOW allow"))
        assertTrue(code.contains("adb shell appops get com.gatecontrol.client.tv SYSTEM_ALERT_WINDOW"))
        assertEquals(listOf("adb disconnect"), overlay.last().code)
        // Windows, macOS and Linux
        assertEquals(3, overlay[3].code.size)
        val alwaysOn = TvAdbSteps.of(TvAdbTask.ALWAYS_ON).flatMap { it.code }
        assertTrue(alwaysOn.contains("adb shell settings put secure always_on_vpn_app com.gatecontrol.client.tv"))
    }

    @Test
    fun okOnTheOverlayRowOpensTheGuideAndBackLeavesIt() {
        rule.setContent {
            Frame {
                Column(Modifier.padding(start = 30.dp, top = 20.dp).width(640.dp).verticalScroll(rememberScrollState())) {
                    TvNoticeOptions(true, {}, DoorbellSettings(), {}, canDrawOverlays = false, cameras = emptyList(), onLoadCameras = {})
                }
            }
        }
        rule.onNodeWithText("Über anderen Apps einblenden").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Entwickleroptionen am Fire TV einschalten").assertExists()
        rule.onNodeWithText("ADB-Debugging einschalten").assertExists()
        rule.onNodeWithText("IP-Adresse des Fire TV notieren").assertExists()
        rule.onNodeWithText("Am Fernseher erlauben").assertExists()
        rule.onNodeWithText("Danach ADB-Debugging wieder ausschalten").assertExists()
        rule.onNodeWithText("adb shell appops set com.gatecontrol.client.tv SYSTEM_ALERT_WINDOW allow").assertExists()
        shot("tv-adb-anleitung")
        rule.onNodeWithText("Zurück").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Entwickleroptionen am Fire TV einschalten").assertDoesNotExist()
        rule.onNodeWithText("Über anderen Apps einblenden").assertExists()
    }

    @Test
    fun theSettingsShowNoServerAddress() {
        rule.setContent {
            Frame {
                TvHome(
                    status = TvTopStatus("VPN verbunden", TvPillTone.Accent),
                    settingsPage = {
                        TvSettingsPage(
                            connection = TvConnectionUi(TunnelState.Connected(System.currentTimeMillis()), "10.8.0.7", autostartTunnel = true, openOnBoot = true, consentDenied = false),
                            update = TvUpdateUi("1.0.0", TvUpdateCheck.UpToDate, ApkUpdateState.Idle),
                            deviceName = "Wohnzimmer-TV",
                            onVpn = {}, onAutostartTunnel = {}, onOpenOnBoot = {}, onCheckUpdate = {}, onInstallUpdate = {}, onUnpair = {},
                        )
                    },
                    requested = com.gatecontrol.android.tv.ui.home.TvDestination.Settings,
                )
            }
        }
        rule.onNodeWithText("VPN verbunden").assertExists()
        rule.onNodeWithText("10.8.0.7", substring = true).assertExists()
        rule.onNodeWithText("Tunnel zu", substring = true).assertDoesNotExist()
        shot("tv-einstellungen-verbindung")
        // Immer-an-VPN: the same guide with its own command
        rule.onNodeWithText("Immer-an-VPN").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("adb shell settings put secure always_on_vpn_app com.gatecontrol.client.tv").assertExists()
    }

    @Test
    fun theCameraPageTellsLoadingAndUnreachableFromNone() {
        val line = TvCamerasLine.UNREACHABLE
        rule.setContent {
            Frame {
                TvHome(
                    status = TvTopStatus("VPN verbunden", TvPillTone.Accent),
                    camerasPage = { TvCamerasPage(emptyList(), TvLiveUi(), { null }, {}, {}, line = line) },
                    requested = com.gatecontrol.android.tv.ui.home.TvDestination.Cameras,
                )
            }
        }
        rule.onNodeWithText("Die Kameras sind gerade nicht erreichbar. Neuer Versuch läuft …").assertExists()
        rule.onNodeWithText("Keine Kameras im Heimnetz für dich.").assertDoesNotExist()
        shot("tv-kameras-nicht-erreichbar")
    }

    @Test
    fun theLockAndTheRingModeShowTheirStateWithoutOnOrOff() {
        val lockLook = QuickActionLookItem(QuickActionLookStateItem("M7 11V7a5 5 0 0 1 9.9-1M5 11h14v10H5z", "good"), QuickActionLookStateItem("M7 11V7a5 5 0 0 1 9.9-1M5 11h14v10H5z", "warn"))
        val homeLook = QuickActionLookItem(QuickActionLookStateItem(null, "good"), QuickActionLookStateItem(null, "neutral"))
        val actions = listOf(
            QuickActionItem("gatecontrol-door", "Tür & Kamera", "1:open", "Haustür öffnen", subtitle = "Aufgesperrt"),
            QuickActionItem("gatecontrol-door", "Tür & Kamera", "1:toggle", "Aufgesperrt", subtitle = "Haustür", toggle = true, state = "off", look = lockLook, verbOn = "Zusperren", verbOff = "Aufsperren"),
            QuickActionItem("gatecontrol-door", "Tür & Kamera", "mode:1", "Zuhause", subtitle = "Wohnung", toggle = true, state = "off", look = homeLook, verbOn = "Abwesend", verbOff = "Zuhause"),
            QuickActionItem("gatecontrol-smarthome", "Smart Home", "light:1", "Stehlampe", subtitle = "Licht", toggle = true, state = "on"),
        )
        rule.setContent {
            Frame {
                TvHome(
                    status = TvTopStatus("VPN verbunden", TvPillTone.Accent),
                    startPage = {
                        TvStartRows(TvStartUi(TvTiles.build(emptyList(), actions), emptySet(), emptyList(), emptyMap(), null, loading = false), {}, { _, _, _ -> }, {})
                    },
                )
            }
        }
        // the cards read „<title>, <second line>“: the state word and the lock's / location's name, no „Aus“
        rule.onNodeWithContentDescription("Aufgesperrt, Haustür").assertExists()
        rule.onNodeWithContentDescription("Zuhause, Wohnung").assertExists()
        rule.onNodeWithContentDescription("Aufgesperrt, Aus").assertDoesNotExist()
        rule.onNodeWithContentDescription("Zuhause, Aus").assertDoesNotExist()
        // a plain switch (the lamp) still says „An“
        rule.onNodeWithContentDescription("Stehlampe, An").assertExists()
        shot("tv-schnellaktionen")
    }
}
