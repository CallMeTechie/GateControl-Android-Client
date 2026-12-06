package com.gatecontrol.android.ui.vault

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcFilterChip
import com.gatecontrol.android.ui.components.GcIconButton
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcSubpageBar
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultTags
import com.gatecontrol.android.vault.VaultView

// Tags of Vault entries (plugin gatecontrol-vault 1.7.0, mockup „Tags im Vault“): small chips under a list row, the
// chip row over the list, the field of the editor, the section of the detail and the page „Tags verwalten“.

/** One tag as a small chip (`.vp-rtag`): the accent's soft tone; [more] is the outlined „+n“. */
@Composable
fun VaultTagChip(text: String, modifier: Modifier = Modifier, more: Boolean = false, big: Boolean = false) {
    val x = GateControlTheme.extraColors
    val shape = RoundedCornerShape(if (big) 10.dp else 7.dp)
    Box(
        modifier.height(if (big) 32.dp else 20.dp).widthIn(max = 180.dp).clip(shape)
            .then(if (more) Modifier.border(1.dp, x.border2, shape) else Modifier.background(x.accentBg))
            .padding(horizontal = if (big) 12.dp else 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (more) x.muted else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = if (big) 13.sp else 11.5.sp, fontWeight = FontWeight.SemiBold),
        )
    }
}

/** Up to two tags of a list row and „+n“ — the tag the list is filtered by left out (it is clear anyway). */
@Composable
fun VaultRowTags(tags: List<String>, hideKey: String?, modifier: Modifier = Modifier) {
    val list = if (hideKey == null) tags else tags.filter { VaultTags.key(VaultTags.clean(it)) != hideKey }
    if (list.isEmpty()) return
    Row(modifier.semantics(mergeDescendants = true) { contentDescription = list.joinToString(", ") }, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        list.take(2).forEach { VaultTagChip(it, Modifier.weight(1f, fill = false)) }
        if (list.size > 2) VaultTagChip("+${list.size - 2}", more = true)
    }
}

/** The key of the tag a filter chose (null: none, or „Ohne Tag“). */
fun VaultTags.Filter.chosenKey(): String? = tag?.let { VaultTags.clean(it) }?.takeIf { it.isNotEmpty() }?.let(VaultTags::key)

/**
 * The chip row over the list (a second row under the vault chips, scrolling sideways): the tags of what the vault,
 * „Läuft bald ab“ and the search leave ([base]) with their counts — 0 hidden except the chosen one; more than 8 → the 8
 * most used and „Alle Tags …“ — then „Ohne Tag“ and „Verwalten“. One tag at a time, again: off. No row while no entry
 * has a tag ([anyTags]).
 */
@Composable
fun VaultTagBar(base: List<Entry>, anyTags: Boolean, filter: VaultTags.Filter, onFilter: (VaultTags.Filter) -> Unit, onManage: (() -> Unit)?) {
    val x = GateControlTheme.extraColors
    val selKey = filter.chosenKey()
    if (!anyTags && !filter.active) return
    val index = remember(base) { VaultTags.index(base.map { it.vaultId to it.data.shownTags }) }
    var shown = if (index.size > 8) VaultTags.top(index, 8) else index
    if (selKey != null && shown.none { it.key == selKey }) {
        val sel = index.firstOrNull { it.key == selKey } ?: VaultTags.Count(VaultTags.clean(filter.tag), selKey, 0, emptyMap())
        shown = (shown + sel).sortedWith { a, b -> VaultTags.ORDER.compare(a.tag, b.tag) }
    }
    var all by remember { mutableStateOf(false) }
    val none = base.count { it.data.shownTags.isEmpty() }
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(GcIcons.Tag, stringResource(R.string.vault_tags_filter_label), tint = x.muted, modifier = Modifier.size(16.dp))
        shown.forEach { c ->
            val on = c.key == selKey
            GcFilterChip("${c.tag} ${c.count}", on, onClick = { onFilter(if (on) VaultTags.Filter() else VaultTags.Filter(tag = c.tag)) })
        }
        if (index.size > 8) GcFilterChip(stringResource(R.string.vault_tags_all), false, onClick = { all = true })
        if (none > 0 || filter.untagged) {
            GcFilterChip("${stringResource(R.string.vault_tags_none)} $none", filter.untagged, onClick = { onFilter(VaultTags.Filter(untagged = !filter.untagged)) })
        }
        if (onManage != null) {
            Text(
                stringResource(R.string.vault_tags_manage_short), color = x.accentText, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onManage).padding(horizontal = 8.dp, vertical = 8.dp),
            )
        }
    }
    if (all) VaultAllTagsSheet(index, selKey, onDismiss = { all = false }, onPick = { t -> all = false; onFilter(t) })
}

