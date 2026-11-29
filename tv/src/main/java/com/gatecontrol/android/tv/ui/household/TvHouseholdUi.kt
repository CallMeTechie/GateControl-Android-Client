package com.gatecontrol.android.tv.ui.household

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.gatecontrol.android.tv.R
import com.gatecontrol.android.notify.model.HouseholdNotice
import com.gatecontrol.android.tv.household.TvPerson
import com.gatecontrol.android.tv.household.TvSessionNotice
import com.gatecontrol.android.tv.household.TvSessionNoticeRules
import com.gatecontrol.android.tv.household.TvSigninError
import com.gatecontrol.android.tv.household.TvSigninProblem
import com.gatecontrol.android.tv.household.TvSigninQr
import com.gatecontrol.android.tv.household.TvSigninUi
import com.gatecontrol.android.tv.ui.components.TvButton
import com.gatecontrol.android.tv.ui.components.TvButtonStyle
import com.gatecontrol.android.tv.ui.components.TvTextInput
import com.gatecontrol.android.tv.ui.home.TvIcons
import com.gatecontrol.android.tv.ui.pair.TvQrCode
import com.gatecontrol.android.tv.ui.theme.GateControlTvTheme
import com.gatecontrol.android.tv.ui.theme.TV_FOCUS_SCALE
import kotlinx.coroutines.delay
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType

/**
 * The household mode in the start screen (mockups „Haushalt“ 1–4): the TV belongs to nobody; [person] null: nobody
 * signed in (pill „Haushalt · <Gerätename>“, „Anmelden“), else „angemeldet als <Name>“ and „Abmelden“.
 */
data class TvHouseholdBar(
    val deviceName: String?,
    val person: TvPerson?,
    val idleMinutes: Int,
    val onSignIn: () -> Unit,
    val onSignOut: () -> Unit,
)

/** The colour of a person (the server's key of the favourite colour; the palette of the portal's avatars). */
fun personColor(key: String?): Color = when (key) {
    "blue" -> Color(0xFF3B82F6)
    "teal" -> Color(0xFF14B8A6)
    "green" -> Color(0xFF22C55E)
    "lime" -> Color(0xFF84CC16)
    "yellow" -> Color(0xFFEAB308)
    "orange" -> Color(0xFFF97316)
    "pink" -> Color(0xFFEC4899)
    "purple" -> Color(0xFFA855F7)
    "indigo" -> Color(0xFF6366F1)
    "slate" -> Color(0xFF64748B)
    else -> Color(0xFF34D399)
}

/** A person's round avatar with the initials. */
@Composable
fun TvAvatar(person: TvPerson, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).background(personColor(person.color), CircleShape), contentAlignment = Alignment.Center) {
        Text(
            person.initials,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.SemiBold),
            color = Color(0xFF0B1220),
        )
    }
}

