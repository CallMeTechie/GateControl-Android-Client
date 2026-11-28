package com.gatecontrol.android.ui.quickactions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.layout.StartEntry
import com.gatecontrol.android.layout.StartLayout
import com.gatecontrol.android.quickactions.QuickActionActivity
import com.gatecontrol.android.quickactions.QuickActionBadgeView
import com.gatecontrol.android.quickactions.QuickActionDeviceGroup
import com.gatecontrol.android.quickactions.QuickActionDevices
import com.gatecontrol.android.quickactions.QuickActionIcons
import com.gatecontrol.android.quickactions.QuickActionItem
import com.gatecontrol.android.quickactions.QuickActionLongPress
import com.gatecontrol.android.quickactions.QuickActionTileBadges
import com.gatecontrol.android.quickactions.QuickActionsLoad
import com.gatecontrol.android.quickactions.StartWidgetPin
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcCard
import com.gatecontrol.android.ui.components.GcChevron
import com.gatecontrol.android.ui.components.GcIconSquare
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcListRow
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcSectionLabel
import com.gatecontrol.android.ui.components.GcSubpageBar
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.theme.GateControlTheme
import kotlinx.coroutines.delay

/**
 * "Schnellaktionen und Widgets": the plugins' devices for this device's
 * user, one row each, grouped by plugin. Nothing is switched here: a tap
 * opens the sheet to put the device on the start tab as buttons or as a
 * widget ([PinSheet]); the chips tell how it is pinned. A long press on a
 * door's row opens the door screen ([onOpenDoor]).
 */