/** „Alle Tags …“: every tag of the current choice with a search field; a tap filters. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VaultAllTagsSheet(index: List<VaultTags.Count>, selKey: String?, onDismiss: () -> Unit, onPick: (VaultTags.Filter) -> Unit) {
    val x = GateControlTheme.extraColors
    var q by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.vault_tags_all_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp))
            GcTextField(q, { q = it }, stringResource(R.string.vault_tags_search))
            val k = VaultTags.key(q.trim())
            val hits = index.filter { k.isEmpty() || it.key.contains(k) }
            if (hits.isEmpty()) Text(stringResource(R.string.vault_no_results), color = x.muted)
            FlowRow(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                hits.forEach { c ->
                    val on = c.key == selKey
                    GcFilterChip("${c.tag} ${c.count}", on, onClick = { onPick(if (on) VaultTags.Filter() else VaultTags.Filter(tag = c.tag)) })
                }
            }
        }
    }
}

/**
 * „Tresor Haushalt · Tag Netzwerk · 2 von 6 Einträgen · Filter zurücksetzen“ while a tag (or „Ohne Tag“) is chosen.
 * [scope]: the vault (or the special list) the list shows, null for all; [vault]: it is a vault.
 */
@Composable
fun VaultFilterLine(filter: VaultTags.Filter, scope: String?, vault: Boolean, shown: Int, of: Int, onReset: () -> Unit) {
    if (!filter.active) return
    val x = GateControlTheme.extraColors
    val strong = SpanStyle(color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
    val where = scope ?: stringResource(R.string.vault_tags_line_all)
    val tagName = VaultTags.clean(filter.tag)
    val vaultPart = if (vault && scope != null) stringResource(R.string.vault_tags_line_vault, "\u0000") else "\u0000"
    val tagPart = if (filter.untagged) "\u0000" else stringResource(R.string.vault_tags_line_tag, "\u0000")
    val text = buildAnnotatedString {
        fun part(template: String, value: String) {
            val i = template.indexOf('\u0000')
            append(template.substring(0, i))
            withStyle(strong) { append(value) }
            append(template.substring(i + 1))
        }
        part(vaultPart, where)
        append(" · ")
        part(tagPart, if (filter.untagged) stringResource(R.string.vault_tags_none) else tagName)
        append(" · ")
        append(pluralStringResource(R.plurals.vault_tags_line_count, of, shown, of))
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(GcIcons.Tag, null, tint = x.muted, modifier = Modifier.size(14.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = x.muted, modifier = Modifier.weight(1f))
        Text(
            stringResource(R.string.vault_tags_reset), color = x.accentText, style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onReset).padding(horizontal = 6.dp, vertical = 8.dp),
        )
    }
}

/** The list's empty text while a tag filter is on: „Keine Einträge mit Tag „Bank“ in „Haushalt“.“ */
@Composable
fun vaultTagEmptyText(filter: VaultTags.Filter, scope: String?): String = when {
    filter.untagged && scope != null -> stringResource(R.string.vault_tags_empty_none_in, scope)
    filter.untagged -> stringResource(R.string.vault_tags_empty_none)
    scope != null -> stringResource(R.string.vault_tags_empty_tag_in, VaultTags.clean(filter.tag), scope)
    else -> stringResource(R.string.vault_tags_empty_tag, VaultTags.clean(filter.tag))
}

/** The section „Tags“ of the detail's field card; a chip filters the list ([onTag], null: not tappable). */
@Composable
fun VaultTagsFieldRow(tags: List<String>, onTag: ((String) -> Unit)?) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.vault_tags_field), style = MaterialTheme.typography.labelMedium, color = GateControlTheme.extraColors.faint)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            tags.forEach { t ->
                val label = stringResource(R.string.vault_tags_filter_by, t)
                VaultTagChip(
                    t, big = true,
                    modifier = if (onTag != null) Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClickLabel = label) { onTag(t) } else Modifier,
                )
            }
        }
    }
}

