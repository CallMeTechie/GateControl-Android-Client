package com.gatecontrol.android.ui.remotefiles

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.remotefiles.BinItem
import com.gatecontrol.android.remotefiles.Crumb
import com.gatecontrol.android.remotefiles.FEntry
import com.gatecontrol.android.remotefiles.FKind
import com.gatecontrol.android.remotefiles.FilesKit
import com.gatecontrol.android.remotefiles.FilesSession
import com.gatecontrol.android.remotefiles.FilesState
import com.gatecontrol.android.remotefiles.FilesText
import com.gatecontrol.android.remotefiles.FindUi
import com.gatecontrol.android.remotefiles.SortBy
import com.gatecontrol.android.remotefiles.TransferUi
import com.gatecontrol.android.remotefiles.Way
import com.gatecontrol.android.remotefiles.Words
import com.gatecontrol.android.remotefiles.text
import com.gatecontrol.android.ui.components.GcBarAction
import com.gatecontrol.android.ui.components.GcIconButton
import com.gatecontrol.android.ui.components.GcIconSquare
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcSelectCheck
import com.gatecontrol.android.ui.components.GcSelectionActionBar
import com.gatecontrol.android.ui.components.GcSelectionHead
import com.gatecontrol.android.ui.components.GcSelectionSwap
import com.gatecontrol.android.ui.theme.GateControlTheme
import java.util.Locale

@Composable
internal fun words(w: Words): String = LocalResources.current.text(w)

@Composable
internal fun locale(): Locale = LocalConfiguration.current.locales[0]

/** What is open over the list. */
private sealed interface Sheet {
    data object Add : Sheet
    data class More(val list: List<FEntry>) : Sheet
    data object Transfers : Sheet
}

/**
 * The files of one device: the list as in Drive, the bin, the search, the editor and the picture, with the questions
 * over them. Names of the device are shown as text and nothing else. Follows the approved mockups „Android-App“.
 */
@Composable
fun FilesScreen(session: FilesSession, host: FilesHost) {
    val s by session.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    LaunchedEffect(session, resources) {
        for (w in session.core.says) Toast.makeText(context, resources.text(w), Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(s.declined) { if (s.declined) host.leave() }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        when {
            s.text != null -> TextScreen(session, s)
            s.picture != null -> PictureScreen(session, s)
            else -> ListScreen(session, s, host)
        }
    }
    s.asks.firstOrNull()?.let { a -> androidx.compose.runtime.key(a.id) { AskDialog(a) { v -> session.core.answer(a.id, v) } } }
}

@Composable
private fun ListScreen(session: FilesSession, s: FilesState, host: FilesHost) {
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    val shown = remember(s.entries, s.hidden, s.by, s.desc) { session.shown(s) }
    val chosen = s.chosen

    // an upload shows itself once; closed, the line below stays
    val uploads = s.transfers.count { it.kind == TransferUi.Kind.UP && it.active }
    var seen by remember { mutableStateOf(uploads) }
    LaunchedEffect(uploads) {
        if (uploads > seen && sheet == null) sheet = Sheet.Transfers
        seen = uploads
    }

    val back: () -> Unit = {
        when {
            chosen.isNotEmpty() -> session.pickNone()
            s.bin != null -> session.closeBin()
            s.find != null -> {
                session.find.none()
                session.reload()
            }
            s.fault != null && !s.over && s.dir != null && s.fault.dir != s.dir -> session.openFolder(s.dir)
            s.fault != null || !session.up() -> host.leave()
        }
    }
    BackHandler(onBack = back)

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
        if (s.root) RootStrip(s.way.takeIf { s.fault == null && s.bin == null && s.find == null && !s.over }, session::endRoot)
        GcSelectionSwap(
            selecting = chosen.isNotEmpty(),
            bar = { Head(session, s, back, onTransfers = { sheet = Sheet.Transfers }) },
            selection = {
                val bytes = chosen.sumOf { if (it.type == "file") it.size ?: 0 else 0 }
                GcSelectionHead(
                    count = chosen.size, line = if (bytes > 0) FilesKit.size(bytes, locale()) else null, allSelected = chosen.size == shown.size,
                    onClose = session::pickNone, onAll = { session.pickAll(shown.map { it.id }) },
                )
            },
        )
        when {
            s.find != null || s.opening || s.dir == null || s.over -> Unit
            s.bin != null -> Text(stringResource(R.string.files_bin_days), style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.muted, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            else -> Crumbs(s.crumbs, session::openFolder)
        }
        Box(Modifier.fillMaxWidth().height(2.dp)) { if (s.busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp)) }
        s.note?.let { Text(words(it), style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.muted, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                s.opening -> Middle { Text(stringResource(R.string.files_connecting), color = GateControlTheme.extraColors.muted) }
                s.fault != null -> FaultView(session, s, host.leave)
                s.bin != null -> BinList(session, s, s.bin)
                s.find != null -> FindView(session, s, s.find, onMore = { sheet = Sheet.More(listOf(it)) })
                else -> EntryList(session, s, shown, onMore = { sheet = Sheet.More(listOf(it)) })
            }
            val plain = s.fault == null && !s.opening && s.bin == null && s.find == null && chosen.isEmpty()
            if (plain && s.write && s.share == null) {
                Fab(stringResource(R.string.files_add), Modifier.align(Alignment.BottomEnd).then(if (s.transfers.any { it.active }) Modifier else Modifier.navigationBarsPadding()).padding(20.dp)) { sheet = Sheet.Add }
            }
        }
        if (chosen.isNotEmpty()) {
            SelectionBar(session, s, chosen, onMore = { sheet = Sheet.More(chosen) })
        } else {
            if (s.share != null && !s.opening && s.fault == null) ShareBar(s, host)
            if (s.transfers.any { it.active }) TransferBar(s) { sheet = Sheet.Transfers }
        }
    }

    when (val open = sheet) {
        Sheet.Add -> AddSheet(s, session, host) { sheet = null }
        is Sheet.More -> MoreSheet(s, open.list, session, host) { sheet = null }
        Sheet.Transfers -> TransferSheet(s, session, host) { sheet = null }
        null -> Unit
    }
}

