package com.gatecontrol.android.ui.dnsprotect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gatecontrol.android.R
import com.gatecontrol.android.dnsprotect.DnsHome
import com.gatecontrol.android.dnsprotect.DnsLogic
import com.gatecontrol.android.dnsprotect.DnsPage
import com.gatecontrol.android.dnsprotect.DnsPageAsk
import com.gatecontrol.android.dnsprotect.DnsPageChoice
import com.gatecontrol.android.dnsprotect.DnsPageGrant
import com.gatecontrol.android.dnsprotect.DnsPages
import com.gatecontrol.android.dnsprotect.DnsSnapshot
import com.gatecontrol.android.network.HomeProofSender
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcCard
import com.gatecontrol.android.ui.components.GcChevron
import com.gatecontrol.android.ui.components.GcChip
import com.gatecontrol.android.ui.components.GcFilterChip
import com.gatecontrol.android.ui.components.GcIconSquare
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcListRow
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcSectionLabel
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.ui.theme.MonoFontFamily
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId

/** What the cards of „Eine Seite geht nicht?“ do. */
internal class DnsPageActions(
    val open: (DnsPage) -> Unit = {},
    val enter: (Int?, String?) -> Unit = { _, _ -> },
    val end: (DnsPageGrant) -> Unit = {},
    val answer: (Long, Boolean, String?) -> Unit = { _, _, _ -> },
    val request: (Boolean) -> Unit = {},
    val prove: () -> Unit = {},
    val vpn: () -> Unit = {},
)

/**
 * One blocked page opened for a while (plugin 1.3, `status.pages`; at home without the VPN 1.4, `status.home`): the children's
 * questions, what is open right now, what was last blocked here. What may be done is the server's word; without it there is nothing.
 */
@Composable
internal fun DnsPagesCards(ui: DnsUiState, snapshot: DnsSnapshot, actions: DnsPageActions) {
    val p = snapshot.status.pages ?: return
    val home = snapshot.status.home
    // (while a sheet is open it says so itself)
    if (ui.page == null && ui.entry == null) ui.said?.let { Said(it) }
    p.inbox.forEach { InboxCard(it, p.choices, snapshot, !ui.working, actions) }
    if (p.running.isNotEmpty()) RunningCard(stringResource(R.string.dns_pages_running), stringResource(R.string.dns_pages_running_hint), p.running, true, snapshot, !ui.working, actions)
    if (ui.fresh && p.running.isNotEmpty()) Info(GcIcons.Clock, stringResource(R.string.dns_pages_reload_title), stringResource(R.string.dns_pages_reload))
    when {
        // (may nothing be done here anyway, being assigned does not help either)
        home != null && home.state != DnsHome.READY && (p.reason == null || home.state == DnsHome.REQUESTED) -> HomeCard(home, p.reason != null, ui.problem, !ui.working, actions)
        p.mode != null || p.reason == "profile" || p.reason == "children" -> BlockedCard(ui, p, actions)
    }
    if (p.asks.isNotEmpty()) AsksCard(p.asks)
    if (p.children.any { it.devices.isNotEmpty() }) ChildrenCard(p, snapshot, !ui.working, actions)
}

@Composable
private fun Title(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)

@Composable
private fun Desc(text: String, modifier: Modifier = Modifier) = Text(text, style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.muted, modifier = modifier)

@Composable
private fun Said(s: DnsSaid) {
    GcBanner(tone = if (s.error) GcTone.Error else GcTone.Ok, icon = if (s.error) GcIcons.Alert else GcIcons.ShieldCheck) {
        Text(
            s.text ?: s.res?.let { stringResource(it) }.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun Info(icon: ImageVector, title: String, text: String) {
    GcBanner(tone = GcTone.Info, icon = icon) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onSurface)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** A box in a card: an address, or why something does not work. */
@Composable
private fun Panel(icon: ImageVector?, title: String, text: String?, mono: Boolean = false) {
    val extra = GateControlTheme.extraColors
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(extra.panel2).padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (icon != null) Icon(icon, contentDescription = null, tint = extra.accentText, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall.let { if (mono) it.copy(fontFamily = MonoFontFamily) else it }, color = MaterialTheme.colorScheme.onSurface)
            if (text != null) Desc(text)
        }
    }
}

/** An address with a line below it and what can be done. */
@Composable
private fun PageRow(domain: String, sub: String, left: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(domain, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp), color = MaterialTheme.colorScheme.onSurface)
            Desc(sub)
            if (left != null) Text(left, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily), color = GateControlTheme.extraColors.accentText)
        }
        trailing()
    }
}