/** The pills of the status bar: who is „dran“ — the household or the person signed in (+ the sign-out hint). */
@Composable
fun TvHouseholdPills(bar: TvHouseholdBar) {
    val colors = GateControlTvTheme.colors
    val person = bar.person
    if (person == null) {
        Row(
            Modifier.height(22.dp).border(BorderStroke(1.dp, colors.info.copy(alpha = 0.5f)), RoundedCornerShape(11.dp))
                .background(colors.infoBg, RoundedCornerShape(11.dp)).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(TvIcons.Home, contentDescription = null, tint = colors.info, modifier = Modifier.size(12.dp))
            Text(
                bar.deviceName?.let { stringResource(R.string.tv_hh_pill_named, it) } ?: stringResource(R.string.tv_hh_pill),
                style = MaterialTheme.typography.labelMedium,
                color = colors.info,
            )
        }
    } else {
        Row(
            Modifier.height(24.dp).border(BorderStroke(1.dp, colors.line2), RoundedCornerShape(12.dp))
                .background(colors.panel2, RoundedCornerShape(12.dp)).padding(start = 2.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            TvAvatar(person, 18.dp)
            Text(stringResource(R.string.tv_hh_signed_in_as, person.name), style = MaterialTheme.typography.labelMedium, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(
            Modifier.height(20.dp).background(colors.infoBg, RoundedCornerShape(10.dp)).padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(TvIcons.Clock, contentDescription = null, tint = colors.info, modifier = Modifier.size(10.dp))
            Text(stringResource(R.string.tv_hh_idle_hint, bar.idleMinutes), style = MaterialTheme.typography.labelSmall, color = colors.info, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** „Anmelden“ / „Abmelden“ at the top right. */
@Composable
fun TvHouseholdButton(bar: TvHouseholdBar, modifier: Modifier = Modifier) {
    if (bar.person == null) {
        TvButton(stringResource(R.string.tv_hh_sign_in), onClick = bar.onSignIn, icon = TvIcons.SignIn, modifier = modifier)
    } else {
        TvButton(stringResource(R.string.tv_hh_sign_out), onClick = bar.onSignOut, icon = TvIcons.SignOut, modifier = modifier)
    }
}

/** The line at the bottom: the keys and what nobody signed in means — or how the sign-in ends. */
@Composable
fun TvHouseholdHints(bar: TvHouseholdBar, modifier: Modifier = Modifier) {
    val colors = GateControlTvTheme.colors
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (bar.person == null) {
            KeyChip("OK")
            Text(stringResource(R.string.tv_hh_key_open), style = MaterialTheme.typography.labelMedium, color = colors.muted)
            Spacer(Modifier.width(8.dp))
            KeyChip("☰")
            Text(stringResource(R.string.tv_hh_key_sign_in), style = MaterialTheme.typography.labelMedium, color = colors.muted)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.tv_hh_nobody), style = MaterialTheme.typography.labelSmall, color = colors.faint)
        } else {
            KeyChip("☰")
            Text(stringResource(R.string.tv_hh_key_long_sign_out), style = MaterialTheme.typography.labelMedium, color = colors.muted)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.tv_hh_ends_at_once), style = MaterialTheme.typography.labelSmall, color = colors.faint)
        }
    }
}

@Composable
private fun KeyChip(text: String) {
    val colors = GateControlTvTheme.colors
    Box(
        Modifier.height(18.dp).border(BorderStroke(1.dp, colors.line2), RoundedCornerShape(4.dp)).background(colors.panel, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = MaterialTheme.typography.labelSmall, color = colors.text) }
}

/** The actions of „Wer bist du?“. */
class TvSigninActions(
    val onChoose: (Long) -> Unit,
    val onPin: (String) -> Unit,
    val onCancel: () -> Unit,
)

/**
 * „Wer bist du?“ (mockup 2): left the QR code and code for the phone (recommended), right the people with a portal
 * PIN. Zurück or „Abbrechen“ closes it.
 */
@Composable
fun TvSigninDialog(ui: TvSigninUi, actions: TvSigninActions, idleMinutes: Int) {
    Dialog(onDismissRequest = actions.onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        TvSigninPanel(ui, actions, idleMinutes)
    }
}

/** The panel of [TvSigninDialog] (also drawn without the dialog window in the screenshots). */
@Composable
fun TvSigninPanel(ui: TvSigninUi, actions: TvSigninActions, idleMinutes: Int) {
    val colors = GateControlTvTheme.colors
    run {
        Column(
            Modifier.width(750.dp).background(colors.panel, RoundedCornerShape(14.dp))
                .border(BorderStroke(1.dp, colors.line2), RoundedCornerShape(14.dp)).padding(horizontal = 28.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.tv_hh_who), style = MaterialTheme.typography.headlineMedium, color = colors.text)
            Text(stringResource(R.string.tv_hh_who_desc, idleMinutes), style = MaterialTheme.typography.bodyMedium, color = colors.muted)
            Row(Modifier.fillMaxWidth().height(250.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    StepTitle("1", stringResource(R.string.tv_hh_way_phone), recommended = true)
                    PhoneWay(ui.qr)
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(colors.line2))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    StepTitle("2", stringResource(R.string.tv_hh_way_pin), recommended = false)
                    PinWay(ui, actions)
                }
            }
            ui.problem?.let { Text(problemText(it), style = MaterialTheme.typography.bodySmall, color = colors.warn) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TvButton(stringResource(R.string.tv_cancel), onClick = actions.onCancel)
                Spacer(Modifier.weight(1f))
                Text(stringResource(R.string.tv_hh_who_footer), style = MaterialTheme.typography.labelSmall, color = colors.faint)
            }
        }
    }
}

