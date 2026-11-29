package com.gatecontrol.android.tv.ui.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SelectableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.gatecontrol.android.tv.R
import com.gatecontrol.android.tv.ui.components.TvPill
import com.gatecontrol.android.tv.ui.components.TvPillTone
import com.gatecontrol.android.tv.ui.household.TvAvatar
import com.gatecontrol.android.tv.ui.household.TvHouseholdBar
import com.gatecontrol.android.tv.ui.household.TvHouseholdButton
import com.gatecontrol.android.tv.ui.household.TvHouseholdHints
import com.gatecontrol.android.tv.ui.household.TvHouseholdPills
import com.gatecontrol.android.tv.ui.theme.GateControlTvTheme
import com.gatecontrol.android.tv.ui.theme.TV_FOCUS_SCALE
import kotlinx.coroutines.delay
import java.util.Date

/** The pages of the rail on the left (mockup "GateControl TV", start page). */
enum class TvDestination(@param:StringRes val label: Int, val icon: ImageVector) {
    Start(R.string.tv_nav_start, TvIcons.Home),
    Cameras(R.string.tv_nav_cameras, TvIcons.Cameras),
    Drive(R.string.tv_nav_drive, TvIcons.Drive),
    Media(R.string.tv_nav_media, TvIcons.Media),
    GateDrop(R.string.tv_nav_gatedrop, TvIcons.GateDrop),
    /** Notizen (stage 3c): Mein Tag, Demnächst, lists and notebooks of the area „Privat“. */
    Notes(R.string.tv_nav_notes, TvIcons.Notes),
    /** Zuhause (stage 3b): waste collection, the calendar of Familie and Alltag, shopping. */
    Home(R.string.tv_nav_home, TvIcons.Family),
    /** Nachrichten (stage 3e): the tabs Chats and Mail. */
    Messages(R.string.tv_nav_messages, TvIcons.Chat),
    Settings(R.string.tv_nav_settings, TvIcons.Settings),
}

/** One placeholder row of the start page: its title, how many cards and their size. */
internal data class PlaceholderRow(@param:StringRes val title: Int, val count: Int, val width: Dp, val height: Dp)

/**
 * Rows of the start page in the order of the mockup. Stage 0 only shows empty, focusable cards; quick actions
 * (server start layout), cameras and Drive fill them from stage 1 on.
 */
internal val StartRows = listOf(
    PlaceholderRow(R.string.tv_row_quick_actions, count = 6, width = 104.dp, height = 70.dp),
    PlaceholderRow(R.string.tv_row_cameras, count = 4, width = 155.dp, height = 87.dp),
    PlaceholderRow(R.string.tv_row_drive, count = 5, width = 112.dp, height = 63.dp),
)

// Layout of the mockup, which measures in u = 1/96 of the screen width: 10 dp on a 960 dp wide TV (1080p).
private val RailWidth = 56.dp
private val ContentStart = 75.dp

/** The pill of the status bar: the VPN once paired ("VPN verbunden", never the server's address). */
data class TvTopStatus(val text: String, val tone: TvPillTone)

/**
 * Start screen of GateControl TV: rail on the left, status bar on top, rows of cards. [status]: the pill of the status
 * bar (null: "Noch nicht gekoppelt"); [settingsPage]: the page of the rail's Einstellungen (null: a placeholder).
 */
