package com.gatecontrol.android.tv.ui.home

import android.app.Application
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.tv.material3.Text
import com.gatecontrol.android.tv.ui.components.TvPillTone
import com.gatecontrol.android.tv.ui.theme.GateControlTvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The empty start page of stage 0 on Android 9 (Fire OS 7): rail, status bar and placeholder rows. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
class TvHomeTest {

    @get:Rule
    val rule = createComposeRule()

    private fun show() = rule.setContent { GateControlTvTheme { TvHome() } }

    @Test
    fun railListsAllPagesAndStartsOnStart() {
        show()
        for (label in listOf("Start", "Cameras", "Drive", "Media", "GateDrop", "Notes", "Home", "Settings")) {
            rule.onNodeWithContentDescription(label).assertExists()
        }
        rule.onNodeWithContentDescription("Start").assertIsSelected().assertIsFocused()
    }

    @Test
    fun startPageShowsThePlaceholderRows() {
        show()
        rule.onNodeWithText("GateControl").assertExists()
        rule.onNodeWithText("Not paired yet").assertExists()
        rule.onNodeWithText("Quick actions").assertExists()
        rule.onNodeWithText("Recent in Drive").assertExists()
        // "Cameras" is a row title (text) and a rail entry (content description)
        rule.onNodeWithText("Cameras").assertExists()
        assertTrue(rule.onAllNodesWithText("Coming soon").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun anotherPageIsAPlaceholderForNow() {
        show()
        rule.onNodeWithContentDescription("Drive").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithContentDescription("Drive").assertIsSelected()
        rule.onNodeWithContentDescription("Start").assertIsNotSelected()
        rule.onNodeWithText("Drive is coming in a later version.").assertExists()
        rule.onNodeWithText("Quick actions").assertDoesNotExist()
    }

    // ─── the rail opens the page under the focus (no OK) ──────────────────

    private val opened = mutableListOf<TvDestination>()

    private fun showPages(opensOnFocus: (TvDestination) -> Boolean = { true }) = rule.setContent {
        GateControlTvTheme {
            TvHome(
                status = TvTopStatus("VPN connected", TvPillTone.Accent),
                startPage = { Text("start page") },
                camerasPage = { Text("cameras page") },
                drivePage = { Text("drive page") },
                settingsPage = { Text("settings page") },
                onOpen = { d, open -> opened += d; open() },
                opensOnFocus = opensOnFocus,
            )
        }
    }

    @Test
    fun resting_on_an_icon_opens_its_page_without_ok() {
        showPages()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithContentDescription("Start").assertIsFocused()
        rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        rule.mainClock.advanceTimeBy(RAIL_OPEN_DELAY_MS + 50)
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Cameras").assertIsFocused().assertIsSelected()
        rule.onNodeWithText("cameras page").assertExists()
        rule.onNodeWithText("start page").assertDoesNotExist()
        assertEquals(listOf(TvDestination.Cameras), opened)
    }

    @Test
    fun moving_over_icons_quickly_opens_none_of_them_on_the_way() {
        showPages()
        rule.mainClock.autoAdvance = false
        rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        rule.mainClock.advanceTimeBy(RAIL_OPEN_DELAY_MS / 3)
        rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        rule.mainClock.advanceTimeBy(RAIL_OPEN_DELAY_MS + 50)
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Drive").assertIsFocused().assertIsSelected()
        assertEquals(listOf(TvDestination.Drive), opened)
    }

    @Test
    fun a_page_behind_the_pin_waits_for_ok() {
        showPages(opensOnFocus = { it != TvDestination.Settings })
        rule.mainClock.autoAdvance = false
        rule.onNodeWithContentDescription("Settings").requestFocus()
        rule.mainClock.advanceTimeBy(RAIL_OPEN_DELAY_MS * 3)
        rule.waitForIdle()
        rule.onNodeWithText("settings page").assertDoesNotExist()
        assertFalse(TvDestination.Settings in opened)
        rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.mainClock.advanceTimeBy(100)
        rule.waitForIdle()
        rule.onNodeWithText("settings page").assertExists()
        assertEquals(listOf(TvDestination.Settings), opened)
    }

    @Test
    fun the_status_pill_shows_no_server_address() {
        // TvActivity's pill: „VPN verbunden“ / „VPN aus“ without the server's host (it used to be „… · <host>“)
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        assertEquals("VPN connected", ctx.getString(com.gatecontrol.android.tv.R.string.tv_status_vpn_on))
        assertEquals("VPN off", ctx.getString(com.gatecontrol.android.tv.R.string.tv_status_vpn_off))
    }
}