@Composable
fun QuickActionsScreen(
    onBack: () -> Unit,
    onOpenDoor: (() -> Unit)? = null,
    /** "Erinnerung für dieses Gerät" in the pin sheet: the reminder editor for the action `<plugin>/<id>` (null: no such row). */
    onNewReminder: ((actionId: String) -> Unit)? = null,
    /** The widget page beside Start the list was opened from: what is pinned here joins it (null: Start). */
    page: String? = null,
    viewModel: QuickActionsViewModel = hiltViewModel(),
) {
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val pins by viewModel.pins.collectAsStateWithLifecycle()
    val widgets by viewModel.widgets.collectAsStateWithLifecycle()
    val load by viewModel.load.collectAsStateWithLifecycle()
    val extra = GateControlTheme.extraColors
    var sheetFor by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { viewModel.refresh() }

    val pinnedKeys = pins.map { it.key }.toSet()
    val widgetKeys = widgets.mapNotNull { pin -> pin.resolve(devices)?.key }.toSet()

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            GcSubpageBar(
                title = stringResource(R.string.start_edit_actions),
                onBack = onBack,
                backDescription = stringResource(R.string.common_back),
            )
        }
        item {
            Text(
                stringResource(R.string.quick_actions_list_hint),
                style = MaterialTheme.typography.bodySmall,
                color = extra.muted,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        // Mail (1.4.0): the calendar widget and favourites as tiles
        item(key = "mail") {
            com.gatecontrol.android.ui.mail.start.MailStartChooser(page, Modifier.padding(horizontal = 16.dp))
        }
        val notice = when (load) {
            QuickActionsLoad.Unsupported -> R.string.quick_actions_unsupported
            QuickActionsLoad.NotConfigured -> R.string.quick_actions_not_configured
            is QuickActionsLoad.Failed -> R.string.quick_actions_failed
            QuickActionsLoad.Loaded -> if (devices.isEmpty()) R.string.quick_actions_none else null
            else -> null
        }
        if (load == QuickActionsLoad.Loading && devices.isEmpty()) {
            item {
                Row(Modifier.fillMaxWidth().padding(32.dp), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (notice != null) {
            item {
                GcBanner(
                    tone = if (load is QuickActionsLoad.Failed) GcTone.Warn else GcTone.Info,
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) {
                    Text(stringResource(notice), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        devices.groupBy { it.pluginName }.forEach { (plugin, group) ->
            item(key = "h:$plugin") {
                GcSectionLabel(plugin, Modifier.padding(start = 20.dp, top = 4.dp))
            }
            item(key = "c:$plugin") {
                GcCard(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    contentPadding = PaddingValues(0.dp),
                    verticalArrangement = Arrangement.Top,
                ) {
                    group.forEachIndexed { index, device ->
                        if (index > 0) GcRowDivider(Modifier.padding(horizontal = 14.dp))
                        DeviceRow(
                            device = device,
                            buttons = device.actions.count { it.key in pinnedKeys },
                            widget = device.key in widgetKeys,
                            onClick = { sheetFor = device.key },
                            onLongPress = device.actions.firstNotNullOfOrNull { longPress(it, onOpenDoor) },
                        )
                    }
                }
            }
        }
    }

    val open = sheetFor?.let { key -> devices.firstOrNull { it.key == key } }
    if (open != null) {
        PinSheet(
            device = open,
            pinnedActionIds = open.actions.filter { it.key in pinnedKeys }.map { it.id }.toSet(),
            widgetPin = widgets.firstOrNull { it.resolve(devices)?.key == open.key },
            onSaveButtons = { ids -> viewModel.setButtons(open, ids, page); sheetFor = null },
            onSaveWidget = { parts, wide -> viewModel.setWidget(open, parts, wide, page); sheetFor = null },
            onRemoveWidget = { viewModel.removeWidget(open.key); sheetFor = null },
            onDismiss = { sheetFor = null },
            onReminder = onNewReminder?.let { start -> { sheetFor = null; start(open.carrier?.key ?: open.actions.first().key) } },
        )
    } else if (sheetFor != null && devices.isNotEmpty()) {
        sheetFor = null
    }
}

/** One device of the list: icon, name, what it is, chips for how it is pinned; never switches anything. */
@Composable
private fun DeviceRow(
    device: QuickActionDeviceGroup,
    buttons: Int,
    widget: Boolean,
    onClick: () -> Unit,
    onLongPress: (() -> Unit)?,
) {
    val extra = GateControlTheme.extraColors
    val pinned = buttons > 0 || widget
    val icon = remember(device.icon) { QuickActionIcons.vector(device.icon) }
    val description = device.subtitle
        ?: if (device.actions.size > 1) pluralStringResource(R.plurals.device_actions_count, device.actions.size, device.actions.size)
        else device.actions.firstOrNull()?.subtitle
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(if (pinned) Modifier.background(extra.accentBg.copy(alpha = 0.5f)) else Modifier)
            .combinedClickable(
                role = Role.Button,
                onLongClickLabel = onLongPress?.let { stringResource(R.string.door_open_screen) },
                onLongClick = onLongPress,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        GcIconSquare(size = 40.dp, background = if (pinned) extra.accentBg else extra.panel2) {
            Icon(icon, contentDescription = null, tint = if (pinned) extra.accentText else extra.muted, modifier = Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(device.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (description != null) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = extra.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (widget) PinChip(stringResource(R.string.quick_actions_as_widget), extra.accentText, extra.accentBg)
            if (buttons > 0) PinChip(pluralStringResource(R.plurals.quick_actions_chip_buttons, buttons, buttons), extra.blue, extra.blueBg)
        }
        GcChevron()
    }
}

@Composable
private fun PinChip(text: String, color: Color, background: Color) {
    Box(
        Modifier.clip(RoundedCornerShape(7.dp)).background(background).padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold), color = color, maxLines = 1)
    }
}

/** How often the start tab asks for the actions (widget values) while it is visible. */
private const val REFRESH_MS = 60_000L

/**
 * What the start tab's quick actions need once, whatever part of them a
 * layout shows where: the refresh when the tab becomes visible and every
 * 60 s while it is (actions and the account's order), the result toasts,
 * "Ausführen?" and the pin sheet a long press on a widget or button opens
 * (with "Erinnerung für dieses Gerät" when [onNewReminder] is given — it
 * gets the action's key `<plugin>/<id>` — and "Start-Tab anordnen",
 * [onArrange] with the page the sheet was opened on, null: Start). Once
 * for Start and its pages together (they share the view model).
 */
@Composable
fun QuickActionsEffects(
    onArrange: (page: String?) -> Unit,
    onNewReminder: ((actionId: String) -> Unit)? = null,
    viewModel: QuickActionsViewModel = hiltViewModel(),
) {
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val pins by viewModel.pins.collectAsStateWithLifecycle()
    val widgets by viewModel.widgets.collectAsStateWithLifecycle()
    val sheet by viewModel.sheet.collectAsStateWithLifecycle()
    val confirming by viewModel.confirming.collectAsStateWithLifecycle()
    val access by viewModel.layoutAccess.collectAsStateWithLifecycle()

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.refreshLayout()
            while (true) {
                viewModel.refresh()
                delay(REFRESH_MS)
            }
        }
    }
    ResultToasts(viewModel)
    confirming?.let { item ->
        ConfirmDialog(item, onConfirm = viewModel::confirm, onDismiss = viewModel::cancelConfirm)
    }
    val request = sheet ?: return
    // Offline the device may only be known from the stored pins (a widget's copy, the buttons).
    val device = devices.firstOrNull { it.key == request.deviceKey }
        ?: widgets.firstNotNullOfOrNull { pin -> pin.resolve(devices)?.takeIf { it.key == request.deviceKey } }
        ?: QuickActionDevices.group(pins).firstOrNull { it.key == request.deviceKey }
    if (device == null) {
        LaunchedEffect(request) { viewModel.closeSheet() }
        return
    }
    val pinnedKeys = pins.map { it.key }.toSet()
    PinSheet(
        device = device,
        pinnedActionIds = device.actions.filter { it.key in pinnedKeys }.map { it.id }.toSet(),
        widgetPin = widgets.firstOrNull { it.resolve(devices)?.key == device.key },
        onSaveButtons = { ids -> viewModel.setButtons(device, ids, request.page); viewModel.closeSheet() },
        onSaveWidget = { parts, wide -> viewModel.setWidget(device, parts, wide, request.page); viewModel.closeSheet() },
        onRemoveWidget = { viewModel.removeWidget(device.key); viewModel.closeSheet() },
        onDismiss = viewModel::closeSheet,
        fromStart = request.fromStart,
        startOnWidget = request.widget,
        onReminder = onNewReminder?.let { open ->
            {
                viewModel.closeSheet()
                open(request.action ?: device.carrier?.key ?: device.actions.first().key)
            }
        },
        onArrange = { viewModel.closeSheet(); onArrange(request.page) },
        arrangeLocked = access.locked,
    )
}

/**
 * Start-tab tiles of the plugins: the pinned actions as icon buttons, five
 * to a row with the title below (a switch filled while on, or in its own
 * look per state, e.g. a green closed / red open lock), in the arranged
 * order. With nothing pinned but actions available only a quiet hint that
 * a long press on the tab sets it up; hidden without actions. A long press
 * on a tile opens its settings ([PinSheet]), on a door the door screen.
 */
@Composable
fun StartTiles(
    modifier: Modifier = Modifier,
    /** Long press on a door action: the door screen (null: door plugin not listed). */
    onOpenDoor: (() -> Unit)? = null,
    /** The widget page beside Start these tiles stand on (null: Start). */
    page: String? = null,
    viewModel: QuickActionsViewModel = hiltViewModel(),
) {
    val pins by viewModel.pins.collectAsStateWithLifecycle()
    val actions by viewModel.actions.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val widgetPins by viewModel.widgets.collectAsStateWithLifecycle()
    val pages by viewModel.pages.collectAsStateWithLifecycle()
    val running by viewModel.running.collectAsStateWithLifecycle()
    val extra = GateControlTheme.extraColors
    val hasWidgets = widgetPins.any { it.resolve(devices) != null }
    val tileEntries = pages[page].orEmpty().filter { it is StartEntry.Tile || it is StartEntry.Contact }
    val order = tileEntries.filterIsInstance<StartEntry.Tile>().map { it.action }
    val settingsLabel = stringResource(R.string.start_tile_settings)
    // Only this page's buttons (a button on another page beside Start is not shown here).
    val here = order.toSet()
    val shown = StartLayout.ordered(pins.filter { it.key in here }, order) { it.key }
    // Mail's favourites pinned here (Mail 1.4.0), among the buttons in the arranged order.
    val contacts = com.gatecontrol.android.ui.mail.start.rememberStartContacts()
    val contactsHere = tileEntries.any { it is StartEntry.Contact && it.id in contacts }

    // People who may only see cameras have no door quick action: the row "Tür & Kamera" on Start (DoorEntry).
    val load by viewModel.load.collectAsStateWithLifecycle()
    var actionsSeen by remember { mutableStateOf(false) }
    if (load == com.gatecontrol.android.quickactions.QuickActionsLoad.Loaded) actionsSeen = true
    if (onOpenDoor != null && com.gatecontrol.android.quickactions.DoorEntry.show(doorListed = true, page = page, loaded = actionsSeen, actions = actions)) {
        DoorEntryRow(onOpenDoor, modifier)
    }

    when (val row = QuickActionsRow.of(shown, actions, hasWidgets || page != null || contactsHere)) {
        QuickActionsRow.Hidden -> Unit
        QuickActionsRow.Choose -> Text(
            stringResource(R.string.start_edit_hint),
            style = MaterialTheme.typography.bodySmall,
            color = extra.faint,
            textAlign = TextAlign.Center,
            modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        is QuickActionsRow.Tiles -> if (row.items.isNotEmpty() || contactsHere) {
            val byKey = row.items.associateBy { it.key }
            // A device's badge (a lock's battery, a car's charge level) on its first button in the arranged order only.
            val tileItems = tileEntries.mapNotNull { (it as? StartEntry.Tile)?.let { t -> byKey[t.action] } }
            val badges = QuickActionTileBadges.of(tileItems, actions)
            // Only what is shown takes a place in the rows (a pin the server no longer has, a contact gone).
            val cells: List<@Composable (Dp) -> Unit> = tileEntries.mapNotNull { entry ->
                when (entry) {
                    is StartEntry.Contact -> contacts[entry.id]?.let { pin -> @Composable { w: Dp -> com.gatecontrol.android.ui.mail.start.ContactTile(pin, w) } }
                    is StartEntry.Tile -> byKey[entry.action]?.let { item ->
                        @Composable { w: Dp ->
                            val door = longPress(item, onOpenDoor)
                            QuickActionTile(
                                item = item,
                                width = w,
                                running = running == item.key,
                                badge = badges[item.key],
                                onClick = { viewModel.ask(item) },
                                onLongPress = door ?: { viewModel.openSheet(PinSheetRequest(item.deviceKey, widget = false, action = item.key, page = page)) },
                                longPressLabel = if (door != null) stringResource(R.string.door_open_screen) else settingsLabel,
                            )
                        }
                    }
                    else -> null
                }
            }
            StartTileRows(cells, modifier)
        }
    }
}

/**
 * The start tab's buttons in rows: at least five in a row (StartTileGrid),
 * the tile's width worked out from the space there is — a narrow phone
 * makes them smaller instead of wrapping, a tablet fits more.
 */
@Composable
internal fun StartTileRows(cells: List<@Composable (Dp) -> Unit>, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth().testTag(START_TILES_TAG)) {
        val density = LocalDensity.current
        val gapPx = with(density) { TILE_GAP.roundToPx() }
        val columns = StartTileGrid.columns(constraints.maxWidth, gapPx, with(density) { TILE_MAX_WIDTH.roundToPx() })
        val tile = with(density) { StartTileGrid.tileWidth(constraints.maxWidth, gapPx, columns).toDp() }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            cells.chunked(columns).forEach { rowCells ->
                Row(horizontalArrangement = Arrangement.spacedBy(TILE_GAP)) {
                    rowCells.forEach { it(tile) }
                }
            }
        }
    }
}

internal const val START_TILES_TAG = "start-tiles"

/** "Tür & Kamera · Kameras ansehen" on Start for people without a door quick action (DoorEntry). */
@Composable
private fun DoorEntryRow(onOpenDoor: () -> Unit, modifier: Modifier = Modifier) {
    val extra = GateControlTheme.extraColors
    GcCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 4.dp)) {
        GcListRow(
            title = stringResource(R.string.door_screen_title),
            description = stringResource(R.string.door_entry_desc),
            onClick = onOpenDoor,
            leading = { GcIconSquare { Icon(GcIcons.Camera, contentDescription = null, tint = extra.accentText, modifier = Modifier.size(22.dp)) } },
            trailing = { GcChevron() },
        )
    }
}

/**
 * The start tab's cards below the tiles in the arranged order: widgets of
 * the plugins' devices ([QuickActionWidgetCard]), the Info card ([info])
 * and the usage card ([usage]). Two half-width widgets in a row share it
 * at the same height. A long press on a widget opens its settings, on a
 * door's the door screen.
 */
@Composable
fun StartCards(
    cards: List<StartEntry>,
    info: @Composable () -> Unit,
    usage: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    /** The DNS protection's tile (Start only). */
    dns: @Composable () -> Unit = {},
    onOpenDoor: (() -> Unit)? = null,
    /** The widget page beside Start these cards stand on (null: Start). */
    page: String? = null,
    viewModel: QuickActionsViewModel = hiltViewModel(),
) {
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val widgetPins by viewModel.widgets.collectAsStateWithLifecycle()
    val running by viewModel.running.collectAsStateWithLifecycle()
    val adjusting by viewModel.adjusting.collectAsStateWithLifecycle()
    val alerts by viewModel.alerts.collectAsStateWithLifecycle()
    val planned by viewModel.planned.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        viewModel.refreshAlerts()
        onPauseOrDispose { }
    }
    val resolved = widgetPins.mapNotNull { pin -> pin.resolve(devices)?.let { pin.device to (pin to it) } }.toMap()
    // Widgets whose device is gone (and no copy kept) are left out before pairing, so no half stands alone by mistake.
    val shown = cards.filter { it !is StartEntry.Widget || it.device in resolved }
    val settingsLabel = stringResource(R.string.start_widget_settings)
    val doorLabel = stringResource(R.string.door_open_screen)

    @Composable
    fun WidgetFor(entry: StartEntry.Widget, cardModifier: Modifier, fill: Boolean) {
        val (pin, device) = resolved[entry.device] ?: return
        val door = device.actions.firstNotNullOfOrNull { longPress(it, onOpenDoor) }
        QuickActionWidgetCard(
            device = device,
            parts = pin.shownParts(device),
            running = running,
            adjusting = adjusting,
            onRun = viewModel::ask,
            onLongPress = door ?: { viewModel.openSheet(PinSheetRequest(device.key, widget = true, page = page)) },
            longPressLabel = if (door != null) doorLabel else settingsLabel,
            onControl = { carrier, control, value -> viewModel.control(carrier, control, value) },
            modifier = cardModifier,
            fillHeight = fill,
            alert = alerts.isNotEmpty() && device.actions.any { "${it.plugin}/${it.id}" in alerts },
            planned = planned.isNotEmpty() && device.actions.any { "${it.plugin}/${it.id}" in planned },
        )
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        StartLayout.rows(shown).forEach { row ->
            val first = row.first()
            when {
                row.size == 2 -> Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(WIDGET_GAP),
                ) {
                    row.forEach { WidgetFor(it as StartEntry.Widget, Modifier.weight(1f), fill = true) }
                }
                first is StartEntry.Widget && !first.wide -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(WIDGET_GAP)) {
                    WidgetFor(first, Modifier.weight(1f), fill = false)
                    Spacer(Modifier.weight(1f))
                }
                first is StartEntry.Widget -> WidgetFor(first, Modifier.fillMaxWidth(), fill = false)
                first == StartEntry.Agenda -> com.gatecontrol.android.ui.mail.start.MailAgendaCard(page = page)
                first == StartEntry.Info -> info()
                first == StartEntry.Usage -> usage()
                first == StartEntry.Dns -> dns()
            }
        }
    }
}