@Composable
fun TvHome(
    modifier: Modifier = Modifier,
    status: TvTopStatus? = null,
    settingsPage: (@Composable () -> Unit)? = null,
    /** The start page once paired (null: the placeholder rows). */
    startPage: (@Composable () -> Unit)? = null,
    camerasPage: (@Composable () -> Unit)? = null,
    drivePage: (@Composable () -> Unit)? = null,
    mediaPage: (@Composable () -> Unit)? = null,
    gatedropPage: (@Composable () -> Unit)? = null,
    homePage: (@Composable () -> Unit)? = null,
    notesPage: (@Composable () -> Unit)? = null,
    messagesPage: (@Composable () -> Unit)? = null,
    /** The count at a page of the rail (Nachrichten: unread messages); none: no count. */
    badges: Map<TvDestination, Int> = emptyMap(),
    /** Pages not in the rail now (Medien without the server's plugin tab). */
    hidden: Set<TvDestination> = emptySet(),
    /** Asked before a page opens (the TV PIN of Einstellungen); calls `open` when it may. */
    onOpen: (TvDestination, open: () -> Unit) -> Unit = { _, open -> open() },
    /**
     * Whether a page opens as soon as the remote rests on its icon in the rail (no OK): every page that would open
     * without asking; one behind the TV PIN (or its first offer) waits for OK, so no PIN dialog pops up while moving.
     */
    opensOnFocus: (TvDestination) -> Boolean = { true },
    /** Another part of the app asks for a page (OK on a camera of the start page). */
    requested: TvDestination? = null,
    onRequestedShown: () -> Unit = {},
    /**
     * A household device (the TV belongs to nobody): the pill „Haushalt · <Gerätename>“ or „angemeldet als …“,
     * „Anmelden“ / „Abmelden“ at the top and at the bottom of the rail, the line of hints. null: a personal TV.
     */
    household: TvHouseholdBar? = null,
) {
    var current by rememberSaveable { mutableStateOf(TvDestination.Start) }
    val colors = GateControlTvTheme.colors
    val startFocus = remember { FocusRequester() }

    Box(modifier.fillMaxSize().background(colors.bg)) {
        Column(Modifier.fillMaxSize().padding(start = ContentStart)) {
            TopBar(status, household, Modifier.padding(top = 18.dp, end = 30.dp))
            Spacer(Modifier.height(20.dp))
            Box(Modifier.weight(1f).fillMaxWidth()) { Page(current, startPage, camerasPage, drivePage, mediaPage, gatedropPage, notesPage, messagesPage, homePage, settingsPage) }
            if (household != null) TvHouseholdHints(household, Modifier.padding(top = 6.dp, bottom = 12.dp, end = 30.dp))
        }
        Rail(
            current = current,
            badges = badges,
            hidden = hidden,
            onSelect = { d -> if (d != current) onOpen(d) { current = d } },
            opensOnFocus = opensOnFocus,
            startFocus = startFocus,
            household = household,
            modifier = Modifier.align(Alignment.CenterStart),
        )
    }
    // The remote starts on the rail's current page, as in the mockup.
    LaunchedEffect(Unit) { startFocus.requestFocus() }
    // a page that leaves the rail (Medien switched off in the server, Drive after the sign-out) is left for the start page
    LaunchedEffect(hidden) {
        if (current in hidden) current = TvDestination.Start
    }
    LaunchedEffect(requested) {
        if (requested != null && requested !in hidden) {
            current = requested
            onRequestedShown()
        }
    }
}

/** The page of the rail that is open. */
@Composable
private fun Page(
    current: TvDestination,
    startPage: (@Composable () -> Unit)?,
    camerasPage: (@Composable () -> Unit)?,
    drivePage: (@Composable () -> Unit)?,
    mediaPage: (@Composable () -> Unit)?,
    gatedropPage: (@Composable () -> Unit)?,
    notesPage: (@Composable () -> Unit)?,
    messagesPage: (@Composable () -> Unit)?,
    homePage: (@Composable () -> Unit)?,
    settingsPage: (@Composable () -> Unit)?,
) {
    val colors = GateControlTvTheme.colors
    Column(Modifier.fillMaxSize()) {
            if (current == TvDestination.Start) {
                if (startPage != null) startPage() else StartPage()
            } else if (current == TvDestination.Cameras && camerasPage != null) {
                camerasPage()
            } else if (current == TvDestination.Drive && drivePage != null) {
                drivePage()
            } else if (current == TvDestination.Media && mediaPage != null) {
                mediaPage()
            } else if (current == TvDestination.GateDrop && gatedropPage != null) {
                gatedropPage()
            } else if (current == TvDestination.Notes && notesPage != null) {
                notesPage()
            } else if (current == TvDestination.Messages && messagesPage != null) {
                messagesPage()
            } else if (current == TvDestination.Home && homePage != null) {
                homePage()
            } else if (current == TvDestination.Settings && settingsPage != null) {
                settingsPage()
            } else {
                Text(
                    text = stringResource(R.string.tv_page_soon, stringResource(current.label)),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.muted,
                )
            }
    }
}