@Composable
private fun StepTitle(n: String, text: String, recommended: Boolean) {
    val colors = GateControlTvTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(20.dp).background(colors.accentBg, CircleShape), contentAlignment = Alignment.Center) {
            Text(n, style = MaterialTheme.typography.labelMedium, color = colors.accentText)
        }
        Text(text, style = MaterialTheme.typography.titleSmall, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (recommended) {
            Text(
                stringResource(R.string.tv_hh_recommended),
                maxLines = 1,
                softWrap = false,
                style = MaterialTheme.typography.labelSmall,
                color = colors.accentText,
                modifier = Modifier.background(colors.accentBg, RoundedCornerShape(9.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun PhoneWay(qr: TvSigninQr) {
    val colors = GateControlTvTheme.colors
    when (qr) {
        TvSigninQr.Loading -> Text(stringResource(R.string.tv_hh_qr_loading), style = MaterialTheme.typography.bodyMedium, color = colors.muted)
        is TvSigninQr.Failed -> Text(
            stringResource(
                when (qr.error) {
                    TvSigninError.NOT_SUPPORTED -> R.string.tv_hh_qr_old_server
                    TvSigninError.RATE_LIMITED -> R.string.tv_hh_qr_rate
                    TvSigninError.NETWORK -> R.string.tv_hh_qr_network
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.warn,
        )
        is TvSigninQr.Code -> Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            TvQrCode(qr.link, stringResource(R.string.tv_hh_qr_desc), size = 150.dp)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.tv_hh_qr_or_code), style = MaterialTheme.typography.bodySmall, color = colors.muted)
                Text(qr.code, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 2.sp), color = colors.text)
                Text(stringResource(R.string.tv_hh_qr_how), style = MaterialTheme.typography.bodySmall, color = colors.muted)
                var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                LaunchedEffect(qr.expiresAt) {
                    while (true) {
                        now = System.currentTimeMillis()
                        delay(1_000)
                    }
                }
                val left = ((qr.expiresAt - now) / 1000).coerceAtLeast(0)
                Text(
                    stringResource(R.string.tv_hh_qr_valid, "%d:%02d".format(left / 60, left % 60)),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.muted,
                )
            }
        }
    }
}

@Composable
private fun PinWay(ui: TvSigninUi, actions: TvSigninActions) {
    val colors = GateControlTvTheme.colors
    val people = ui.people
    when {
        people == null -> Text(stringResource(R.string.tv_hh_people_loading), style = MaterialTheme.typography.bodyMedium, color = colors.muted)
        people.isEmpty() -> Text(stringResource(R.string.tv_hh_people_none), style = MaterialTheme.typography.bodyMedium, color = colors.muted)
        else -> {
            val first = remember { FocusRequester() }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                people.take(MAX_TILES).forEachIndexed { i, tile ->
                    PersonTile(tile.person, chosen = tile.person.id == ui.chosen, locked = tile.locked, onClick = { actions.onChoose(tile.person.id) },
                        modifier = if (i == 0) Modifier.focusRequester(first) else Modifier)
                }
            }
            val chosen = people.firstOrNull { it.person.id == ui.chosen }
            if (chosen != null) {
                var pin by remember(chosen.person.id) { mutableStateOf("") }
                TvTextInput(
                    value = pin,
                    onValueChange = { v -> pin = v.filter { it in '0'..'9' }.take(6) },
                    label = stringResource(R.string.tv_hh_pin_of, chosen.person.name),
                    mono = true,
                    password = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        actions.onPin(pin)
                        pin = ""
                    }),
                )
                Text(stringResource(R.string.tv_hh_pin_hint), style = MaterialTheme.typography.labelSmall, color = colors.muted)
            }
        }
    }
}

@Composable
private fun PersonTile(person: TvPerson, chosen: Boolean, locked: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = GateControlTvTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Surface(
        onClick = onClick,
        modifier = modifier.size(width = 72.dp, height = 82.dp).semantics { contentDescription = person.name },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = colors.panel2,
            contentColor = colors.text,
            focusedContainerColor = colors.panel2,
            focusedContentColor = colors.text,
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(if (chosen) 2.dp else 1.dp, if (chosen) colors.accent else colors.line2), shape = shape),
            focusedBorder = Border(BorderStroke(2.dp, colors.focus), shape = shape),
        ),
        glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow(elevationColor = colors.focusGlow, elevation = 12.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = TV_FOCUS_SCALE),
    ) {
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TvAvatar(person, 36.dp)
            Text(person.name, style = MaterialTheme.typography.labelMedium, color = if (locked) colors.faint else colors.text, maxLines = 1)
        }
    }
}