@Composable
private fun RowCard(title: String, hint: String?, rows: List<@Composable () -> Unit>) {
    GcCard(contentPadding = PaddingValues(vertical = 0.dp), verticalArrangement = Arrangement.Top) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Title(title)
            if (hint != null) Desc(hint)
        }
        rows.forEach { row ->
            GcRowDivider()
            row()
        }
    }
}

@Composable
private fun SmallButton(text: String, enabled: Boolean, onClick: () -> Unit) = GcOutlineButton(text, onClick, enabled = enabled, fillWidth = false, minHeight = 40.dp)

@Composable
private fun BlockedCard(ui: DnsUiState, p: DnsPages, actions: DnsPageActions) {
    val none = stringResource(R.string.dns_pages_none)
    if (p.mode == null) {
        GcCard { Title(stringResource(R.string.dns_pages_title)); Desc(stringResource(if (p.reason == "children") R.string.dns_pages_reasons_children else R.string.dns_pages_reasons_profile)) }
        return
    }
    val hint = listOfNotNull(stringResource(R.string.dns_pages_hint_ask).takeIf { p.mode == DnsPages.ASK }, stringResource(if (p.recent) R.string.dns_pages_hint else R.string.dns_pages_hint_typed)).joinToString(" ")
    val rows = buildList<@Composable () -> Unit> {
        if (p.recent) ui.recent?.let { recent ->
            if (recent.isEmpty()) add { Desc(none, Modifier.padding(16.dp)) }
            recent.forEach { e -> add { RecentRow(e, p, !ui.working, actions) } }
        }
        add {
            GcListRow(
                title = stringResource(if (p.recent) R.string.dns_pages_not_listed else R.string.dns_pages_enter),
                description = if (p.recent) stringResource(R.string.dns_pages_enter) else null,
                onClick = { actions.enter(null, null) }, trailing = { GcChevron() },
            )
        }
    }
    RowCard(stringResource(R.string.dns_pages_title), hint, rows)
}

@Composable
private fun RecentRow(e: DnsPage, p: DnsPages, enabled: Boolean, actions: DnsPageActions) {
    val list = dnsListName(e.list)
    PageRow(e.domain, listOfNotNull(dnsAgo(e.agoSeconds), list).joinToString(" · ")) {
        when {
            !e.danger && DnsLogic.isOpen(e.domain, p.running) -> GcChip(stringResource(R.string.dns_pages_state_allowed), tone = GcTone.Ok, small = true)
            e.asked == "open" -> GcChip(stringResource(R.string.dns_pages_state_open), tone = GcTone.Warn, small = true)
            e.danger -> SmallButton(stringResource(if (e.can == DnsPage.DANGER) R.string.dns_pages_anyway else R.string.dns_pages_why), enabled) { actions.open(e) }
            e.can == DnsPage.ALLOW -> SmallButton(stringResource(R.string.dns_pages_allow), enabled) { actions.open(e) }
            e.can == DnsPage.ASK -> SmallButton(stringResource(R.string.dns_pages_ask), enabled) { actions.open(e) }
        }
    }
}

@Composable
private fun RunningCard(title: String, hint: String, grants: List<DnsPageGrant>, own: Boolean, snapshot: DnsSnapshot, enabled: Boolean, actions: DnsPageActions) =
    RowCard(title, hint, grants.map { g -> { GrantRow(g, own, snapshot, enabled, actions) } })