/**
 * The field „Tags“ of the editor: chips with ×, the text takes a tag on Enter or a comma (an existing spelling wins),
 * suggestions below — the target vault's tags first, then the other vaults' with their names, then „Neuer Tag „…““; an
 * empty field shows the target vault's six most used. Tags of a later version's shape are shown, not edited.
 */
@Composable
fun VaultTagEditor(data: EntryData, onChange: (List<String>) -> Unit, index: List<VaultTags.Count>, vaultId: String?, vaults: List<VaultView>) {
    val x = GateControlTheme.extraColors
    if (!data.tagsEditable) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.vault_tags_field), style = MaterialTheme.typography.titleSmall, color = x.muted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { data.shownTags.forEach { VaultTagChip(it, big = true) } }
            Text(stringResource(R.string.vault_tags_foreign), style = MaterialTheme.typography.bodySmall, color = x.muted)
        }
        return
    }
    var text by rememberSaveable { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    var full by remember { mutableStateOf(false) }
    val tags = data.tags
    fun take(raw: String) {
        val (next, why) = VaultTags.add(tags, VaultTags.canonical(index, raw))
        full = why == VaultTags.AddRefusal.FULL
        if (why == null) onChange(next)
    }
    Column(Modifier.onFocusChanged { focused = it.hasFocus }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GcTextField(
            value = text,
            onValueChange = { v ->
                // a comma ends a tag (it is never part of one)
                if (v.contains(',')) {
                    val parts = v.split(',')
                    var list = tags
                    parts.dropLast(1).forEach { p -> VaultTags.add(list, VaultTags.canonical(index, p)).let { (n, why) -> list = n; if (why == VaultTags.AddRefusal.FULL) full = true } }
                    if (list != tags) onChange(list)
                    text = parts.last().trimStart()
                } else {
                    text = v
                }
            },
            label = stringResource(R.string.vault_tags_field),
            placeholder = stringResource(if (tags.isEmpty()) R.string.vault_tags_empty_hint else R.string.vault_tags_add),
            error = if (full) stringResource(R.string.vault_tags_full_hint) else null,
            hint = stringResource(R.string.vault_tags_hint),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (text.isNotBlank()) { take(text); text = "" } }),
        )
        if (tags.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                tags.forEach { t ->
                    Row(
                        Modifier.height(32.dp).clip(RoundedCornerShape(10.dp)).background(x.accentBg).padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(t, style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
                        GcIconButton(GcIcons.Close, stringResource(R.string.vault_tags_remove_one, t), onClick = { full = false; onChange(tags - t) }, size = 32.dp, iconSize = 14.dp)
                    }
                }
            }
        }
        if (focused || text.isNotBlank()) {
            val s = remember(index, text, tags, vaultId) { VaultTags.suggestions(index, text, vaultId, tags) }
            if (s.items.isNotEmpty() || s.create != null) {
                VaultRowsCard {
                    val here = s.items.filter { it.here }
                    val other = s.items.filter { !it.here }
                    var first = true
                    @Composable
                    fun head(title: String) {
                        if (!first) GcRowDivider()
                        first = false
                        Text(title, style = MaterialTheme.typography.labelMedium, color = x.faint, modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 2.dp))
                    }
                    @Composable
                    fun row(label: String, sub: String?, count: Int?, onClick: () -> Unit) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(GcIcons.Tag, null, tint = x.muted, modifier = Modifier.size(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (count != null) Text("$count", style = MaterialTheme.typography.labelMedium, color = x.muted)
                        }
                    }
                    if (here.isNotEmpty()) {
                        head(stringResource(R.string.vault_tags_sugg_here, vaultName(vaults.firstOrNull { it.id == vaultId })))
                        here.forEach { sg -> row(sg.tag, null, sg.count) { take(sg.tag); text = "" } }
                    }
                    if (other.isNotEmpty()) {
                        head(stringResource(R.string.vault_tags_sugg_other))
                        other.forEach { sg ->
                            val where = sg.vaults.keys.mapNotNull { id -> vaults.firstOrNull { v -> v.id == id }?.name }.joinToString(" · ")
                            row(sg.tag, where.ifEmpty { null }, sg.count) { take(sg.tag); text = "" }
                        }
                    }
                    s.create?.let { c ->
                        if (!first) GcRowDivider()
                        first = false
                        row(stringResource(R.string.vault_tags_new_tag, c), null, null) { take(c); text = "" }
                    }
                }
            }
        }
    }
}

// ─── „Tags verwalten“ ─────────────────────────────────────────────────

