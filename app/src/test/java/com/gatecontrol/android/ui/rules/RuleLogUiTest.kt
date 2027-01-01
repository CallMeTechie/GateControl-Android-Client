package com.gatecontrol.android.ui.rules

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.familie.rules.RuleJson
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.google.gson.JsonParser
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** The protocol of the rules with results that came later (Familie 1.33). `RULES_SHOTS=<dir>` saves the drawn card (not in CI). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h900dp")
class RuleLogUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun today(h: Int, m: Int): String = LocalDate.now().atTime(LocalTime.of(h, m)).atZone(ZoneId.systemDefault()).toInstant().toString()

    private fun entry(name: String, at: String, fields: String) =
        RuleJson.logEntry(JsonParser.parseString("""{"ruleTitle":"$name","at":"$at",$fields}""").asJsonObject)!!

    @Test
    fun `under way, a late failure with its reason, not confirmed, done`() {
        val lock = """"type":"quick_action","title":"Elroq","verb":"Verriegeln""""
        val log = listOf(
            entry("Alle weg", today(18, 40), """"ok":true,"open":"pending","results":[{$lock,"ok":true,"pending":true}]"""),
            entry("Gute Nacht", today(18, 30), """"ok":false,"open":null,"results":[{$lock,"ok":false,"error":"failed","message":"Das Auto meldet: nicht verriegelt.","endedAt":"${today(18, 32)}"}]"""),
            entry("Papa kommt heim", today(17, 5), """"ok":false,"open":"unconfirmed","results":[{$lock,"ok":false,"error":"unconfirmed","endedAt":"${today(17, 15)}"}]"""),
            entry("Flurlicht an", today(16, 50), """"ok":true,"open":null,"results":[]"""),
        )
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).testTag("shot").padding(16.dp)) { RuleLogCard(log) }
            }
        }
        rule.onNodeWithText("Alle weg → unterwegs").assertExists()
        rule.onNodeWithText("Gute Nacht → fehlgeschlagen").assertExists()
        rule.onNodeWithText("Elroq – Verriegeln: Das Auto meldet: nicht verriegelt. (18:32)").assertExists()
        rule.onNodeWithText("Papa kommt heim → nicht bestätigt").assertExists()
        rule.onNodeWithText("Flurlicht an → ausgeführt").assertExists()
        System.getenv("RULES_SHOTS")?.let { dir ->
            rule.waitForIdle()
            val bmp = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
            File(dir).mkdirs()
            File(dir, "regeln-protokoll-hell.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