/** How long the remote rests on a rail icon before its page opens: moving over several icons opens none of them. */
internal const val RAIL_OPEN_DELAY_MS = 350L

/**
 * The rail: ▲ ▼ moves over the pages, the page under the focus opens by itself after [RAIL_OPEN_DELAY_MS] (no OK
 * needed, [opensOnFocus]); OK on the open page's icon goes into the page (▶ too). Coming back with ◀ lands on the
 * open page's icon, not on the one beside the focused card.
 */
@Composable
private fun Rail(
    current: TvDestination,
    badges: Map<TvDestination, Int>,
    hidden: Set<TvDestination>,
    onSelect: (TvDestination) -> Unit,
    opensOnFocus: (TvDestination) -> Boolean,
    startFocus: FocusRequester,
    household: TvHouseholdBar?,
    modifier: Modifier = Modifier,
) {
    val colors = GateControlTvTheme.colors
    val focusManager = LocalFocusManager.current
    val requesters = remember { TvDestination.entries.associateWith { if (it == TvDestination.Start) startFocus else FocusRequester() } }
    var focused by remember { mutableStateOf<TvDestination?>(null) }
    LaunchedEffect(focused, current) {
        val d = focused ?: return@LaunchedEffect
        if (d == current || d in hidden || !opensOnFocus(d)) return@LaunchedEffect
        delay(RAIL_OPEN_DELAY_MS)
        onSelect(d)
    }
    DisposableEffect(Unit) { onDispose { TvRailFocus.active = false } }
    Column(
        modifier
            .onFocusChanged { TvRailFocus.active = it.hasFocus }
            .focusProperties {
                onEnter = {
                    // into the rail: on the open page's icon
                    if (current !in hidden) requesters.getValue(current).requestFocus()
                }
            }
            .focusGroup()
            .width(RailWidth)
            .fillMaxHeight()
            .background(colors.rail)
            .drawBehind {
                drawLine(colors.line, Offset(size.width, 0f), Offset(size.width, size.height), strokeWidth = 1.dp.toPx())
            }
            .padding(top = 52.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        for (destination in TvDestination.entries) {
            if (destination in hidden) continue
            val count = badges[destination]?.takeIf { it > 0 }
            val label = stringResource(destination.label) + (count?.let { ", $it" } ?: "")
            val shape = RoundedCornerShape(9.dp)
            val ring = Border(BorderStroke(2.dp, colors.focus), shape = shape)
            Surface(
                selected = destination == current,
                // OK: the page if not open yet (behind a PIN), else into it
                onClick = { if (destination == current) focusManager.moveFocus(FocusDirection.Right) else onSelect(destination) },
                modifier = Modifier
                    .size(32.dp)
                    .semantics { contentDescription = label }
                    .focusRequester(requesters.getValue(destination))
                    .onFocusChanged { state ->
                        if (state.isFocused) focused = destination else if (focused == destination) focused = null
                    },
                shape = SelectableSurfaceDefaults.shape(shape),
                colors = SelectableSurfaceDefaults.colors(
                    containerColor = Color.Transparent,
                    contentColor = colors.faint,
                    focusedContainerColor = colors.panel2,
                    focusedContentColor = colors.text,
                    selectedContainerColor = colors.accentBg,
                    selectedContentColor = colors.accentText,
                    focusedSelectedContainerColor = colors.accentBg,
                    focusedSelectedContentColor = colors.accentText,
                ),
                border = SelectableSurfaceDefaults.border(focusedBorder = ring, focusedSelectedBorder = ring),
                scale = SelectableSurfaceDefaults.scale(focusedScale = 1f),
            ) {
                Icon(
                    imageVector = destination.icon,
                    contentDescription = null,
                    modifier = Modifier.align(Alignment.Center).size(15.dp),
                )
                if (count != null) {
                    // the count of unread messages at the icon („3“, „99+“)
                    Text(
                        if (count > 99) "99+" else count.toString(),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp, lineHeight = 9.sp),
                        color = colors.onAccent,
                        modifier = Modifier.align(Alignment.TopEnd).background(colors.accent, RoundedCornerShape(5.dp)).padding(horizontal = 3.dp),
                    )
                }
            }
        }
        if (household != null) {
            Spacer(Modifier.weight(1f))
            RailPerson(household, Modifier.padding(bottom = 14.dp))
        }
    }
}

