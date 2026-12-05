package com.gatecontrol.android.ui.vault

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultApiKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * The screens of an API key and of an unknown type: the secret stays hidden until shown, the copy actions, the
 * expiry mark, the read-only fallback view, and the form's local prefix recognition. No real keys: built at run time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class VaultApiKeyUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val secret = "dummy" + "-secret-" + "1234567890"
    private val ghDummy = "gh" + "p_" + "Ab1Cd2Ef3G".repeat(4)

    private fun apiKey(vararg f: Pair<String, String>) = EntryData(type = VaultApiKey.TYPE, title = "Deploy", fields = f.toMap())

    @Test
    fun `detail - fields of an API key, the secret hidden until shown`() {
        val d = apiKey("service" to "AWS", "environment" to "production", "keyId" to "KEYID-0001", "secret" to secret, "preset" to "aws", "scopes" to "s3:PutObject")
        rule.setContent { GateControlTheme(darkTheme = false) { VaultEntryFields(d, 30) {} } }
        rule.onNodeWithText("AWS").assertExists()
        rule.onNodeWithText("Production").assertExists()
        rule.onNodeWithText("KEYID-0001").assertExists()
        rule.onNodeWithText("Secret access key").assertExists()
        rule.onNodeWithText("s3:PutObject").assertExists()
        rule.onNodeWithText(secret).assertDoesNotExist()
        rule.onNodeWithContentDescription("Show password").performClick()
        rule.onNodeWithText(secret).assertExists()
    }

    @Test
    fun `detail - copy as environment variables, marked sensitive`() {
        val d = apiKey("envName" to "DEPLOY_TOKEN", "secret" to secret)
        var toast: String? = null
        rule.setContent { GateControlTheme(darkTheme = false) { VaultApiKeyActions(d, 30) { toast = it } } }
        rule.onNodeWithText("Copy as environment variables").performClick()
        val cm = rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("DEPLOY_TOKEN=$secret", cm.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(toast!!.contains("30"))
        rule.onNodeWithText("Copy Secret").performClick()
        assertEquals(secret, cm.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun `list mark - expired and expiring, nothing when switched off`() {
        val today = LocalDate.of(2026, 12, 5)
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                Column {
                    VaultEntryTag(apiKey("expires" to "2026-12-01"), today)
                    VaultEntryTag(apiKey("expires" to "2026-12-14"), today)
                    VaultEntryTag(apiKey("expires" to "2026-12-02", "remind" to "0"), today)
                    VaultEntryTag(EntryData(type = "future", title = "x"), today)
                }
            }
        }
        rule.onNodeWithText("expired").assertExists()
        rule.onNodeWithText("expires in 9 days").assertExists()
        rule.onNodeWithText("Update the app").assertExists()
    }

    @Test
    fun `fallback - an unknown type shows every field hidden, notes and own fields as usual`() {
        val d = EntryData(
            type = "future", title = "Zukünftig", notes = "Notiz bleibt lesbar",
            fields = mapOf("feldA" to "geheimA", "feldB" to "geheimB"),
            custom = listOf(EntryData.CustomField("Eigenes", "sichtbar", false)),
        )
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                Column {
                    VaultUnknownNotice()
                    VaultEntryFields(d, 30) {}
                }
            }
        }
        rule.onNodeWithText("This version does not know this kind of entry yet.").assertExists()
        rule.onNodeWithText("feldA").assertExists()
        rule.onNodeWithText("feldB").assertExists()
        rule.onNodeWithText("geheimA").assertDoesNotExist()
        rule.onNodeWithText("geheimB").assertDoesNotExist()
        rule.onNodeWithText("sichtbar").assertExists()
        rule.onNodeWithText("Notiz bleibt lesbar").assertExists()
        assertEquals(2, rule.onAllNodesWithContentDescription("Show password").fetchSemanticsNodes().size)
    }

    @Test
    fun `form - a pasted GitHub token picks the template and the service, checked locally`() {
        var draft by mutableStateOf(apiKey())
        rule.setContent { GateControlTheme(darkTheme = false) { Column { VaultApiKeyFields(draft) { draft = it } } } }
        // the text fields in order: service, secret, key ID, scopes, variable name
        rule.onAllNodes(hasSetTextAction())[1].performTextInput(ghDummy)
        rule.waitForIdle()
        assertEquals(ghDummy, draft.field("secret"))
        assertEquals(VaultApiKey.PRESET_GITHUB, draft.field("preset"))
        assertEquals("GitHub", draft.field("service"))
        rule.onNodeWithText("Looks like a GitHub personal access token (classic) – template and “Service” suggested. Checked on this device only.").assertExists()
        rule.onNodeWithText("API keys are never suggested when autofilling.").assertExists()
    }
}