@Composable
private fun GrantRow(g: DnsPageGrant, own: Boolean, snapshot: DnsSnapshot, enabled: Boolean, actions: DnsPageActions) {
    val end = DnsLogic.endsAtMs(snapshot, g.until)
    val time = end?.let { DnsLogic.timeOfDay(it) } ?: "–"
    val line = if (own) stringResource(R.string.dns_pages_row_own, time) else stringResource(R.string.dns_pages_row, g.device, time)
    val by = if (g.byMe) null else g.byName?.let { stringResource(R.string.dns_pages_by, it) }
    PageRow(g.domain, listOfNotNull(line, by, stringResource(R.string.dns_pages_dangerous).takeIf { g.danger }).joinToString(" · "), left = end?.let { dnsLeft(it) }) {
        SmallButton(stringResource(R.string.dns_pages_end), enabled) { actions.end(g) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(choices: List<DnsPageChoice>, snapshot: DnsSnapshot, chosen: String?, enabled: Boolean, onChoose: (String) -> Unit) {
    GcSectionLabel(stringResource(R.string.dns_pages_how_long))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { c -> GcFilterChip(dnsForText(c, snapshot), c.wants == chosen, { onChoose(c.wants) }, enabled = enabled) }
    }
}

/** A child's question. What was picked stays while the card is drawn again. */
@Composable
private fun InboxCard(a: DnsPageAsk, choices: List<DnsPageChoice>, snapshot: DnsSnapshot, enabled: Boolean, actions: DnsPageActions) {
    var picked by rememberSaveable(a.id) { mutableStateOf<String?>(null) }
    val chosen = choices.firstOrNull { it.wants == picked } ?: choices.firstOrNull { it.wants == DnsLogic.firstChoice(choices) }
    val at = DnsLogic.endsAtMs(snapshot, a.at)?.let { DnsLogic.timeOfDay(it) } ?: "–"
    GcCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column {
            Title(stringResource(R.string.dns_pages_inbox, a.name))
            Desc(stringResource(R.string.dns_pages_inbox_row, at, a.device ?: "–"))
        }
        Panel(null, a.domain, dnsListName(a.list)?.let { stringResource(R.string.dns_pages_blocked_by, it) }, mono = true)
        when {
            a.danger -> GcBanner(tone = GcTone.Error, icon = GcIcons.ShieldX) { Text(stringResource(R.string.dns_pages_inbox_danger), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f)) }
            a.can == DnsPage.WAIT -> Desc(stringResource(R.string.dns_pages_wait))
            a.can != DnsPage.ALLOW -> Desc(stringResource(R.string.dns_pages_always_blocked))
            else -> Choices(choices, snapshot, chosen?.wants, enabled) { picked = it }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val allow = a.can == DnsPage.ALLOW && !a.danger && chosen != null
            GcOutlineButton(stringResource(R.string.dns_pages_deny), { actions.answer(a.id, false, null) }, enabled = enabled, fillWidth = !allow, modifier = if (allow) Modifier else Modifier.weight(1f))
            if (allow && chosen != null) GcPrimaryButton(dnsGoText(chosen, snapshot), { actions.answer(a.id, true, chosen.wants) }, enabled = enabled, modifier = Modifier.weight(1f))
        }
        // (what goes on for it matters only where it can be allowed)
        Desc(stringResource(if (a.can == DnsPage.ALLOW && !a.danger) R.string.dns_pages_inbox_hint else R.string.dns_pages_inbox_only, a.name))
    }
}

@Composable
private fun AsksCard(asks: List<DnsPageAsk>) = RowCard(stringResource(R.string.dns_pages_asks), stringResource(R.string.dns_pages_asks_hint), asks.reversed().map { a ->
    {
        PageRow(a.domain, stringResource(R.string.dns_pages_asked, DnsLogic.timeOfDay(a.at) ?: "–")) {
            val (text, tone) = when (a.state) {
                "open" -> R.string.dns_pages_state_open to GcTone.Warn
                "allowed" -> R.string.dns_pages_state_allowed to GcTone.Ok
                "denied" -> R.string.dns_pages_state_denied to GcTone.Error
                else -> R.string.dns_pages_state_expired to GcTone.Neutral
            }
            GcChip(stringResource(text), tone = tone, small = true)
        }
    }
})

@Composable
private fun ChildrenCard(p: DnsPages, snapshot: DnsSnapshot, enabled: Boolean, actions: DnsPageActions) {
    val rows = p.children.flatMap { k ->
        k.running.map<DnsPageGrant, @Composable () -> Unit> { g -> { GrantRow(g, false, snapshot, enabled, actions) } } +
            k.devices.map<com.gatecontrol.android.dnsprotect.DnsPageDevice, @Composable () -> Unit> { d ->
                { GcListRow(title = k.name, description = d.name, onClick = { if (enabled) actions.enter(d.peerId, "${k.name} · ${d.name}") }, trailing = { GcChevron() }) }
            }
    }
    RowCard(stringResource(R.string.dns_pages_children), stringResource(R.string.dns_pages_children_hint), rows)
}