/** „Persönlich 3 · Eltern 1 (nur lesen)“: where a tag is, the vaults in the list's order. */
@Composable
private fun tagWhere(vaults: Map<String, Int>, views: List<VaultView>): String {
    val ro = stringResource(R.string.vault_tags_read_only_suffix)
    return views.filter { it.id in vaults }.joinToString(" · ") { v -> "${v.name} ${vaults[v.id]}" + if (!v.vault.canWrite) " $ro" else "" }
}

/**
 * „Tags verwalten“ (menu ⋮): every tag with its count and vaults, counted over the entries outside the trash; rename
 * (onto an existing name: merged) and remove change the entries of every vault one may write — or of one of them — the
 * trash included. Read-only vaults are left out and named. „Anzeigen“ filters the list by the tag.
 */
@Composable
fun VaultTagsScreen(onBack: () -> Unit, onForgot: () -> Unit, onImport: () -> Unit, onShowList: () -> Unit, viewModel: VaultViewModel = hiltViewModel()) {
    val x = GateControlTheme.extraColors
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val vaults by viewModel.vaults.collectAsStateWithLifecycle()
    var q by rememberSaveable { mutableStateOf("") }
    var dialog by remember { mutableStateOf<Pair<VaultTags.Count, Boolean>?>(null) }
    var toast by remember { mutableStateOf<String?>(null) }
    VaultLockGate(viewModel, onForgot) {
        val live = entries.filter { !it.trashed }
        val index = remember(live) { VaultTags.index(live.map { it.vaultId to it.data.shownTags }) }
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                GcSubpageBar(stringResource(R.string.vault_tags_manage), onBack = onBack, backDescription = stringResource(R.string.vault_back))
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (index.isEmpty()) {
                        Spacer(Modifier.height(24.dp))
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            VaultHeroIcon(GcIcons.Tag)
                            Text(stringResource(R.string.vault_tags_manage_empty_title), style = MaterialTheme.typography.titleLarge)
                            Text(stringResource(R.string.vault_tags_manage_empty_text), style = MaterialTheme.typography.bodyMedium, color = x.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            GcOutlineButton(stringResource(R.string.vault_tags_import), onClick = onImport, fillWidth = false)
                        }
                        return@Column
                    }
                    val tagged = live.count { it.data.shownTags.isNotEmpty() }
                    Text(
                        pluralStringResource(R.plurals.vault_tags_manage_count, index.size, index.size, pluralStringResource(R.plurals.vault_tags_in_entries, tagged, tagged)) +
                            " " + stringResource(R.string.vault_tags_manage_text),
                        style = MaterialTheme.typography.bodySmall, color = x.muted, modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    GcTextField(q, { q = it }, stringResource(R.string.vault_tags_search))
                    val k = VaultTags.key(q.trim())
                    val list = index.filter { k.isEmpty() || it.key.contains(k) }
                    VaultRowsCard {
                        if (list.isEmpty()) Text(stringResource(R.string.vault_no_results), color = x.muted, modifier = Modifier.padding(16.dp))
                        list.forEachIndexed { i, c ->
                            if (i > 0) GcRowDivider()
                            val canChange = c.vaults.keys.any { id -> vaults.firstOrNull { it.id == id }?.vault?.canWrite == true }
                            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    VaultTagChip(c.tag, big = true)
                                    Text(
                                        pluralStringResource(R.plurals.vault_tags_n_entries, c.count, c.count) + " · " + tagWhere(c.vaults, vaults),
                                        style = MaterialTheme.typography.bodySmall, color = x.muted,
                                    )
                                    Text(
                                        stringResource(R.string.vault_tags_show), color = x.accentText, style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) {
                                            viewModel.setTagFilter(VaultTags.Filter(tag = c.tag))
                                            onShowList()
                                        }.padding(vertical = 6.dp),
                                    )
                                }
                                if (canChange) {
                                    GcIconButton(GcIcons.Edit, stringResource(R.string.vault_tags_rename), onClick = { dialog = c to true }, size = 44.dp, iconSize = 20.dp)
                                    GcIconButton(GcIcons.Trash, stringResource(R.string.vault_tags_remove), onClick = { dialog = c to false }, size = 44.dp, iconSize = 20.dp)
                                }
                            }
                        }
                    }
                    val untagged = live.size - tagged
                    if (untagged > 0) {
                        GcBanner(tone = GcTone.Info, icon = GcIcons.Tag) {
                            Text(pluralStringResource(R.plurals.vault_tags_untagged_n, untagged, untagged), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                            Text(
                                stringResource(R.string.vault_tags_show_untagged), color = x.accentText, style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.clickable(role = Role.Button) { viewModel.setTagFilter(VaultTags.Filter(untagged = true)); onShowList() }.padding(horizontal = 6.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
            VaultToast(toast, onGone = { toast = null }, modifier = Modifier.align(Alignment.BottomCenter))
        }
        dialog?.let { (c, rename) ->
            VaultRetagDialog(c, rename, entries, vaults, viewModel, onDismiss = { dialog = null }, onDone = { msg -> dialog = null; toast = msg })
        }
    }
}

/**
 * Rename or remove one tag: the new name (rename), where (every vault one may write, or one of them), what changes —
 * per vault, shared vaults with their people —, what stays (read-only vaults, a later version's entries) and that each
 * change is a new version in the history.
 */
@Composable
private fun VaultRetagDialog(
    c: VaultTags.Count,
    rename: Boolean,
    entries: List<Entry>,
    vaults: List<VaultView>,
    viewModel: VaultViewModel,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    val x = GateControlTheme.extraColors
    val resources = androidx.compose.ui.platform.LocalResources.current
    val writable = vaults.filter { it.vault.canWrite }.map { it.id }.toSet()
    val holders = vaults.filter { it.id in writable && it.id in c.vaults }
    var name by rememberSaveable { mutableStateOf(c.tag) }
    var scope by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val same = rename && VaultTags.clean(name) == c.tag
    val plan = remember(entries, name, scope, rename) {
        if (same) VaultTags.plan(entries, c.tag, null, writable, scope) else VaultTags.plan(entries, c.tag, if (rename) name else null, writable, scope)
    }
    val n = plan?.changes?.size ?: 0
    fun nameOf(id: String) = vaultName(vaults.firstOrNull { it.id == id })
    fun sharedWith(id: String) = vaults.firstOrNull { it.id == id }?.vault?.takeIf { !it.personal }?.let { (it.members.size - 1).coerceAtLeast(0) } ?: 0
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(if (rename) R.string.vault_tags_rename_title else R.string.vault_tags_remove_title, c.tag)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (rename) GcTextField(name, { name = it }, stringResource(R.string.vault_tags_new_name))
                if (holders.size > 1) {
                    Text(stringResource(R.string.vault_tags_where), style = MaterialTheme.typography.titleSmall, color = x.muted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GcFilterChip(stringResource(R.string.vault_tags_scope_all), scope == null, onClick = { scope = null })
                        holders.forEach { v -> GcFilterChip(stringResource(R.string.vault_tags_scope_one, v.name), scope == v.id, onClick = { scope = v.id }) }
                    }
                }
                if (plan != null) {
                    val byVault = plan.changes.groupingBy { it.first.vaultId }.eachCount()
                    val main = when {
                        n == 0 -> stringResource(R.string.vault_tags_nothing)
                        byVault.size == 1 -> {
                            val id = byVault.keys.single()
                            val shared = sharedWith(id)
                            pluralStringResource(if (rename) R.plurals.vault_tags_change_in else R.plurals.vault_tags_drop_in, n, n, nameOf(id)) +
                                (if (shared > 0) " – " + pluralStringResource(R.plurals.vault_tags_shared_with, shared, shared) else "") + "."
                        }
                        else -> pluralStringResource(if (rename) R.plurals.vault_tags_change_n else R.plurals.vault_tags_drop_n, n, n) + ": " +
                            byVault.entries.joinToString(" · ") { (id, k) ->
                                val shared = sharedWith(id)
                                "„${nameOf(id)}“ $k" + if (shared > 0) " (" + resources.getQuantityString(R.plurals.vault_tags_shared_with, shared, shared) + ")" else ""
                            } + "."
                    }
                    val more = buildList {
                        if (!rename && n > 0) add(stringResource(R.string.vault_tags_drop_keep))
                        plan.kept.forEach { (id, k) -> add(resources.getQuantityString(R.plurals.vault_tags_kept_ro, k, k, nameOf(id), c.tag)) }
                        if (plan.locked > 0) add(pluralStringResource(R.plurals.vault_tags_kept_locked, plan.locked, plan.locked, c.tag))
                        if (n > 0) add(stringResource(R.string.vault_tags_history_note))
                    }
                    GcBanner(tone = GcTone.Info, icon = GcIcons.Info) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(main, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            if (more.isNotEmpty()) Text(more.joinToString(" "), style = MaterialTheme.typography.bodySmall, color = x.muted)
                        }
                    }
                    if (rename) {
                        Text(
                            if (plan.merge) stringResource(R.string.vault_tags_merge_now, VaultTags.clean(name)) else stringResource(R.string.vault_tags_merge_hint),
                            style = MaterialTheme.typography.bodySmall, color = x.muted,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && n > 0 && !same,
                onClick = {
                    val p = plan ?: return@TextButton
                    busy = true
                    val to = if (rename) VaultTags.clean(name) else null
                    viewModel.retag(p.changes, c.tag, to) { saved ->
                        busy = false
                        // the list's filter follows the tag
                        val f = viewModel.tagFilter.value
                        if (f.chosenKey() == c.key) viewModel.setTagFilter(if (to != null) VaultTags.Filter(tag = to) else VaultTags.Filter())
                        onDone(resources.getQuantityString(if (rename) R.plurals.vault_tags_renamed else R.plurals.vault_tags_removed, saved, saved))
                    }
                },
            ) {
                Text(
                    if (rename) stringResource(R.string.vault_tags_rename) else pluralStringResource(R.plurals.vault_tags_remove_go, n, n),
                    color = if (rename) x.accentText else MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.vault_cancel)) } },
    )
}