// ─── Head ───

@Composable
private fun RootStrip(way: Way?, onEnd: () -> Unit) {
    val x = GateControlTheme.extraColors
    Row(
        Modifier.fillMaxWidth().background(x.warnBg).padding(start = 16.dp, end = 6.dp).heightIn(min = 44.dp).testTag("files_root"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(GcIcons.Shield, contentDescription = null, tint = x.warn, modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(stringResource(R.string.files_root_strip_short), color = x.warn, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
            way?.let {
                val lost = it is Way.Lost
                Text(
                    when (it) {
                        Way.Move -> stringResource(R.string.files_way_move)
                        is Way.Account -> stringResource(R.string.files_way_account, it.name)
                        is Way.Lost -> stringResource(R.string.files_way_lost, it.name)
                    },
                    color = if (lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("files_way"),
                )
            }
        }
        val desc = stringResource(R.string.files_root_end_label)
        TextButton(onClick = onEnd, modifier = Modifier.semantics { contentDescription = desc }) { Text(stringResource(R.string.files_root_end), color = x.warn, fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun Head(session: FilesSession, s: FilesState, onBack: () -> Unit, onTransfers: () -> Unit) {
    val x = GateControlTheme.extraColors
    val on = MaterialTheme.colorScheme.onBackground
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        GcIconButton(GcIcons.Back, stringResource(R.string.files_back), onBack, tint = on)
        val f = s.find
        if (f != null) {
            FindField(f, onSeek = session.find::seek, Modifier.weight(1f))
            if (f.on) TextButton(onClick = session.find::halt) { Text(stringResource(R.string.files_find_stop)) }
            return@Row
        }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            val title = when {
                s.bin != null -> stringResource(R.string.files_bin)
                s.dir == null || s.over -> stringResource(R.string.files_title)
                s.folderName == "/" -> stringResource(R.string.files_server_root)
                else -> FilesKit.shown(s.folderName)
            }
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = on, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() }.testTag("files_title"))
            val sub = when {
                s.root -> stringResource(R.string.files_head_root, s.deviceName)
                s.account != null -> stringResource(R.string.files_head_as, s.deviceName, s.account)
                else -> s.deviceName
            }
            Text(sub, style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (s.dir == null || s.over || s.opening) return@Row
        if (s.bin == null && s.fault == null) GcIconButton(GcIcons.Search, stringResource(R.string.files_find), session.find::open, tint = on)
        var menu by remember { mutableStateOf(false) }
        Box {
            GcIconButton(GcIcons.MoreVertical, stringResource(R.string.files_more), { menu = true }, tint = on, modifier = Modifier.testTag("files_menu"))
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                @Composable
                fun item(icon: ImageVector, text: String, danger: Boolean = false, run: () -> Unit) = DropdownMenuItem(
                    text = { Text(text, color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified) },
                    leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        menu = false
                        run()
                    },
                )
                item(GcIcons.Refresh, stringResource(R.string.files_refresh)) { session.reload() }
                if (s.bin == null && s.fault == null) {
                    item(if (s.hidden) GcIcons.EyeOff else GcIcons.Eye, stringResource(if (s.hidden) R.string.files_hidden_hide else R.string.files_hidden_show), run = session::toggleHidden)
                    HorizontalDivider()
                    listOf(SortBy.NAME to R.string.files_sort_name, SortBy.TIME to R.string.files_sort_mtime, if (s.root) SortBy.OWNER to R.string.files_sort_owner else SortBy.SIZE to R.string.files_sort_size).forEach { (by, label) ->
                        val state = if (s.by == by) stringResource(if (s.desc) R.string.files_sort_down else R.string.files_sort_up) else null
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(stringResource(label), fontWeight = if (state != null) FontWeight.SemiBold else null)
                                    if (state != null) Text(state, style = MaterialTheme.typography.bodySmall, color = x.muted)
                                }
                            },
                            leadingIcon = { if (state != null) Icon(GcIcons.Check, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = {
                                menu = false
                                session.sort(by)
                            },
                        )
                    }
                    HorizontalDivider()
                }
                if (s.sudo && !s.root) item(GcIcons.ShieldCheck, stringResource(R.string.files_root_open), run = session::becomeRoot)
                if (s.bin == null) item(GcIcons.Trash, stringResource(R.string.files_bin), run = session::openBin)
                if (s.bin != null && s.write && s.bin.isNotEmpty() && s.unread == null) item(GcIcons.Trash, stringResource(R.string.files_bin_empty), danger = true, run = session::emptyBin)
                if (s.transfers.isNotEmpty()) item(GcIcons.Download, stringResource(R.string.files_show_transfers), run = onTransfers)
            }
        }
    }
}

@Composable
internal fun Crumbs(crumbs: List<Crumb>, onOpen: (String) -> Unit) {
    val x = GateControlTheme.extraColors
    val scroll = rememberScrollState()
    LaunchedEffect(crumbs, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        crumbs.forEachIndexed { i, c ->
            val last = i == crumbs.size - 1
            if (i > 0) Icon(GcIcons.ChevronRight, contentDescription = null, tint = x.faint, modifier = Modifier.size(14.dp))
            Text(
                if (i == 0 && c.name == "/") stringResource(R.string.files_server_root) else FilesKit.shown(c.name),
                style = MaterialTheme.typography.bodyMedium, color = if (last) MaterialTheme.colorScheme.onSurface else x.accentText, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).then(if (last) Modifier else Modifier.clickable(role = Role.Button) { onOpen(c.dir) }).widthIn(max = 220.dp).padding(horizontal = 8.dp, vertical = 12.dp),
            )
        }
    }
}

// ─── List ───

internal data class Look(val icon: ImageVector, val fg: Color, val bg: Color)

@Composable
internal fun look(k: FKind): Look {
    val x = GateControlTheme.extraColors
    return when (k) {
        FKind.FOLDER -> Look(GcIcons.Folder, x.accentText, x.accentBg)
        FKind.IMAGE -> Look(GcIcons.Photo, x.blue, x.blueBg)
        FKind.ARCHIVE -> Look(GcIcons.Archive, x.warn, x.warnBg)
        FKind.TEXT -> Look(GcIcons.Note, x.muted, x.panel2)
        FKind.LINK -> Look(GcIcons.Link, x.muted, x.panel2)
        FKind.OTHER -> Look(GcIcons.Ban, x.muted, x.panel2)
        FKind.FILE -> Look(GcIcons.File, x.muted, x.panel2)
    }
}

/** The rows of a list look like one card; each row draws its own part of it, so that long lists stay fast. */
@Composable
private fun Modifier.cardRow(i: Int, n: Int): Modifier {
    val r = 20.dp
    val shape = when {
        n == 1 -> RoundedCornerShape(r)
        i == 0 -> RoundedCornerShape(topStart = r, topEnd = r)
        i == n - 1 -> RoundedCornerShape(bottomStart = r, bottomEnd = r)
        else -> RectangleShape
    }
    return padding(horizontal = 16.dp).clip(shape).background(MaterialTheme.colorScheme.surface)
}

@Composable
private fun EntryList(session: FilesSession, s: FilesState, shown: List<FEntry>, onMore: (FEntry) -> Unit) {
    if (shown.isEmpty()) {
        Empty(GcIcons.Folder, stringResource(if (s.entries.isEmpty()) R.string.files_empty else R.string.files_only_hidden))
        return
    }
    val haptic = LocalHapticFeedback.current
    val selecting = s.picked.isNotEmpty()
    // another folder begins at its top
    val list = androidx.compose.runtime.key(s.dir) { rememberLazyListState() }
    LazyColumn(Modifier.fillMaxSize().testTag("files_list"), state = list, contentPadding = PaddingValues(top = 4.dp, bottom = 110.dp)) {
        itemsIndexed(shown, key = { _, e -> e.id }) { i, e ->
            EntryRow(
                e, entryLine(e, s.root), Modifier.cardRow(i, shown.size), selecting, e.id in s.picked, divider = i < shown.size - 1,
                onClick = { if (selecting) session.pick(e.id) else session.use(e) },
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    session.pick(e.id)
                },
                onMore = { onMore(e) },
            )
        }
        item(key = "\u0000end") {
            val loc = locale()
            Text(
                listOfNotNull(
                    if (s.more) stringResource(R.string.files_too_many, FilesKit.count(s.entries.size, loc)) else pluralStringResource(R.plurals.files_entries, shown.size, FilesKit.count(shown.size, loc)),
                    s.free?.let { stringResource(R.string.files_free, FilesKit.size(it, loc)) },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.muted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
        }
    }
}

/** „4,2 KB · 14:02“; as administrator the owner takes the place of the size, a link says where it leads. */
@Composable
internal fun entryLine(e: FEntry, root: Boolean): String {
    val loc = locale()
    if (e.link != null) return "→ " + FilesKit.shown(e.link.target ?: "?")
    return listOf(if (root) e.owner.orEmpty() else if (e.type == "file") FilesKit.size(e.size, loc) else "", FilesKit.time(e.mtime, loc)).filter { it.isNotEmpty() }.joinToString(" · ")
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(
    e: FEntry,
    line: String,
    modifier: Modifier,
    selecting: Boolean,
    selected: Boolean,
    divider: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    onMore: () -> Unit,
) {
    val x = GateControlTheme.extraColors
    val look = look(e.kind)
    val pick = stringResource(R.string.files_pick_name, e.name)
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).then(if (selected) Modifier.background(x.accentBg) else Modifier)
                .combinedClickable(role = Role.Button, onClickLabel = if (selecting) pick else null, onClick = onClick, onLongClick = onLongClick, onLongClickLabel = pick)
                .semantics { if (selecting) this.selected = selected }
                .padding(start = 16.dp, end = if (selecting) 16.dp else 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (selecting) GcSelectCheck(selected)
            GcIconSquare(size = 44.dp, background = look.bg) { Icon(look.icon, contentDescription = null, tint = look.fg, modifier = Modifier.size(22.dp)) }
            Column(Modifier.weight(1f)) {
                Text(FilesKit.shown(e.name), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!selecting) GcIconButton(GcIcons.MoreVertical, stringResource(R.string.files_more_of, e.name), onMore, size = 44.dp, iconSize = 20.dp)
        }
        if (divider) GcRowDivider()
    }
}

@Composable
private fun Fab(label: String, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(56.dp).shadow(6.dp, CircleShape).clip(CircleShape).background(MaterialTheme.colorScheme.primary).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(GcIcons.Plus, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(26.dp)) }
}

@Composable
private fun SelectionBar(session: FilesSession, s: FilesState, chosen: List<FEntry>, onMore: () -> Unit) {
    GcSelectionActionBar(
        buildList {
            add(GcBarAction(GcIcons.Download, stringResource(R.string.files_to_phone_short)) {
                session.transfers.download(chosen)
                session.pickNone()
            })
            if (s.write) {
                add(GcBarAction(GcIcons.FolderMove, stringResource(R.string.files_move_short)) { session.paste(chosen, true) })
                add(GcBarAction(GcIcons.Copy, stringResource(R.string.files_copy_short)) { session.paste(chosen, false) })
                add(GcBarAction(GcIcons.Trash, stringResource(R.string.files_delete), danger = true) { session.remove(chosen) })
            }
            if (chosen.size == 1 || s.terminal) add(GcBarAction(GcIcons.MoreVertical, stringResource(R.string.files_more), onClick = onMore))
        },
    )
}

@Composable
private fun ShareBar(s: FilesState, host: FilesHost) {
    val x = GateControlTheme.extraColors
    val n = s.share?.count ?: return
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        GcRowDivider()
        Column(Modifier.navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(pluralStringResource(R.plurals.files_share_banner, n, FilesKit.count(n, locale())), style = MaterialTheme.typography.bodyMedium, color = x.muted)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GcOutlineButton(stringResource(R.string.cancel), host.dropShared, modifier = Modifier.weight(1f))
                GcPrimaryButton(stringResource(R.string.files_share_here), host.uploadShared, enabled = s.write && s.bin == null && s.find == null, modifier = Modifier.weight(1.4f).testTag("files_share_here"))
            }
        }
    }
}

