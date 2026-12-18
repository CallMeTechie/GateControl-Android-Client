package com.gatecontrol.android.ui.vault

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultBackupCodes
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Backup codes on screen (plugin 1.8.0): the entry's section with count, hidden codes, ticks and roles; the badge. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class VaultBackupUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun data(json: String, type: String = "login") = EntryData(type = type, title = "Beispiel-Cloud", backup = JsonParser.parseString(json))

    private val three = """{"codes":[{"c":"1047 2291","used":"2026-12-02"},{"c":"3385 6102"},{"c":"7741 9023"}],"added":"2026-12-18","source":"file"}"""

    @Test
    fun `section - count, open codes hidden until Show, a used one visible, copying offers the tick`() {
        var ticked: Pair<String, Boolean>? = null
        var copied: VaultBackupCodes.Code? = null
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                VaultBackupSection(data(three), canTick = true, clipboardSeconds = 30, readOnlyHint = false, onTick = { k, u -> ticked = k to u }, onImport = {}, onCopied = { copied = it })
            }
        }
        rule.onNodeWithText("2 of 3 left").assertExists()
        rule.onNodeWithText("Only 2 backup codes left. Generate new ones at the service and import them here.").assertExists()
        // the used code stays visible (struck through), the open ones are dots
        rule.onNodeWithText("1047 2291").assertExists()
        rule.onNodeWithText("3385 6102").assertDoesNotExist()
        rule.onNodeWithText("Show").performClick()
        rule.onNodeWithText("3385 6102").assertExists()
        rule.onNodeWithContentDescription("Mark 3385 6102 as used").performClick()
        assertEquals("33856102" to true, ticked)
        rule.onNodeWithText("Copy next").performClick()
        assertEquals("3385 6102", copied?.c)
    }

    @Test
    fun `section - read access sees the codes, never ticks, gets the hint`() {
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                VaultBackupSection(data(three), canTick = false, clipboardSeconds = 30, readOnlyHint = true, onTick = { _, _ -> }, onImport = {}, onCopied = {})
            }
        }
        rule.onNodeWithText("Ticking codes needs write access").assertExists()
        rule.onNodeWithContentDescription("Mark 3385 6102 as used").assertDoesNotExist()
        rule.onNodeWithText("Import").assertDoesNotExist()
    }

    @Test
    fun `section - a later version's format is only named, a note has no section`() {
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                VaultBackupSection(data("""{"codes":"v2"}"""), canTick = true, clipboardSeconds = 30, readOnlyHint = false, onTick = { _, _ -> }, onImport = {}, onCopied = {})
                VaultBackupSection(data(three, type = "note"), canTick = true, clipboardSeconds = 30, readOnlyHint = false, onTick = { _, _ -> }, onImport = {}, onCopied = {})
            }
        }
        rule.onNodeWithText("These backup codes come from a newer version of Vault: shown here, but not changed.").assertExists()
        rule.onNodeWithText("2 of 3 left").assertDoesNotExist()
    }

    @Test
    fun `copied bar - marks the code used, not for read access`() {
        var marked: VaultBackupCodes.Code? = null
        val code = VaultBackupCodes.Code("3385 6102", null)
        rule.setContent { GateControlTheme(darkTheme = false) { VaultBackupCopiedBar(code, canTick = true, onMark = { marked = it }, onGone = {}) } }
        rule.onNodeWithText("\"3385 6102\" copied").assertExists()
        rule.onNodeWithText("MARK AS USED").performClick()
        assertEquals(code, marked)
    }

    @Test
    fun `badge - left of total, none without codes`() {
        rule.setContent {
            GateControlTheme(darkTheme = false) {
                VaultBackupBadge(data(three))
                VaultBackupBadge(EntryData(type = "login", title = "x"))
            }
        }
        rule.onNodeWithText("2/3").assertExists()
        assertNull(VaultBackupCodes.summary(EntryData(type = "login", title = "x")))
    }
}