/** The rail's last entry on a household device: „Anmelden“ (a person) or the avatar of who is signed in (OK: sign out). */
@Composable
private fun RailPerson(bar: TvHouseholdBar, modifier: Modifier = Modifier) {
    val colors = GateControlTvTheme.colors
    val person = bar.person
    val shape = RoundedCornerShape(9.dp)
    val ring = Border(BorderStroke(2.dp, colors.focus), shape = shape)
    val label = if (person == null) stringResource(R.string.tv_hh_sign_in) else stringResource(R.string.tv_hh_rail_signed_in, person.name)
    Surface(
        onClick = if (person == null) bar.onSignIn else bar.onSignOut,
        modifier = modifier.size(32.dp).semantics { contentDescription = label },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = colors.faint,
            focusedContainerColor = colors.panel2,
            focusedContentColor = colors.text,
        ),
        border = ClickableSurfaceDefaults.border(focusedBorder = ring),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        if (person == null) {
            Icon(TvIcons.Person, contentDescription = null, modifier = Modifier.align(Alignment.Center).size(15.dp))
        } else {
            TvAvatar(person, 26.dp, Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun TopBar(status: TvTopStatus?, household: TvHouseholdBar?, modifier: Modifier = Modifier) {
    val colors = GateControlTvTheme.colors
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.size(22.dp).background(colors.accent, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(TvIcons.Mark, contentDescription = null, tint = colors.onAccent, modifier = Modifier.size(14.dp))
        }
        Text(stringResource(R.string.tv_brand), style = MaterialTheme.typography.titleMedium, color = colors.text)
        // the pills take what is left; the button and the clock keep their size
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (status != null) TvPill(status.text, status.tone) else TvPill(stringResource(R.string.tv_status_not_paired))
            if (household != null) TvHouseholdPills(household)
        }
        if (household != null) TvHouseholdButton(household)
        Clock()
    }
}

/** Time of day in the system's 12/24-hour format, updated by the minute tick (no coroutine loop). */
@Composable
internal fun Clock() {
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                now = System.currentTimeMillis()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        // Protected broadcasts only the system sends: exported is safe and needs no extra permission on Android 9.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    val text = remember(now) { DateFormat.getTimeFormat(context).format(Date(now)) }
    Text(text, style = MaterialTheme.typography.headlineSmall, color = GateControlTvTheme.colors.muted, maxLines = 1, softWrap = false)
}

@Composable
private fun StartPage() {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        for (row in StartRows) {
            Text(
                text = stringResource(row.title),
                style = MaterialTheme.typography.titleMedium,
                color = GateControlTvTheme.colors.text,
            )
            LazyRow(
                // Room for the zoom and glow of a focused card
                contentPadding = PaddingValues(start = 2.dp, top = 9.dp, end = 30.dp, bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                items(row.count) { PlaceholderCard(row.width, row.height) }
            }
        }
    }
}

/** An empty card of the start page: focusable with the TV focus (ring, glow, zoom), no action yet. */
@Composable
private fun PlaceholderCard(width: Dp, height: Dp) {
    val colors = GateControlTvTheme.colors
    val shape = RoundedCornerShape(9.dp)
    Surface(
        onClick = {},
        modifier = Modifier.size(width, height),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = colors.panel,
            contentColor = colors.faint,
            focusedContainerColor = colors.panel2,
            focusedContentColor = colors.muted,
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, colors.line), shape = shape),
            focusedBorder = Border(BorderStroke(2.dp, colors.focus), shape = shape),
        ),
        glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow(elevationColor = colors.focusGlow, elevation = 16.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = TV_FOCUS_SCALE),
    ) {
        Text(
            text = stringResource(R.string.tv_placeholder),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.BottomStart).padding(9.dp),
        )
    }
}

/**
 * Whether the remote is on the rail right now. A page opened by moving over its icon must not pull the focus into
 * itself (its first card once loaded, [com.gatecontrol.android.tv.ui.drive.requestSoon]) — the next ▼ would otherwise
 * not reach the next icon. Main thread only (Compose focus).
 */
object TvRailFocus {
    var active: Boolean = false
        internal set
}