/** What runs in the background of the list; a tap shows each one. */
@Composable
private fun TransferBar(s: FilesState, onOpen: () -> Unit) {
    val x = GateControlTheme.extraColors
    val run = s.transfers.filter { it.active }
    val (done, all) = com.gatecontrol.android.remotefiles.FilesService.share(run)
    val says = com.gatecontrol.android.remotefiles.FilesService.summary(run)
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).clickable(role = Role.Button, onClick = onOpen).testTag("files_transfers")) {
        if (all > 0) LinearProgressIndicator(progress = { done.toFloat() / all }, modifier = Modifier.fillMaxWidth().height(3.dp), trackColor = x.panel2, drawStopIndicator = {})
        else LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp), trackColor = x.panel2)
        Row(Modifier.navigationBarsPadding().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(says.map { words(it) }.joinToString(" · ").ifEmpty { stringResource(R.string.files_transfers) }, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Icon(GcIcons.ChevronUp, contentDescription = stringResource(R.string.files_show_transfers), tint = x.muted, modifier = Modifier.size(20.dp))
        }
    }
}

// ─── Bin ───

@Composable
private fun BinList(session: FilesSession, s: FilesState, items: List<BinItem>) = Column(Modifier.fillMaxSize()) {
    // what is missing is said above the list, not to be missed
    s.unread?.let { code ->
        Text(
            (if (code == "account_trash") "" else stringResource(R.string.files_bin_unread) + " ") + words(session.core.why(code, s.root)), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(RoundedCornerShape(14.dp)).background(GateControlTheme.extraColors.errorBg).padding(12.dp).testTag("bin_unread"),
        )
    }
    BinEntries(session, s, items)
}

