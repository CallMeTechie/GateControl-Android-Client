package com.gatecontrol.android.ui.vault

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultTags
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tags on screen (plugin 1.7.0): the detail's section, the editor's chips and suggestions, the filter row, list rows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class VaultTagsUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun entry(id: String, vault: String, vararg tags: String) =
        Entry(id, vault, 1, false, null, null, null, null, EntryData(type = "login", title = id, tags = VaultTags.normalize(tags.toList())))

    @Test
    fun `detail - a section of tags, a tap filters`() {
        var tapped: String? = null
        val d = EntryData(type = "note", title = "N", notes = "x", tags = listOf("Bank", "Finanzen"))
        rule.setContent { GateControlTheme(darkTheme = false) { VaultEntryFields(d, 30, onTag = { tapped = it }) {} } }
        rule.onNodeWithText("Tags").assertExists()
        rule.onNodeWithText("Finanzen").performClick()
        assertEquals("Finanzen", tapped)
    }

    @Test
    fun `editor - comma and Enter take a tag in the existing spelling, x removes it`() {
        var data by mutableStateOf(EntryData(type = "login", title = "X"))
        val index = VaultTags.index(listOf("V" to listOf("Bank")))
        rule.setContent { GateControlTheme(darkTheme = false) { VaultTagEditor(data, { data = data.copy(tags = it) }, index, "V", emptyList()) } }
        rule.onNode(hasSetTextAction()).performTextInput("bank,")
        rule.waitForIdle()
        assertEquals(listOf("Bank"), data.tags)
        rule.onNode(hasSetTextAction()).performTextInput("#Neu")
        rule.onNode(hasSetTextAction()).performImeAction()
        rule.waitForIdle()
        assertEquals(listOf("Bank", "Neu"), data.tags)
        rule.onNodeWithContentDescription("Remove the tag “Bank”").performClick()
        rule.waitForIdle()
        assertEquals(listOf("Neu"), data.tags)
    }

    @Test
    fun `editor - a later version's tags are shown, not edited`() {
        val later = EntryData.fromJson("""{"v":1,"type":"login","title":"X","tags":["Bank",{"name":"Arbeit"}]}""")!!
        rule.setContent { GateControlTheme(darkTheme = false) { VaultTagEditor(later, {}, emptyList(), "V", emptyList()) } }
        rule.onNodeWithText("Bank").assertExists()
        rule.onNodeWithText("A newer version wrote these tags – they stay as they are and cannot be edited here.").assertExists()
    }

    @Test
    fun `filter row - counts, one tag at a time, no tag, all tags beyond 8`() {
        var filter by mutableStateOf(VaultTags.Filter())
        val base = listOf(entry("a", "V", "Bank", "Finanzen"), entry("b", "V", "bank"), entry("c", "V"))
        rule.setContent { GateControlTheme(darkTheme = false) { VaultTagBar(base, true, filter, onFilter = { filter = it }, onManage = {}) } }
        rule.onNodeWithText("Finanzen 1").assertExists()
        rule.onNodeWithText("Bank 2").performClick()
        assertEquals(VaultTags.Filter(tag = "Bank"), filter)
        rule.onNodeWithText("Bank 2").performClick()
        assertEquals(VaultTags.Filter(), filter)
        rule.onNodeWithText("No tag 1").performClick()
        assertEquals(VaultTags.Filter(untagged = true), filter)
        rule.onNodeWithText("Manage").assertExists()
        rule.onNodeWithText("All tags …").assertDoesNotExist()
    }

    @Test
    fun `filter row - more than 8 tags - the most used and All tags`() {
        val base = (1..10).map { i -> entry("e$i", "V", *Array(i) { j -> "T%02d".format(j + 1) }) }
        rule.setContent { GateControlTheme(darkTheme = false) { VaultTagBar(base, true, VaultTags.Filter(), onFilter = {}, onManage = null) } }
        rule.onNodeWithText("All tags …").assertExists()
        rule.onNodeWithText("T01 10").assertExists()
        rule.onNodeWithText("T10 1").assertDoesNotExist()
    }

    @Test
    fun `list row - two chips and +n, the filtered tag left out`() {
        rule.setContent { GateControlTheme(darkTheme = false) { VaultEntryRow(entry("x", "V", "Alpha", "Beta", "Gamma"), shared = false, showCode = false, onClick = {}, hideTagKey = "alpha") } }
        rule.onNodeWithText("Beta").assertExists()
        rule.onNodeWithText("Gamma").assertExists()
        rule.onNodeWithText("Alpha").assertDoesNotExist()
    }
}