@Composable
private fun problemText(p: TvSigninProblem): String = when (p) {
    is TvSigninProblem.WrongPin -> if (p.attemptsLeft != null) stringResource(R.string.tv_hh_pin_wrong_left, p.attemptsLeft) else stringResource(R.string.tv_hh_pin_wrong)
    is TvSigninProblem.Locked -> stringResource(R.string.tv_hh_pin_locked, p.minutes)
    TvSigninProblem.NoPin -> stringResource(R.string.tv_hh_pin_none)
    TvSigninProblem.ChildNotAllowed -> stringResource(R.string.tv_hh_child_not_allowed)
    TvSigninProblem.NotAllowed -> stringResource(R.string.tv_hh_not_allowed)
    TvSigninProblem.Network -> stringResource(R.string.tv_hh_qr_network)
}

/** „Noch da, <Name>?“ (mockup 4): 60 s before the sign-out without a key; any key keeps the person signed in. */
@Composable
fun TvStillThereDialog(person: TvPerson, secondsLeft: Int, onStay: () -> Unit, onSignOut: () -> Unit) {
    Dialog(onDismissRequest = onStay, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        TvStillTherePanel(person, secondsLeft, onStay, onSignOut)
    }
}

/** The panel of [TvStillThereDialog]. */
@Composable
fun TvStillTherePanel(person: TvPerson, secondsLeft: Int, onStay: () -> Unit, onSignOut: () -> Unit) {
    val colors = GateControlTvTheme.colors
    val stay = remember { FocusRequester() }
    run {
        Column(
            Modifier.width(440.dp).background(colors.panel, RoundedCornerShape(12.dp))
                .border(BorderStroke(1.dp, colors.warn.copy(alpha = 0.6f)), RoundedCornerShape(12.dp)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(TvIcons.Clock, contentDescription = null, tint = colors.warn, modifier = Modifier.size(16.dp))
                Text(stringResource(R.string.tv_hh_still_there, person.name), style = MaterialTheme.typography.titleLarge, color = colors.text)
            }
            Text(
                stringResource(R.string.tv_hh_still_there_desc, "%d:%02d".format(secondsLeft / 60, secondsLeft % 60)),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.muted,
            )
            Box(Modifier.fillMaxWidth().height(4.dp).background(colors.line2, RoundedCornerShape(2.dp))) {
                Box(Modifier.fillMaxWidth(secondsLeft.coerceIn(0, 60) / 60f).height(4.dp).background(colors.warn, RoundedCornerShape(2.dp)))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvButton(stringResource(R.string.tv_hh_stay), onClick = onStay, style = TvButtonStyle.Primary, modifier = Modifier.focusRequester(stay))
                TvButton(stringResource(R.string.tv_hh_sign_out_now), onClick = onSignOut, icon = TvIcons.SignOut)
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { stay.requestFocus() } }
}

/**
 * A new mail or chat message of the person signed in (server ≥ 1.331.0): at the bottom right like the doorbell's window,
 * sender and subject / short text only, for [TvSessionNoticeRules.SHOW_MS] with a bar running down. Never takes the
 * focus (the remote keeps working where it was); gone at once when the person signs out.
 */
@Composable
fun TvSessionNoticeOverlay(notice: TvSessionNotice?, modifier: Modifier = Modifier) {
    val n = notice ?: return
    val colors = GateControlTvTheme.colors
    var left by remember(n.key) { mutableFloatStateOf(1f) }
    LaunchedEffect(n.key) {
        val steps = 100
        for (i in steps downTo 0) {
            left = i / steps.toFloat()
            delay(TvSessionNoticeRules.SHOW_MS / steps)
        }
    }
    val label = stringResource(if (n.kind == HouseholdNotice.Kind.MAIL) R.string.tv_hh_notice_mail else R.string.tv_hh_notice_chat, n.person)
    Box(modifier.fillMaxSize()) {
        Column(
            Modifier.align(Alignment.BottomEnd).padding(28.dp).width(380.dp)
                .background(colors.panel, RoundedCornerShape(12.dp))
                .border(BorderStroke(1.dp, colors.line2), RoundedCornerShape(12.dp))
                .padding(12.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (n.kind == HouseholdNotice.Kind.MAIL) TvIcons.Mail else TvIcons.Chat, contentDescription = null, tint = colors.accentText, modifier = Modifier.size(16.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(n.title, style = MaterialTheme.typography.titleMedium, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (n.body.isNotBlank()) Text(n.body, style = MaterialTheme.typography.bodySmall, color = colors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Box(Modifier.fillMaxWidth().height(3.dp).background(colors.line, RoundedCornerShape(2.dp))) {
                Box(Modifier.fillMaxWidth(left).height(3.dp).background(colors.accent, RoundedCornerShape(2.dp)))
            }
        }
    }
}

private const val MAX_TILES = 6