@Composable
private fun BinEntries(session: FilesSession, s: FilesState, items: List<BinItem>) {
    if (items.isEmpty()) {
        Empty(GcIcons.Trash, stringResource(R.string.files_bin_none))
        return
    }
    val x = GateControlTheme.extraColors
    val loc = locale()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 4.dp, bottom = 40.dp)) {
        itemsIndexed(items, key = { _, i -> i.id }) { i, b ->
            Column(Modifier.cardRow(i, items.size)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    val look = look(b.entry.kind)
                    GcIconSquare(size = 44.dp, background = look.bg) { Icon(look.icon, contentDescription = null, tint = look.fg, modifier = Modifier.size(22.dp)) }
                    Column(Modifier.weight(1f)) {
                        Text(FilesKit.shown(b.name), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        b.whose?.let { Text(stringResource(R.string.files_bin_whose, FilesKit.shown(it)), style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        b.at?.let { Text(stringResource(R.string.files_bin_at, FilesKit.time(it / 1000, loc)), style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1) }
                        // a line of its own: a path broken after a slash is hard to read
                        b.from?.let { Text(stringResource(R.string.files_bin_from, it), style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1, softWrap = false, overflow = TextOverflow.MiddleEllipsis) }
                    }
                    if (s.write) Row {
                        if (b.from != null) GcIconButton(GcIcons.History, stringResource(R.string.files_restore_name, b.name), { session.restore(b) }, size = 44.dp, iconSize = 20.dp, tint = x.accentText)
                        GcIconButton(GcIcons.Trash, stringResource(R.string.files_delete_forever_name, b.name), { session.removeForever(b) }, size = 44.dp, iconSize = 20.dp, tint = MaterialTheme.colorScheme.error)
                    }
                }
                if (i < items.size - 1) GcRowDivider()
            }
        }
    }
}

// ─── Search ───

@Composable
private fun FindField(f: FindUi, onSeek: (String) -> Unit, modifier: Modifier) {
    val x = GateControlTheme.extraColors
    var v by remember { mutableStateOf(f.text) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (f.text.isEmpty()) runCatching { focus.requestFocus() } }
    OutlinedTextField(
        value = v, onValueChange = { v = it.take(100) }, singleLine = true, shape = RoundedCornerShape(24.dp),
        placeholder = { Text(stringResource(R.string.files_find_in, f.name), color = x.faint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = { GcIconButton(GcIcons.Search, stringResource(R.string.files_find), { onSeek(v) }, size = 40.dp, iconSize = 18.dp) },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSeek(v) }),
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = x.border2, focusedBorderColor = x.blue),
        modifier = modifier.padding(end = 12.dp).focusRequester(focus).testTag("files_find"),
    )
}