/** What the start screen shows of the quick action buttons (pure, unit-tested). */
sealed interface QuickActionsRow {
    /** Nothing pinned and the server has no actions (or none known yet). */
    data object Hidden : QuickActionsRow

    /** Actions available, nothing pinned: only the hint how to set the tab up. */
    data object Choose : QuickActionsRow

    /** The pinned buttons with the server's current title, icon and state where known (may be empty beside widgets). */
    data class Tiles(val items: List<QuickActionItem>) : QuickActionsRow

    companion object {
        fun of(pins: List<QuickActionItem>, actions: List<QuickActionItem>, hasWidgets: Boolean = false): QuickActionsRow {
            if (pins.isEmpty() && !hasWidgets) return if (actions.isEmpty()) Hidden else Choose
            val byKey = actions.associateBy { it.key }
            return Tiles(pins.map { pin -> byKey[pin.key] ?: pin })
        }
    }
}

private val TILE_GAP = 10.dp

/** The widest a start tab button grows before a row takes one more (never fewer than five). */
private val TILE_MAX_WIDTH = 84.dp
private val WIDGET_GAP = 12.dp
private val TileShape = RoundedCornerShape(18.dp)

/** Colour and background of a look's tone (good green, warn amber, crit red, neutral grey). */
@Composable
internal fun toneColors(tone: String?): Pair<Color, Color>? {
    val extra = GateControlTheme.extraColors
    return when (tone) {
        "good" -> extra.accentText to extra.accentBg
        "warn" -> extra.warn to extra.warnBg
        "crit" -> MaterialTheme.colorScheme.error to extra.errorBg
        "neutral" -> extra.muted to extra.panel2
        else -> null
    }
}

