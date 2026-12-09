package com.gatecontrol.android.ui.notifications

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.notify.WlanAlarmParser
import com.gatecontrol.android.notify.model.PushFact
import com.gatecontrol.android.ui.theme.GateControlTheme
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
 * The Hausalarm in the message's detail screen (mockup „Detailansicht“), drawn in German: „Was passiert ist“ from
 * `data.wlan` with the radio finding, the watched devices with their state, and the facts of any other message.
 * With `WLAN_SHOTS=<dir>` the drawn page is saved there (not part of CI). Only made-up names.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h1400dp")
class WlanAlarmUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val attack = WlanAlarmParser.parse(
        """{"wlan":{"v":1,"incident_id":7,"level":"high","kind":"attack","state":"active","gateway_id":12,"gateway":"Gateway Zuhause",
            "started_at":"2026-12-09T01:14:07.000Z","ended_at":null,"cause":"deauth","watched":4,"down":2,
            "devices":[{"name":"Kamera Einfahrt","state":"down"},{"name":"Kamera Garten","state":"down"},
                       {"name":"Kamera Haustür","state":"up"},{"name":"Kamera Hof","state":"back"}],
            "radio":{"channel":6,"frames":412,"broadcast":380,"rssi":-71,"beacon_rssi":-48,"spoofed":true,"window_s":10}}}""",
    )!!

    private val outage = WlanAlarmParser.parse(
        """{"wlan":{"v":1,"level":"medium","kind":"outage","state":"ended","gateway":"Gateway Zuhause",
            "started_at":"2026-12-09T17:00:10Z","ended_at":"2026-12-09T17:02:00Z","cause":"router_or_power","watched":4,"down":0,
            "devices":[{"name":"Kamera Einfahrt","state":"back"}]}}""",
    )!!

    private fun show(body: @Composable () -> Unit) {
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize().testTag("shot")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) { body() }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun shot(name: String) {
        val dir = System.getenv("WLAN_SHOTS") ?: return
        val bmp = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun count(s: String) = rule.onAllNodesWithText(s, substring = false).fetchSemanticsNodes().size

    @Test
    fun `an attack - what happened, radio finding and devices`() {
        show { WlanAlarmSections(attack) }
        shot("hausalarm-angriff")
        listOf(
            "WAS PASSIERT IST", "Funk-Sensor + Ausfall-Wächter", "Gateway Zuhause", "6", "412 in 10 s", "380 an alle",
            "-71 dBm", "vermutlich gefälscht", "Access Point sonst -48 dBm", "2 von 4", "Deauth-Angriff über Funk",
            "ÜBERWACHTE GERÄTE", "Kamera Einfahrt", "Kamera Hof",
        ).forEach { assertEquals(it, 1, count(it)) }
        assertEquals(2, count("weg"))
        assertEquals(1, count("zurück"))
        assertEquals(1, count("da"))
        // still running: no end, no duration
        assertEquals(0, count("Ende"))
    }

    @Test
    fun `an ended outage shows its end and duration, no radio rows`() {
        show { WlanAlarmSections(outage) }
        assertEquals(1, count("Ausfall-Wächter"))
        assertEquals(1, count("Router oder Strom"))
        assertEquals(1, count("Ende"))
        assertEquals(1, count("1 min"))
        assertEquals(0, count("Kanal"))
        assertEquals(1, count("zurück"))
    }

    @Test
    fun `the facts of any message are listed`() {
        show { FactsCard(listOf(PushFact("Ladestand", "32 %"), PushFact("", "Termin Mo 07:30"))) }
        assertTrue(count("DETAILS") == 1)
        assertEquals(1, count("Ladestand"))
        assertEquals(1, count("32 %"))
        assertEquals(1, count("Termin Mo 07:30"))
    }
}