/** How it stands: what was found, and above all what nobody looked at. */
@Composable
private fun findSays(f: FindUi): List<String> {
    val loc = locale()
    val r = f.step
    if (f.on) return listOf(stringResource(R.string.files_find_on, FilesKit.count(r?.seen ?: 0, loc)))
    if (f.error != null || f.text.isEmpty()) return emptyList()
    if (r == null) return listOf(stringResource(R.string.files_find_stopped))
    @Composable
    fun many(id: Int, n: Int) = pluralStringResource(id, n, FilesKit.count(n, loc))
    return buildList {
        add(if (f.items.isEmpty()) stringResource(R.string.files_found_none) else many(R.plurals.files_found, f.items.size))
        if (!r.done) add(stringResource(R.string.files_find_stopped))
        else when (r.over) {
            "found" -> add(stringResource(R.string.files_find_over_found))
            "seen" -> add(stringResource(R.string.files_find_over_seen))
            "time" -> add(stringResource(R.string.files_find_over_time))
        }
        if (r.left.denied > 0) add(many(R.plurals.files_find_denied, r.left.denied))
        if (r.left.long + r.left.depth > 0) add(many(R.plurals.files_find_long, r.left.long + r.left.depth))
        if (r.left.madeUp > 0) add(stringResource(R.string.files_find_made_up))
        if (r.left.hidden > 0) add(stringResource(R.string.files_find_hidden))
    }
}

