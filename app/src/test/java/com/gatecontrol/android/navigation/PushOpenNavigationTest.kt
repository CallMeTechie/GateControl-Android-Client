package com.gatecontrol.android.navigation

import android.app.Application
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tapping a mail push opened the mail left open in the Mail tab (or the one being read): the tab's saved stack came
 * back and `launchSingleTop` kept its entry and ViewModel. [openOnTab] opens the push's mail as a screen of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PushOpenNavigationTest {

    @get:Rule
    val rule = createComposeRule()

    /** Like MailReadViewModel: reads its mail's id once. */
    class ReadViewModel(saved: SavedStateHandle) : ViewModel() {
        val id: String = saved.get<String>("id").orEmpty()
    }

    private lateinit var nav: NavHostController

    /** [keyed]: one ViewModel per mail, as MailNavigation; without it openOnTab alone must show the pushed mail. */
    private fun setUp(keyed: Boolean = false) {
        rule.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = START) {
                composable(START) { BasicText("start") }
                composable(TAB) { BasicText("list") }
                composable(MESSAGE) { entry ->
                    val id = entry.arguments?.getString("id")
                    val vm: ReadViewModel = viewModel(key = if (keyed) "mail-read-$id" else null) { ReadViewModel(createSavedStateHandle()) }
                    BasicText("mail ${vm.id}")
                }
            }
        }
    }

    /** The bar's way to a tab (restoreState), as navigateToTab. */
    private fun barTab(route: String) = nav.navigate(route) {
        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }

    private fun push(id: Long) = openOnTab(nav, { nav.openTabFresh(it) }, TAB, "mail/m/$id")

    private fun stack() = nav.currentBackStack.value.mapNotNull { e ->
        e.destination.route?.let { r -> if (r == MESSAGE) "mail/m/${e.arguments?.getString("id")}" else r }
    }.filter { it.isNotEmpty() && it != nav.graph.route }

    @Test
    fun aMailLeftOpenInTheTabGivesWayToThePushedOne() {
        setUp()
        rule.runOnIdle {
            barTab(TAB)
            nav.navigate("mail/m/1")
        }
        rule.onNodeWithText("mail 1").assertExists()
        // back to Start by the bar: the Mail tab keeps [list, mail 1]
        rule.runOnIdle { barTab(START) }
        rule.onNodeWithText("start").assertExists()

        rule.runOnIdle { push(2) }
        rule.onNodeWithText("mail 2").assertExists()
        rule.runOnIdle { assertEquals(listOf(START, TAB, "mail/m/2"), stack()) }
    }

    @Test
    fun aPushWhileReadingAnotherMailShowsTheNewOneAndBackLeadsToTheList() {
        setUp()
        rule.runOnIdle {
            barTab(TAB)
            nav.navigate("mail/m/1")
        }
        rule.onNodeWithText("mail 1").assertExists()

        rule.runOnIdle { push(2) }
        rule.onNodeWithText("mail 2").assertExists()
        rule.runOnIdle {
            assertEquals(listOf(START, TAB, "mail/m/2"), stack())
            nav.popBackStack()
        }
        rule.onNodeWithText("list").assertExists()
    }

    @Test
    fun anEntryThatTakesAnotherMailsIdShowsThatMail() {
        // a way that still reuses the entry (launchSingleTop on the same route): the ViewModel is the mail's own
        setUp(keyed = true)
        rule.runOnIdle {
            barTab(TAB)
            nav.navigate("mail/m/1")
        }
        rule.onNodeWithText("mail 1").assertExists()
        rule.runOnIdle { nav.navigate("mail/m/3") { launchSingleTop = true } }
        rule.onNodeWithText("mail 3").assertExists()
    }

    private companion object {
        const val START = "vpn"
        const val TAB = "mail"
        const val MESSAGE = "mail/m/{id}"
    }
}