/** At home without the VPN, and this phone cannot open pages there (yet). Never whether or whose it is. [nothing]: nothing may be done, assigned or not. */
@Composable
private fun HomeCard(home: DnsHome, nothing: Boolean, problem: String?, enabled: Boolean, actions: DnsPageActions) {
    val waits = home.state == DnsHome.UNASSIGNED || home.state == DnsHome.REQUESTED
    GcCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Title(stringResource(R.string.dns_pages_title))
        when {
            home.state == DnsHome.UNASSIGNED -> {
                Desc(stringResource(if (home.child) R.string.dns_home_need_child else R.string.dns_home_need))
                Panel(GcIcons.Smartphone, stringResource(R.string.dns_home_this), stringResource(R.string.dns_home_not_yours))
                GcPrimaryButton(stringResource(R.string.dns_home_request), { actions.request(false) }, enabled = enabled)
            }
            home.state == DnsHome.REQUESTED -> {
                Panel(GcIcons.Clock, stringResource(R.string.dns_home_sent_title), if (nothing) null else stringResource(if (home.child) R.string.dns_home_sent_child else R.string.dns_home_sent))
                GcOutlineButton(stringResource(R.string.dns_home_withdraw), { actions.request(true) }, enabled = enabled)
            }
            home.state == DnsHome.PROVE && problem == null -> Desc(stringResource(R.string.dns_home_checking))
            else -> {
                val (icon, title, text) = when {
                    home.state == DnsHome.BEHIND_ROUTER || problem == HomeProofSender.BEHIND_ROUTER -> Triple(GcIcons.Wifi, R.string.dns_home_router_title, R.string.dns_home_router)
                    home.state == DnsHome.GATEWAY_OLD -> Triple(GcIcons.House, R.string.dns_home_old_title, R.string.dns_home_old)
                    home.state == DnsHome.FILTER_OFF -> Triple(GcIcons.Shield, R.string.dns_home_off_title, R.string.dns_home_off)
                    else -> Triple(GcIcons.Smartphone, R.string.dns_home_unsure_title, R.string.dns_home_unsure)
                }
                Desc(stringResource(R.string.dns_home_not_now))
                Panel(icon, stringResource(title), stringResource(text))
                if (home.state == DnsHome.PROVE) GcOutlineButton(stringResource(R.string.dns_home_retry), actions.prove, enabled = enabled)
                GcPrimaryButton(stringResource(R.string.dns_home_vpn_on), actions.vpn)
            }
        }
    }
    if (waits && !nothing) GcCard {
        Title(stringResource(R.string.dns_home_hurry_title))
        Desc(stringResource(R.string.dns_home_hurry))
        GcOutlineButton(stringResource(R.string.dns_home_vpn_on), actions.vpn)
    }
}

// ── sheets ──

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DnsPageSheets(ui: DnsUiState, viewModel: DnsProtectViewModel) {
    val snapshot = ui.snapshot ?: return
    if (ui.page == null && ui.entry == null) return
    ModalBottomSheet(onDismissRequest = viewModel::closePage, containerColor = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        ui.page?.let { DnsPageSheet(it, snapshot, ui.working, ui.said, viewModel::closePage, viewModel::askPage, viewModel::allowPage) }
            ?: ui.entry?.let { DnsEntrySheet(it, ui.working, ui.said, viewModel::closePage, viewModel::checkPage) }
    }
}

@Composable
private fun Sheet(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { content() }
}