/**
 * One pinned action: icon tile and its title below; [width] of the column.
 * A switch is filled while on — or, with its own look, tinted in the
 * state's tone with the state's icon; progress while it runs. [badge]: its
 * device's badge in the corner (on the device's first button only, see
 * [QuickActionTileBadges]).
 */
@Composable
internal fun QuickActionTile(
    item: QuickActionItem,
    width: Dp,
    running: Boolean,
    onClick: () -> Unit,
    onLongPress: (() -> Unit)?,
    longPressLabel: String? = null,
    badge: QuickActionBadgeView? = QuickActionBadgeView.of(item),
) {
    val extra = GateControlTheme.extraColors
    val scheme = MaterialTheme.colorScheme
    val on = item.isOn
    val toned = toneColors(item.currentLook?.tone)
    val stateText = if (item.toggle) stringResource(if (on) R.string.quick_action_on else R.string.quick_action_off) else null
    val icon = remember(item.displayIcon) { QuickActionIcons.vector(item.displayIcon) }
    val glyph = when {
        toned != null -> toned.first
        on -> scheme.onPrimary
        item.toggle -> extra.muted
        else -> scheme.onSurface
    }
    Column(
        Modifier
            .width(width)
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(
                enabled = !running,
                role = if (item.toggle) Role.Switch else Role.Button,
                onLongClickLabel = longPressLabel,
                onLongClick = onLongPress,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) { if (stateText != null && toned == null) stateDescription = stateText },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(width)
                .clip(TileShape)
                .then(
                    when {
                        toned != null -> Modifier.background(toned.second).border(1.dp, toned.first.copy(alpha = 0.4f), TileShape)
                        on -> Modifier.background(scheme.primary)
                        else -> Modifier.background(scheme.surface).border(1.dp, extra.border2, TileShape)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (running) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(22.dp), color = glyph)
            } else {
                Icon(icon, contentDescription = null, tint = glyph, modifier = Modifier.size(28.dp))
            }
            badge?.let {
                // In the tile's own colour; a low battery (warn / crit) in its state's colour, except on a filled switch.
                val tint = if (it.tone == "warn" || it.tone == "crit") (if (on && toned == null) glyph else stateColors(it.tone).first) else glyph
                TileBadge(it, tint, Modifier.align(Alignment.TopEnd).padding(horizontal = 5.dp, vertical = 4.dp))
            }
        }
        // Two lines, broken only between words; the size steps down until each
        // word fits whole: „Haustür öffnen“, „Aufgesperrt“ fit a fifth of a row.
        TileLabel(item.title, color = toned?.first ?: if (on) extra.accentText else scheme.onSurface)
    }
}