/**
 * The import preview's tag options: „Ordner als Tags übernehmen“ (on) with the tags and counts, entries without a tag,
 * the KeePass recycle bin (off), and one more tag for every entry (optional, „Vorschlag“ = „Import <date>“).
 */
@Composable
fun VaultImportTagOptions(
    kinds: List<String>,
    source: List<EntryData>,
    keep: Boolean,
    onKeep: (Boolean) -> Unit,
    recycled: Int,
    withRecycled: Boolean,
    onRecycled: (Boolean) -> Unit,
    extra: String,
    onExtra: (String) -> Unit,
) {
    val x = GateControlTheme.extraColors
    val today = remember { java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy").format(java.time.LocalDate.now()) }
    val suggestion = stringResource(R.string.vault_import_extra_value, today)
    if (recycled > 0) {
        VaultRowsCard {
            com.gatecontrol.android.ui.components.GcSwitchRow(
                label = stringResource(R.string.vault_import_recycled),
                description = pluralStringResource(R.plurals.vault_tags_n_entries, recycled, recycled),
                checked = withRecycled, onCheckedChange = onRecycled, icon = GcIcons.Trash,
            )
        }
    }
    if (kinds.isNotEmpty()) {
        val t = remember(source) { VaultTags.importTags(source) }
        VaultRowsCard {
            com.gatecontrol.android.ui.components.GcSwitchRow(
                label = stringResource(
                    when {
                        kinds.size > 1 -> R.string.vault_import_take_mixed
                        kinds[0] == "folders" -> R.string.vault_import_take_folders
                        kinds[0] == "collections" -> R.string.vault_import_take_collections
                        kinds[0] == "groups" -> R.string.vault_import_take_groups
                        else -> R.string.vault_import_take_tags
                    },
                ),
                description = pluralStringResource(R.plurals.vault_import_tag_count, t.tags.size, t.tags.size) + ", " + pluralStringResource(R.plurals.vault_tags_n_entries, t.tagged, t.tagged),
                checked = keep, onCheckedChange = onKeep, icon = GcIcons.Tag,
            )
            if (keep) {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        t.tags.take(30).forEach { (tag, n) -> VaultTagChip("$tag · $n") }
                        if (t.tags.size > 30) VaultTagChip("+${t.tags.size - 30}", more = true)
                    }
                    if (t.untagged > 0) Text(pluralStringResource(R.plurals.vault_import_untagged_n, t.untagged, t.untagged), style = MaterialTheme.typography.bodySmall, color = x.muted)
                }
            }
        }
    }
    GcTextField(
        extra, onExtra, stringResource(R.string.vault_import_extra),
        placeholder = stringResource(R.string.vault_import_extra_ph, suggestion),
        trailingIcon = {
            Text(
                stringResource(R.string.vault_import_extra_suggest), color = x.accentText, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { onExtra(suggestion) }.padding(horizontal = 10.dp, vertical = 8.dp),
            )
        },
    )
}