@Composable
private fun SheetTitle(text: String) = Text(text, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

/** One address: how long, the question to the parents, or why not. */
@Composable
internal fun DnsPageSheet(o: DnsPageOpen, snapshot: DnsSnapshot, working: Boolean, said: DnsSaid?, onClose: () -> Unit, onAsk: () -> Unit, onAllow: (String?, Boolean) -> Unit) {
    val choices = snapshot.status.pages?.choices.orEmpty()
    val can = o.page.can
    Sheet {
        if (can == DnsPage.DANGER || can == DnsPage.NO) {
            var known by rememberSaveable(o.page.domain) { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                GcIconSquare(size = 48.dp, background = GateControlTheme.extraColors.errorBg) { Icon(GcIcons.ShieldX, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(24.dp)) }
                SheetTitle(stringResource(R.string.dns_pages_danger_title))
            }
            Panel(null, o.page.domain, o.label, mono = true)
            Text(stringResource(R.string.dns_pages_danger_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Desc(stringResource(if (can == DnsPage.DANGER) R.string.dns_pages_danger_admin else R.string.dns_pages_danger_no))
            if (can == DnsPage.DANGER) {
                Row(Modifier.fillMaxWidth().clickable(enabled = !working) { known = !known }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Checkbox(known, onCheckedChange = null)
                    Text(stringResource(R.string.dns_pages_danger_known), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                }
                said?.let { Said(it) }
                GcPrimaryButton(stringResource(R.string.dns_pages_danger_keep), onClose, enabled = !working)
                GcOutlineButton(stringResource(R.string.dns_pages_danger_go), { onAllow(null, true) }, enabled = known && !working, loading = working)
            } else GcPrimaryButton(stringResource(R.string.dns_pages_understood), onClose)
            return@Sheet
        }
        val ask = can == DnsPage.ASK
        var picked by rememberSaveable(o.page.domain) { mutableStateOf<String?>(null) }
        val chosen = choices.firstOrNull { it.wants == picked } ?: choices.firstOrNull { it.wants == DnsLogic.firstChoice(choices) }
        SheetTitle(stringResource(if (ask) R.string.dns_pages_ask_title else R.string.dns_pages_allow_title))
        Panel(null, o.page.domain, stringResource(R.string.dns_pages_below), mono = true)
        o.label?.let { Text(stringResource(R.string.dns_pages_for_device, it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface) }
        if (o.note) Desc(stringResource(R.string.dns_pages_not_blocked))
        if (!ask) Choices(choices, snapshot, chosen?.wants, !working) { picked = it }
        Desc(stringResource(if (ask) R.string.dns_pages_hint_ask else R.string.dns_pages_only_device))
        said?.let { Said(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GcOutlineButton(stringResource(R.string.dns_pages_cancel), onClose, enabled = !working, fillWidth = false)
            if (ask) GcPrimaryButton(stringResource(R.string.dns_pages_ask_send), onAsk, enabled = !working, loading = working, modifier = Modifier.weight(1f))
            else if (chosen != null) GcPrimaryButton(dnsGoText(chosen, snapshot), { onAllow(chosen.wants, false) }, enabled = !working, loading = working, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
internal fun DnsEntrySheet(e: DnsPageEntry, working: Boolean, said: DnsSaid?, onClose: () -> Unit, onCheck: (String) -> Unit) {
    var typed by rememberSaveable { mutableStateOf("") }
    Sheet {
        SheetTitle(stringResource(R.string.dns_pages_enter_title))
        e.label?.let { Text(stringResource(R.string.dns_pages_for_device, it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface) }
        GcTextField(
            typed, { typed = it.take(2000) }, stringResource(R.string.dns_pages_enter_label), mono = true, enabled = !working, hint = stringResource(R.string.dns_pages_enter_hint),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(autoCorrectEnabled = false, keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri, imeAction = androidx.compose.ui.text.input.ImeAction.Go),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { onCheck(typed) }),
        )
        said?.let { Said(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GcOutlineButton(stringResource(R.string.dns_pages_cancel), onClose, enabled = !working, fillWidth = false)
            GcPrimaryButton(stringResource(R.string.dns_pages_check), { onCheck(typed) }, enabled = DnsLogic.hostOf(typed) != null && !working, loading = working, modifier = Modifier.weight(1f))
        }
    }
}

// ── words ──

@Composable
private fun dnsListName(id: String?): String? = when (id) {
    "ads" -> R.string.dns_pages_lists_ads
    "malware" -> R.string.dns_pages_lists_malware
    "adult" -> R.string.dns_pages_lists_adult
    "gambling" -> R.string.dns_pages_lists_gambling
    "ads_stevenblack" -> R.string.dns_pages_lists_ads_stevenblack
    else -> null
}?.let { stringResource(it) }

@Composable
private fun dnsAgo(seconds: Long): String = when (val n = (seconds / 60).toInt()) {
    0 -> stringResource(R.string.dns_pages_now)
    1 -> stringResource(R.string.dns_pages_ago_one)
    else -> stringResource(R.string.dns_pages_ago, n)
}

@Composable
private fun dnsLeft(endMs: Long): String {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(endMs) { while (now < endMs) { delay(5_000); now = System.currentTimeMillis() } }
    val n = DnsLogic.minutesLeft(endMs, now)
    return when {
        n == 1 -> stringResource(R.string.dns_pages_left_one)
        n < 100 -> stringResource(R.string.dns_pages_left, n)
        else -> stringResource(R.string.dns_pages_left_h, n / 60, n % 60)
    }
}

/** „bis morgen 7 Uhr“ is today's after midnight. */
private fun today(c: DnsPageChoice, snapshot: DnsSnapshot): Boolean {
    val zone = ZoneId.systemDefault()
    fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    return DnsLogic.endsAtMs(snapshot, c.until)?.let { day(it) == day(snapshot.receivedAtMs) } == true
}

@Composable
private fun dnsForText(c: DnsPageChoice, snapshot: DnsSnapshot): String = stringResource(
    when (c.wants) {
        "15" -> R.string.dns_pages_for_15
        "60" -> R.string.dns_pages_for_60
        else -> if (today(c, snapshot)) R.string.dns_pages_for_today else R.string.dns_pages_for_morning
    },
)

@Composable
private fun dnsGoText(c: DnsPageChoice, snapshot: DnsSnapshot): String = stringResource(
    when (c.wants) {
        "15" -> R.string.dns_pages_go_15
        "60" -> R.string.dns_pages_go_60
        else -> if (today(c, snapshot)) R.string.dns_pages_go_today else R.string.dns_pages_go_morning
    },
)
