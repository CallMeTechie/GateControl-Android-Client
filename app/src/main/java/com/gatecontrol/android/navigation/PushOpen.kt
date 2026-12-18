package com.gatecontrol.android.navigation

import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination

/**
 * A tab's [route] whose arguments must win over a saved state: the tab as it starts (no restoreState). The stack the
 * person left there is saved as usual.
 */
internal fun NavController.openTabFresh(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
    }
}

/**
 * A push's screen [route] on top of its [tab], always as a new screen: the tab without its saved stack ([openTab]),
 * then [route] as an entry of its own. With the saved stack restored (and `launchSingleTop`) a mail left open there —
 * or the one being read — kept its place and its ViewModel: the push showed the old mail.
 */
internal fun openOnTab(navController: NavController, openTab: (String) -> Unit, tab: String, route: String) {
    openTab(tab)
    navController.navigate(route)
}