/**
 * The widget's badge on a start-tab button (core 1.175+, e.g. a car's
 * battery): a small battery-like icon and the value („78 %“) in the
 * button's top right corner, without a backing, in [tint] — the tile's own
 * colour, so it reads on every tone in light and dark.
 */
@Composable
internal fun TileBadge(badge: QuickActionBadgeView, tint: Color, modifier: Modifier = Modifier) {
    val glyph = remember(badge.icon) { QuickActionIcons.vectorOrNull(badge.icon) } ?: return
    Row(
        modifier
            .semantics { contentDescription = badge.description }
            .testTag(TILE_BADGE_TAG),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(glyph, contentDescription = null, tint = tint, modifier = Modifier.size(10.dp))
        if (badge.text != null) {
            Text(badge.text.orEmpty(), style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold), color = tint, maxLines = 1)
        }
    }
}

internal const val TILE_BADGE_TAG = "tile-badge"

/** Long press of [item] (QuickActionLongPress): a door action opens the door screen, others have none. */
internal fun longPress(item: QuickActionItem, onOpenDoor: (() -> Unit)?): (() -> Unit)? =
    when (QuickActionLongPress.target(item, doorListed = onOpenDoor != null)) {
        QuickActionLongPress.Target.DOOR -> onOpenDoor
        null -> null
    }

@Composable
private fun ResultToasts(viewModel: QuickActionsViewModel) {
    val context = LocalContext.current
    LaunchedEffect(viewModel) {
        viewModel.results.collect { (item, result) -> QuickActionActivity.showResult(context, item, result) }
    }
}

@Composable
private fun ConfirmDialog(item: QuickActionItem, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.quick_action_confirm_title, item.confirmLabel)) },
        text = { Text(item.subtitle ?: item.deviceTitle ?: item.pluginName) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.quick_action_confirm_run)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