@Composable
private fun FindView(session: FilesSession, s: FilesState, f: FindUi, onMore: (FEntry) -> Unit) {
    val x = GateControlTheme.extraColors
    val r = f.step
    val part = !f.on && f.text.isNotEmpty() && f.error == null && (r == null || !r.done || r.over !in listOf("end", null) || r.left.denied + r.left.long + r.left.depth > 0)
    val says = if (f.error != null) listOf(words(session.core.why(f.error, s.root))) else findSays(f)
    Column(Modifier.fillMaxSize()) {
        if (says.isNotEmpty() && (f.items.isNotEmpty() || f.on || part || f.error != null)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(RoundedCornerShape(14.dp)).background(if (part) x.warnBg else x.panel2).padding(12.dp)) {
                if (part) Text(stringResource(R.string.files_find_part), color = x.warn, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                Text(says.joinToString(" "), color = if (part) x.warn else x.muted, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (f.items.isEmpty()) {
            if (!f.on && f.error == null) Empty(GcIcons.Search, if (f.text.isEmpty()) stringResource(R.string.files_find_hint) else if (r?.done == true) stringResource(R.string.files_found_none) else stringResource(R.string.files_find_stopped))
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(top = 4.dp, bottom = 40.dp)) {
            itemsIndexed(f.items, key = { _, e -> e.dir + "/" + e.id }) { i, e ->
                EntryRow(e, stringResource(R.string.files_find_where, e.where ?: f.name), Modifier.cardRow(i, f.items.size), selecting = false, selected = false, divider = i < f.items.size - 1, onClick = { session.use(e) }, onLongClick = { onMore(e) }, onMore = { onMore(e) })
            }
        }
    }
}

// ─── Faults and empty places ───

@Composable
private fun Middle(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator()
        content()
    }
}

@Composable
internal fun Empty(icon: ImageVector, text: String) {
    val x = GateControlTheme.extraColors
    Column(Modifier.fillMaxSize().padding(40.dp), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, contentDescription = null, tint = x.faint, modifier = Modifier.size(36.dp))
        Text(text, color = x.muted, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun FaultView(session: FilesSession, s: FilesState, onLeave: () -> Unit) {
    val f = s.fault ?: return
    val x = GateControlTheme.extraColors
    val rootOver = f.code == "root_over"
    val denied = f.code == "denied" || rootOver
    val rise = denied && s.sudo && !s.root
    val ended = s.over && !f.plugin
    val title = stringResource(
        when {
            ended -> R.string.files_ended_title
            rootOver -> R.string.files_root_over_title
            denied -> R.string.files_denied_title
            else -> R.string.files_fault_title
        },
    )
    val text = when {
        f.plugin -> stringResource(FilesText.ticket(f.code))
        denied && !rootOver && !s.root && s.account != null -> stringResource(R.string.files_denied_as, s.account)
        denied && !rootOver && !s.root -> stringResource(R.string.files_denied_text)
        else -> words(session.core.why(f.code, s.root))
    }
    Column(
        Modifier.fillMaxSize().navigationBarsPadding().padding(32.dp).testTag("files_fault"),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(x.errorBg), contentAlignment = Alignment.Center) {
            Icon(if (denied) GcIcons.Lock else GcIcons.Alert, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(28.dp))
        }
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Text(text, style = MaterialTheme.typography.bodyLarge, color = x.muted, textAlign = TextAlign.Center)
        if (rise) GcPrimaryButton(stringResource(R.string.files_root_open), session::becomeRoot, icon = GcIcons.ShieldCheck, fillWidth = false)
        if (s.over) {
            // never by itself: a new ticket only when the person wants one
            GcPrimaryButton(stringResource(R.string.files_open_again), session::reopen, fillWidth = false)
            GcOutlineButton(stringResource(R.string.files_close), onLeave, fillWidth = false)
        } else {
            val home = s.home
            if (home != null && f.dir != home) {
                val label = if (s.account != null && !s.root) stringResource(R.string.files_to_account, s.account) else stringResource(R.string.files_to_home)
                if (rise || !denied) GcOutlineButton(label, { session.openFolder(home) }, fillWidth = false) else GcPrimaryButton(label, { session.openFolder(home) }, fillWidth = false)
            }
            if (!denied) GcPrimaryButton(stringResource(R.string.files_retry), session::retry, fillWidth = false)
        }
    }
}
