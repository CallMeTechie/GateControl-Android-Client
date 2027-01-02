package com.gatecontrol.android.ui.notizen

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import com.gatecontrol.android.ui.components.keyboardPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.notizen.NAttachment
import com.gatecontrol.android.notizen.NDue
import com.gatecontrol.android.notizen.NItem
import com.gatecontrol.android.notizen.NPersonPick
import com.gatecontrol.android.notizen.NTask
import com.gatecontrol.android.notizen.NotizenLists
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.offset
import com.gatecontrol.android.notizen.NRepeat
import com.gatecontrol.android.notizen.NotizenFormat
import com.gatecontrol.android.ui.components.GcIconButton
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcSubpageBar
import com.gatecontrol.android.ui.components.GcSwitch
import com.gatecontrol.android.ui.theme.GateControlTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** A file the person picked or took: its bytes (at most [max]), type and name. */
internal fun readPicked(context: android.content.Context, uri: Uri, max: Long): Triple<ByteArray, String, String>? = runCatching {
    val cr = context.contentResolver
    val name = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "Datei"
    val mime = cr.getType(uri) ?: "application/octet-stream"
    val bytes = cr.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) return@use null
        }
        out.toByteArray()
    } ?: return null
    Triple(bytes, mime, name)
}.getOrNull()

/** A day of the hub (`YYYY-MM-DD`); [onClear] takes it away. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NDatePicker(initial: String?, today: String, onPick: (String) -> Unit, onDismiss: () -> Unit, onClear: (() -> Unit)? = null) {
    val start = runCatching { LocalDate.parse(initial ?: today) }.getOrElse { LocalDate.now() }
    val state = rememberDatePickerState(initialSelectedDateMillis = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onPick((state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() } ?: start).toString()) }) {
                Text(stringResource(R.string.notizen_ok))
            }
        },
        dismissButton = {
            Row {
                onClear?.let { TextButton(onClick = it) { Text(stringResource(R.string.notizen_clear)) } }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.notizen_cancel)) }
            }
        },
    ) { DatePicker(state = state) }
}

/** A time `HH:MM`. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NTimePicker(initial: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    val h = initial?.substring(0, 2)?.toIntOrNull() ?: 9
    val m = initial?.substring(3, 5)?.toIntOrNull() ?: 0
    val state = rememberTimePickerState(initialHour = h, initialMinute = m, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { TimePicker(state = state) },
        confirmButton = { TextButton(onClick = { onPick(String.format(java.util.Locale.ROOT, "%02d:%02d", state.hour, state.minute)) }) { Text(stringResource(R.string.notizen_ok)) } },
        dismissButton = {
            Row {
                TextButton(onClick = { onPick(null) }) { Text(stringResource(R.string.notizen_no_time)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.notizen_cancel)) }
            }
        },
    )
}

/** „Wiederholen“: never, daily, weekdays, weekly on the due day, every 2 weeks, monthly, yearly, n days after completion. */
@Composable
internal fun RepeatDialog(current: NRepeat.Rule?, dueDay: String?, today: String, lang: String, onPick: (NRepeat.Rule?) -> Unit, onDismiss: () -> Unit) {
    val wd = NRepeat.weekday(dueDay ?: today) ?: 1
    var after by rememberSaveable { mutableStateOf("3") }
    val options = listOf(
        null,
        NRepeat.Rule("daily", 1),
        NRepeat.Rule("weekly", 1, listOf(1, 2, 3, 4, 5)),
        NRepeat.Rule("weekly", 1, listOf(wd)),
        NRepeat.Rule("weekly", 2, listOf(wd)),
        NRepeat.Rule("monthly", 1),
        NRepeat.Rule("yearly", 1),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.notizen_repeat)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { r ->
                    val selected = NRepeat.normalize(r) == NRepeat.normalize(current)
                    Text(
                        NRepeat.describe(r, lang),
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (selected) FontWeight.Bold else null),
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.RadioButton) { onPick(r) }.padding(vertical = 12.dp, horizontal = 4.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(after, { after = it.filter(Char::isDigit).take(3) }, modifier = Modifier.size(width = 80.dp, height = 56.dp), singleLine = true)
                    TextButton(onClick = { after.toIntOrNull()?.takeIf { it in 1..999 }?.let { onPick(NRepeat.Rule("after", it)) } }) {
                        Text(stringResource(R.string.notizen_repeat_after))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.notizen_cancel)) } },
    )
}

/** „Zugewiesen“: nobody, me, or a person the server lets one share with. */
@Composable
internal fun PeopleDialog(people: List<NPersonPick>, current: Long?, onPick: (Long?) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.notizen_assigned)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.notizen_nobody), modifier = Modifier.fillMaxWidth().clickable { onPick(null) }.padding(vertical = 12.dp))
                people.forEach { p ->
                    Text(
                        if (p.me) stringResource(R.string.notizen_me_name, p.name) else p.name,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (p.id == current) FontWeight.Bold else null),
                        modifier = Modifier.fillMaxWidth().clickable { onPick(p.id) }.padding(vertical = 12.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.notizen_cancel)) } },
    )
}

/**
 * „Liste anhängen“ (plugin 1.4.0, mockup „Oder du wählst sie aus“): my shopping lists and those shared with me —
 * „Familie · 8 offen“, „nur ich · 2 offen“ or the names — „Keine Liste“ and „Neue Liste“. A list made on this phone
 * that the server does not know yet has no number and is not offered.
 */
@Composable
internal fun AttachDialog(
    view: com.gatecontrol.android.familie.shopping.ShoppingSnapshot,
    current: String?,
    me: String?,
    onPick: (Long?) -> Unit,
    onNew: () -> Unit,
    onDismiss: () -> Unit,
) {
    val x = GateControlTheme.extraColors
    val counts = com.gatecontrol.android.familie.shopping.ShoppingLogic.openCounts(view)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.notizen_attached_pick)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (current != null) {
                    Text(stringResource(R.string.notizen_attached_none), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.RadioButton) { onPick(null) }.padding(vertical = 12.dp, horizontal = 4.dp))
                }
                view.lists.filter { it.listNo != null }.forEach { l ->
                    val with = com.gatecontrol.android.notizen.NotizenShoppingLogic.sharedWith(l, me)
                    val who = when {
                        with == null -> stringResource(R.string.notizen_shop_family)
                        with.isEmpty() -> stringResource(R.string.notizen_attached_only_me)
                        else -> with.joinToString(", ")
                    }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.RadioButton) { onPick(l.listNo) }.padding(vertical = 10.dp, horizontal = 4.dp)) {
                        Text(l.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (l.id == current) FontWeight.Bold else FontWeight.Medium))
                        Text(stringResource(R.string.notizen_attached_who_open, who, counts[l.id] ?: 0), style = MaterialTheme.typography.bodySmall, color = x.muted)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onNew).padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(GcIcons.Plus, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.notizen_attached_new), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.notizen_cancel)) } },
    )
}

/** One row of the details (`label … value ›`). */
@Composable
internal fun DetailRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, value: String, onClick: (() -> Unit)?, trailing: (@Composable () -> Unit)? = null) {
    val x = GateControlTheme.extraColors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = x.muted, modifier = Modifier.size(20.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        if (trailing != null) trailing() else Text(value, style = MaterialTheme.typography.titleSmall, color = x.muted)
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(x.border))
}

/** One task (mockup Aufgabe), route `notizen/task/<id>`. */
@Composable
fun NotizenTaskScreen(nav: NotizenNav, vm: NotizenTaskViewModel = hiltViewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    val text = message?.let { messageText(it) }
    LaunchedEffect(message) { if (text != null) { snack.showSnackbar(text); vm.consumeMessage() } }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val x = GateControlTheme.extraColors
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var more by remember { mutableStateOf(false) }
    val maxBytes = (ui.me?.attachMB ?: 25) * 1024L * 1024L
    val tooLarge = stringResource(R.string.notizen_msg_too_large)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val f = withContext(Dispatchers.IO) { readPicked(context, uri, maxBytes) }
            if (f == null) snack.showSnackbar(tooLarge) else vm.attach(f.first, f.second, f.third)
        }
    }
    // the task is not there (any more) — a push of a deleted one: a hint, and back to the list
    LaunchedEffect(ui.gone) {
        if (ui.gone) {
            com.gatecontrol.android.notizen.NotizenDeepLink.hint("gone")
            nav.back()
        }
    }
    if (ui.conflict) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.notizen_conflict_title)) },
            text = { Text(stringResource(R.string.notizen_conflict_task_text)) },
            confirmButton = { TextButton(onClick = vm::keepMine) { Text(stringResource(R.string.notizen_conflict_mine)) } },
            dismissButton = { TextButton(onClick = vm::takeTheirs) { Text(stringResource(R.string.notizen_conflict_theirs)) } },
        )
    }
    val d = ui.detail
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize()) {
            GcSubpageBar(
                title = listOfNotNull(d?.listArea?.let { areaLabel(it) }, d?.listName).joinToString(" › "),
                onBack = nav.back,
                backDescription = stringResource(R.string.notizen_back),
            ) {
                // plugin 1.2.0: a task of a list I may only view (`canEdit` false): nothing to change here
                if (d != null && d.task.canEdit) {
                    GcIconButton(if (d.task.important) GcIcons.StarFilled else GcIcons.Star, stringResource(R.string.notizen_important), { vm.setImportant(!d.task.important) }, tint = if (d.task.important) androidx.compose.ui.graphics.Color(0xFFB45309) else x.muted)
                    Box {
                        GcIconButton(GcIcons.MoreVertical, stringResource(R.string.notizen_more), { more = true })
                        DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                            // plugin 1.7.0: deleting the task of a deadline in Drive means „no reminder“ — said before it goes
                            DropdownMenuItem(text = { Text(stringResource(R.string.notizen_delete)) }, onClick = { more = false; if (d.task.deadline != null) dialog = "delete_deadline" else vm.delete(nav.back) }, leadingIcon = { Icon(GcIcons.Trash, null) })
                        }
                    }
                }
            }
            if (d == null) {
                if (ui.loading) NotizenLoading() else Text(stringResource(if (ui.gone) R.string.notizen_msg_not_found else R.string.notizen_msg_offline), modifier = Modifier.padding(24.dp))
                return@Column
            }
            val me = ui.me
            val today = me?.today ?: LocalDate.now().toString()
            val lang = me?.lang ?: "de"
            val words = Triple(stringResource(R.string.notizen_today_word_cap), stringResource(R.string.notizen_tomorrow_word_cap), stringResource(R.string.notizen_yesterday_word_cap))
            var title by rememberSaveable(d.task.id, ui.titleShown) { mutableStateOf(d.task.title) }
            var note by rememberSaveable(d.task.id, ui.noteShown) { mutableStateOf(d.note.orEmpty()) }
            var sub by rememberSaveable { mutableStateOf("") }
            ui.unsaved?.let { NotizenUnsavedCard(it, onSave = vm::saveUnsaved, onDrop = vm::dropUnsaved) }
            NOfflineHint(ui.offline, 0, me?.has(com.gatecontrol.android.notizen.NotizenRepository.FEATURE_OFFLINE) == true)
            if (d.task.pending) Box(Modifier.padding(horizontal = 20.dp, vertical = 2.dp)) { NSyncMark(true, false) }
            val ro = !d.task.canEdit || me?.readOnly == true
            if (!d.task.canEdit) {
                Text(
                    // plugin 1.6.0: in the family's list a child may not change what a parent made
                    stringResource(if (d.task.family) R.string.notizen_msg_parents_only else if (d.task.canComplete) R.string.notizen_task_read_only_tick else R.string.notizen_task_read_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = x.muted,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }
            LazyColumn(Modifier.fillMaxSize().keyboardPadding(), contentPadding = PaddingValues(bottom = 40.dp)) {
                item {
                    Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        NCheck(d.task.done, stringResource(R.string.notizen_mark_done), if (d.task.canComplete) vm::complete else null)
                        androidx.compose.foundation.text.BasicTextField(
                            title,
                            { title = it.take(500); vm.typing("title", title) },
                            readOnly = ro,
                            textStyle = MaterialTheme.typography.headlineSmall.copy(
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onBackground,
                                textDecoration = if (d.task.done) TextDecoration.LineThrough else null,
                            ),
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { vm.setTitle(title) }),
                            modifier = Modifier.weight(1f).padding(8.dp).onFocusLost { vm.setTitle(title) },
                        )
                    }
                }
                // plugin 1.7.0 (`driveDeadlines`): the deadline in Drive this task reminds of, with „Datei öffnen“
                val deadline = d.task.deadline
                if (deadline != null) {
                    item { DeadlineLine(deadline, d.task.due?.date, today, lang, words) { open -> if (!nav.openSource(open)) vm.notHere() } }
                } else {
                    d.sourceItem?.let { src ->
                        item { SourceLine(src, nav) }
                    }
                }
                // plugin 1.6.0: for whom it was ticked off — and, for a parent of the family, „Noch nicht fertig“ (the
                // task is open again, the stars are taken back)
                val doneBy = d.task.doneBy?.name?.takeIf { d.task.done && (d.task.family || d.task.turn != null) }
                if (doneBy != null) {
                    item {
                        Row(Modifier.padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                listOfNotNull(stringResource(R.string.notizen_done_by, doneBy), d.task.stars.takeIf { it > 0 && com.gatecontrol.android.notizen.NotizenTurns.starsShown(me, d.task) }?.let { starsText(it) }).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = x.muted,
                                modifier = Modifier.weight(1f),
                            )
                            if (com.gatecontrol.android.notizen.NotizenTurns.mayReject(me, d.task)) TextButton(onClick = vm::complete) { Text(stringResource(R.string.notizen_not_done_yet)) }
                        }
                    }
                }
                item {
                    NCard(Modifier.padding(top = 12.dp)) {
                        d.subtasks.forEach { s ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, end = 4.dp)) {
                                NCheck(s.done, stringResource(R.string.notizen_done_cd, s.title), if (d.task.canComplete) ({ vm.toggleSub(s.id, !s.done) }) else null)
                                Text(s.title, style = MaterialTheme.typography.bodyMedium.copy(textDecoration = if (s.done) TextDecoration.LineThrough else null), color = if (s.done) x.faint else MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                                if (!ro) GcIconButton(GcIcons.Close, stringResource(R.string.notizen_delete_sub, s.title), { vm.deleteSub(s.id) }, iconSize = 16.dp)
                            }
                            Box(Modifier.fillMaxWidth().height(1.dp).background(x.border))
                        }
                        if (!ro) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 14.dp)) {
                            Icon(GcIcons.Plus, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                            androidx.compose.foundation.text.BasicTextField(
                                sub,
                                { sub = it.take(500) },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { vm.addSubtask(sub); sub = "" }),
                                decorationBox = { inner -> Box(Modifier.padding(12.dp)) { if (sub.isEmpty()) Text(stringResource(R.string.notizen_subtask), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium); inner() } },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                item {
                    NCard(Modifier.padding(top = 12.dp)) {
                        DetailRow(GcIcons.Sun, stringResource(R.string.notizen_in_my_day), "", null) { GcSwitch(d.task.myDay, { vm.setMyDay(it) }) }
                        DetailRow(GcIcons.Calendar, stringResource(R.string.notizen_due), NotizenFormat.due(d.task.due?.copy(time = d.task.due!!.time), today, lang, words) ?: stringResource(R.string.notizen_none), if (ro) null else ({ dialog = "due" }))
                        val remind = NotizenFormat.remindParts(d.task.remindAt)
                        DetailRow(GcIcons.Bell, stringResource(R.string.notizen_reminder), NotizenFormat.due(remind, today, lang, words) ?: stringResource(R.string.notizen_none), if (ro) null else ({ dialog = "remind" }))
                        DetailRow(GcIcons.Refresh, stringResource(R.string.notizen_repeat), NRepeat.describe(d.task.repeat, lang), if (ro) null else ({ dialog = "repeat" }))
                        // „wer zuerst“ (plugin 1.6.0): nobody is assigned — the task is for all of its people
                        if (d.task.turn != com.gatecontrol.android.notizen.TurnWords.FIRST) {
                            DetailRow(GcIcons.User, stringResource(R.string.notizen_assigned), d.task.assignee?.let { a -> if (a.id == me?.userId) stringResource(R.string.notizen_me) else a.name } ?: stringResource(R.string.notizen_nobody), if (ro) null else ({ dialog = "people" }))
                        }
                        // plugin 1.6.0 (`taskTurns`, mockup „Anlegen“): one person, each in turn, or whoever is first
                        if (d.task.parentId == null && com.gatecontrol.android.notizen.NotizenTurns.offered(me, ui.list, d.task)) {
                            DetailRow(GcIcons.Users, stringResource(R.string.notizen_turn_title), turnValue(d.task, me?.userId), if (ro || ui.list == null) null else ({ dialog = "turn" }))
                        }
                        // plugin 1.6.0 (`taskStars`): the stars of a task of the family's list — only the parents set them
                        if (d.task.parentId == null && com.gatecontrol.android.notizen.NotizenTurns.starsShown(me, d.task)) {
                            DetailRow(
                                GcIcons.Star,
                                stringResource(R.string.notizen_stars_title),
                                if (d.task.stars > 0) starsText(d.task.stars) else stringResource(R.string.notizen_stars_none),
                                if (!ro && com.gatecontrol.android.notizen.NotizenTurns.mayGiveStars(me, d.task.listId)) ({ dialog = "stars" }) else null,
                            )
                        }
                        // a parent ticks off for one of the family (nobody is assigned, or „wer zuerst“)
                        val tickFor = com.gatecontrol.android.notizen.NotizenTurns.tickFor(me, d.task, ui.list)
                        if (tickFor.isNotEmpty()) {
                            DetailRow(GcIcons.Check, stringResource(R.string.notizen_tick_for), "", { dialog = "tick_for" })
                        }
                        // plugin 1.4.0 (`taskList`, mockup „Oder du wählst sie aus“): the shopping list this task carries
                        val attached = d.task.attachedList
                        if (me?.taskList == true && d.task.parentId == null && (attached != null || !ro)) {
                            DetailRow(
                                GcIcons.Cart,
                                stringResource(R.string.notizen_attached_list),
                                stringResource(R.string.notizen_attached_choose),
                                if (!ro) ({ dialog = "attach" }) else attached?.let { a -> { nav.shopping(a.uid) } },
                                trailing = attached?.let { a ->
                                    {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(stringResource(R.string.notizen_attached_count, a.name, a.done, a.total), style = MaterialTheme.typography.titleSmall, color = x.muted, maxLines = 1)
                                            Text(
                                                stringResource(R.string.notizen_attached_open),
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { nav.shopping(a.uid) }.padding(horizontal = 6.dp, vertical = 8.dp),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        // plugin 1.5.0 (`places`): the place the task hangs on — not for sub tasks, not with an older plugin
                        val place = d.task.place
                        if (me?.taskPlaces == true && d.task.parentId == null && (place != null || !ro)) {
                            DetailRow(
                                GcIcons.Pin,
                                stringResource(R.string.notizen_pl_field),
                                place?.let { placeLine(it) } ?: stringResource(R.string.notizen_pl_choose),
                                if (ro) null else vm::choosePlace,
                            )
                        }
                    }
                }
                val place = d.task.place
                if (me?.taskPlaces == true && place != null) {
                    item { PlaceNotes(place, me, ro, vm.placeReadiness(), vm::placeConsent, vm::placePermissionChanged) }
                }
                item {
                    NCard(Modifier.padding(top = 12.dp)) {
                        d.attachmentList.forEach { a -> AttachmentRow(a, vm, scope, context) }
                        if (!ro) DetailRow(GcIcons.Paperclip, stringResource(R.string.notizen_attach), "", { pick.launch(arrayOf("*/*")) }) { Icon(GcIcons.Plus, null, tint = MaterialTheme.colorScheme.primary) }
                    }
                }
                item {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.notizen_note), style = MaterialTheme.typography.titleSmall)
                        OutlinedTextField(note, { note = it.take(20_000); vm.typing("note", note) }, readOnly = ro, modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp).onFocusLost { vm.setNote(note) }, placeholder = { Text(stringResource(R.string.notizen_note_hint)) })
                        val src = d.sourceItem
                        if (src != null && d.task.deadline == null) Text(stringResource(R.string.notizen_done_there, src.sourceLabel), style = MaterialTheme.typography.bodySmall, color = x.muted)
                    }
                }
            }
            PlaceChoiceHost(vm.placeChooser, onPicked = { vm.setPlace(it.arg) }, onRemove = { vm.setPlace(null) })
            when (dialog) {
                "due" -> NDatePicker(d.task.due?.date, today, { day -> dialog = null; vm.setDue(NDue(day, d.task.due?.time)) }, { dialog = null }, onClear = { dialog = null; vm.setDue(null) })
                "remind" -> {
                    var day by rememberSaveable { mutableStateOf<String?>(null) }
                    val r = NotizenFormat.remindParts(d.task.remindAt)
                    if (day == null) NDatePicker(r?.date ?: d.task.due?.date, today, { day = it }, { dialog = null }, onClear = { dialog = null; vm.setRemind(null) })
                    else NTimePicker(r?.time ?: d.task.due?.time ?: "09:00", { t -> dialog = null; vm.setRemind(NDue(day!!, t ?: "09:00")) }, { dialog = null })
                }
                "repeat" -> RepeatDialog(d.task.repeat, d.task.due?.date, today, lang, { r -> dialog = null; vm.setRepeat(r) }, { dialog = null })
                "people" -> PeopleDialog(ui.people, d.task.assignee?.id, { p -> dialog = null; vm.setAssignee(p) }, { dialog = null })
                "turn" -> TurnDialog(d.task, com.gatecontrol.android.notizen.NotizenTurns.candidates(ui.list), me?.userId, { mode, people -> dialog = null; vm.setTurn(mode, people) }, { dialog = null })
                "stars" -> StarsDialog(d.task.stars, com.gatecontrol.android.notizen.NotizenTurns.starsMax(me), { n -> dialog = null; vm.setStars(n) }, { dialog = null })
                "tick_for" -> TickForDialog(com.gatecontrol.android.notizen.NotizenTurns.tickFor(me, d.task, ui.list), me?.userId, { id -> dialog = null; vm.completeFor(id) }, { dialog = null })
                "attach" -> {
                    val shopping by vm.shopping.collectAsStateWithLifecycle()
                    AttachDialog(shopping, d.task.attachedList?.uid, me?.userName, { no -> dialog = null; vm.setAttached(no) }, { dialog = "attach_new" }, { dialog = null })
                }
                "delete_deadline" -> AlertDialog(
                    onDismissRequest = { dialog = null },
                    title = { Text(stringResource(R.string.notizen_dl_delete_title)) },
                    text = { Text(stringResource(R.string.notizen_dl_delete_text)) },
                    confirmButton = { TextButton(onClick = { dialog = null; vm.delete(nav.back) }) { Text(stringResource(R.string.notizen_delete), color = MaterialTheme.colorScheme.error) } },
                    dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.notizen_cancel)) } },
                )
                "attach_new" -> NameDialog(
                    title = stringResource(R.string.notizen_attached_new),
                    onDismiss = { dialog = null },
                    onDone = { name -> dialog = null; vm.attachNew(name) },
                )
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp)) { Snackbar(it) }
    }
}

@Composable
private fun AttachmentRow(a: NAttachment, vm: NotizenTaskViewModel, scope: kotlinx.coroutines.CoroutineScope, context: android.content.Context) {
    DetailRow(GcIcons.File, a.name ?: stringResource(R.string.notizen_attachment), "", {
        scope.launch {
            val bytes = vm.download(a) ?: return@launch
            openBytes(context, bytes, a.mime ?: "application/octet-stream", a.name ?: "datei")
        }
    }) { GcIconButton(GcIcons.Trash, stringResource(R.string.notizen_delete), { vm.removeAttachment(a) }, iconSize = 18.dp) }
}

/** Hands a downloaded attachment to another app through the app's file provider (a copy in the cache, deleted next time). */
internal suspend fun openBytes(context: android.content.Context, bytes: ByteArray, mime: String, name: String) {
    val uri = withContext(Dispatchers.IO) {
        val dir = java.io.File(context.cacheDir, "notizen-open").apply { deleteRecursively(); mkdirs() }
        val safe = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifEmpty { "datei" }
        val f = java.io.File(dir, safe).apply { writeBytes(bytes) }
        runCatching { androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".provider", f) }.getOrNull()
    } ?: return
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** „Aus Mail · „Ihr Angebot 2026-114“ · Mail öffnen“. */
@Composable
private fun SourceLine(src: NItem, nav: NotizenNav) {
    val x = GateControlTheme.extraColors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(x.panel2).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NSourceBadge(src.plugin, badgeText(src))
        Text(src.subtitle ?: src.title, style = MaterialTheme.typography.bodySmall, color = x.muted, modifier = Modifier.weight(1f), maxLines = 2)
        if (src.open != null) {
            Text(
                stringResource(R.string.notizen_open_in, src.sourceLabel),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { nav.openSource(src.open!!) }.padding(6.dp),
            )
        }
    }
}

/**
 * „Drive · Frist 30.11. · Versicherungsschein.pdf · 3 Tage vorher · Datei öffnen“ and what belongs where (plugin 1.7.0,
 * `driveDeadlines`): the deadline and its reminder stay at the file in Drive. [onOpen]: the file's page.
 */
@Composable
internal fun DeadlineLine(deadline: com.gatecontrol.android.notizen.NDeadline, due: String?, today: String, lang: String, words: Triple<String, String, String>, onOpen: (com.gatecontrol.android.notizen.NOpen) -> Unit) {
    val x = GateControlTheme.extraColors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(x.panel2).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NSourceBadge(DRIVE_PLUGIN, stringResource(R.string.notizen_dl_source))
            val day = NotizenFormat.due((deadline.date ?: due)?.let { NDue(it, null) }, today, lang, words)
            Text(
                listOfNotNull(day?.let { stringResource(R.string.notizen_dl_line, it) }, deadline.file, deadlineBefore(deadline.daysBefore)).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = x.muted,
                modifier = Modifier.weight(1f),
                maxLines = 3,
            )
            deadline.open?.let { open ->
                Text(
                    stringResource(R.string.notizen_dl_open_file),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { onOpen(open) }.padding(6.dp),
                )
            }
        }
        Text(stringResource(R.string.notizen_dl_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
    }
}

/** What was typed when the page closed last time and could not be saved: to read, to copy, to save again. */
@Composable
internal fun NotizenUnsavedCard(u: com.gatecontrol.android.notizen.NotizenRepository.Unsaved, onSave: () -> Unit, onDrop: () -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        com.gatecontrol.android.ui.components.GcCard {
            Text(stringResource(R.string.notizen_unsaved_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.notizen_unsaved_text), style = MaterialTheme.typography.bodyMedium, color = GateControlTheme.extraColors.muted)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Column(Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    u.newTitle?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                    u.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onSave) { Text(stringResource(R.string.notizen_unsaved_again)) }
                TextButton(onClick = onDrop) { Text(stringResource(R.string.notizen_waiting_discard), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

/** Saves a field when the person leaves it. */
internal fun Modifier.onFocusLost(block: () -> Unit): Modifier = composed {
    var had by remember { mutableStateOf(false) }
    this.onFocusChanged { s ->
        if (had && !s.isFocused) block()
        had = s.isFocused
    }
}

/** An item of another plugin (route `notizen/item/<id>`): its details, „In … öffnen“, ticking it off, a task of its own. */
@Composable
fun NotizenItemScreen(nav: NotizenNav, vm: NotizenItemViewModel = hiltViewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    val text = message?.let { messageText(it) }
    LaunchedEffect(message) { if (text != null) { snack.showSnackbar(text); vm.consumeMessage() } }
    // the item already has a task here: that one is the page
    LaunchedEffect(ui.taskId) { ui.taskId?.let { nav.back(); nav.task(it) } }
    val x = GateControlTheme.extraColors
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            val item = ui.item
            GcSubpageBar(item?.sourceLabel.orEmpty(), nav.back, stringResource(R.string.notizen_back))
            if (item == null) {
                if (ui.loading) NotizenLoading() else Text(messageText(ui.error ?: "not_found"), modifier = Modifier.padding(24.dp))
                return@Column
            }
            val me = ui.me
            val words = Triple(stringResource(R.string.notizen_today_word_cap), stringResource(R.string.notizen_tomorrow_word_cap), stringResource(R.string.notizen_yesterday_word_cap))
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                NCheck(item.done, stringResource(R.string.notizen_mark_done), if (item.canComplete) vm::toggle else null)
                Text(item.title, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, textDecoration = if (item.done) TextDecoration.LineThrough else null), modifier = Modifier.padding(8.dp))
            }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                NSourceBadge(item.plugin, badgeText(item))
                item.subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = x.muted) }
                NotizenFormat.due(item.due, me?.today ?: "", me?.lang ?: "de", words)?.let { Text(stringResource(R.string.notizen_due_is, it), style = MaterialTheme.typography.bodyMedium) }
                val meta = listOfNotNull(item.meta["child"], item.assignee?.name, item.meta["amount"], item.progress?.let { "${it.done}/${it.total}" }, item.groupLabel)
                if (meta.isNotEmpty()) Text(meta.joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = x.muted)
                if (!item.canComplete) Text(stringResource(R.string.notizen_item_read_only), style = MaterialTheme.typography.bodySmall, color = x.muted)
                item.open?.let { o ->
                    GcPrimaryButton(stringResource(R.string.notizen_open_in, item.sourceLabel), {
                        if (!nav.openSource(o)) vm.notHere()
                    }, icon = GcIcons.External)
                }
                GcOutlineButton(stringResource(R.string.notizen_carry), { vm.carry { id -> nav.back(); nav.task(id) } }, icon = GcIcons.Plus)
                Text(stringResource(R.string.notizen_done_there, item.sourceLabel), style = MaterialTheme.typography.bodySmall, color = x.muted)
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp)) { Snackbar(it) }
    }
}

/**
 * A list (Wichtig, Geplant, Mir zugewiesen, an own list, a source), route `notizen/view/<name>`. An own list has ⋯
 * (its menu); a shared one says with whom (and whether I may only view it), filters by whom its tasks are assigned to
 * and shows that person's little picture at each task (mockups „Teilen“, „Aufgaben zuweisen“).
 */
@Composable
fun NotizenViewScreen(nav: NotizenNav, vm: NotizenViewViewModel = hiltViewModel(), manage: NotizenManageViewModel = hiltViewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    val text = message?.let { messageText(it) }
    LaunchedEffect(message) { if (text != null) { snack.showSnackbar(text); vm.consumeMessage() } }
    androidx.lifecycle.compose.LifecycleResumeEffect(vm) {
        vm.takeHint()
        onPauseOrDispose { }
    }
    /** Deleted or left from here: the page goes back once (not again when it then finds the list gone). */
    var left by remember { mutableStateOf(false) }
    // the list is not there (any more) — a push of a deleted or no longer shared one: a hint, and back to the tab
    LaunchedEffect(ui.gone) {
        if (ui.gone && !left) {
            left = true
            com.gatecontrol.android.notizen.NotizenDeepLink.hint("gone")
            nav.back()
        }
    }
    val manageState = remember { NotizenManageState() }
    var assignFor by remember { mutableStateOf<NTask?>(null) }
    var add by rememberSaveable { mutableStateOf("") }
    var showDone by rememberSaveable { mutableStateOf(false) }
    val list = ui.view?.list
    val me = ui.me
    val title = list?.name ?: ui.view?.title?.takeIf { it.isNotBlank() } ?: when (vm.name) {
        "important" -> stringResource(R.string.notizen_smart_important)
        "planned" -> stringResource(R.string.notizen_smart_planned)
        "assigned" -> stringResource(R.string.notizen_smart_assigned)
        "myday" -> stringResource(R.string.notizen_seg_day)
        else -> ""
    }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize()) {
            GcSubpageBar(title, nav.back, stringResource(R.string.notizen_back)) {
                if (list != null && NotizenLists.actions(list, me).isNotEmpty()) {
                    GcIconButton(GcIcons.MoreHorizontal, stringResource(R.string.notizen_menu_of, list.name), { manageState.listSheet = list }, tint = MaterialTheme.colorScheme.onBackground)
                }
            }
            if (list != null && me != null) ListHead(list, me) { manageState.listLeave = list }
            NOfflineHint(ui.offline, 0, ui.me?.has(com.gatecontrol.android.notizen.NotizenRepository.FEATURE_OFFLINE) == true)
            val v = ui.view
            if (v == null || me == null) {
                if (ui.loading) NotizenLoading() else Text(messageText(ui.error ?: "failed"), modifier = Modifier.padding(24.dp))
                return@Column
            }
            val tasks = v.sections.flatMap { it.items }.filterIsInstance<NTask>()
            val filters = NotizenLists.filters(list, tasks, me.userId)
            val filter = ui.filter.takeIf { f -> filters.any { it.first == f } } ?: NotizenLists.Filter.All
            if (filters.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    filters.forEach { (f, n) ->
                        val label = when (f) {
                            NotizenLists.Filter.All -> stringResource(R.string.notizen_filter_all)
                            NotizenLists.Filter.Mine -> stringResource(R.string.notizen_smart_assigned)
                            NotizenLists.Filter.Nobody -> stringResource(R.string.notizen_filter_nobody)
                            is NotizenLists.Filter.Person -> f.name.substringBefore(' ')
                        }
                        com.gatecontrol.android.ui.components.GcFilterChip("$label $n", f == filter, { vm.setFilter(f) })
                    }
                }
            }
            val rc = rowCtx(me.today, me.lang, { null }, openList = nav.shopping, me = me)
            val shared = list?.shared == true
            val canAssign = shared && list?.canEdit != false && !me.readOnly
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
                v.sections.forEach { s ->
                    val items = s.items.filter { e -> filter == NotizenLists.Filter.All || (e is NTask && NotizenLists.matches(e, filter, me.userId)) }
                    if (items.isEmpty() && s.id != "open") return@forEach
                    if (s.collapsed) {
                        item(key = "t-" + s.id) {
                            Text(
                                stringResource(R.string.notizen_done_n, if (filter == NotizenLists.Filter.All) s.count else items.size),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(12.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { showDone = !showDone }.padding(6.dp),
                            )
                        }
                        if (!showDone) return@forEach
                    } else if (v.sections.size > 1) {
                        item(key = "h-" + s.id) { NSectionHeader(s.title, items.size, danger = s.id == "overdue") }
                    }
                    item(key = "s-" + s.id) {
                        if (items.isEmpty()) {
                            Text(stringResource(R.string.notizen_list_empty), style = MaterialTheme.typography.bodyMedium, color = GateControlTheme.extraColors.muted, modifier = Modifier.padding(16.dp))
                        } else {
                            NCard {
                                items.forEachIndexed { i, e ->
                                    val t = e as? NTask
                                    val tick = me.readOnly.not() && (t == null || NotizenLists.canTick(t, list, me.userId))
                                    NEntryRow(
                                        e, rc,
                                        if (tick) ({ vm.toggle(e) }) else null,
                                        { nav.open(e) },
                                        divider = i < items.size - 1,
                                        showAssignee = shared,
                                        // plugin 1.6.0: not at a task I may not change (a parent's, for a child in the family's list)
                                        onAssignee = if (canAssign && t != null && t.canEdit) ({ assignFor = t }) else null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (vm.name.startsWith("list:") && NotizenLists.canAdd(list, me)) {
                Row(
                    Modifier.fillMaxWidth().keyboardPadding().padding(12.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(GcIcons.Plus, null, tint = MaterialTheme.colorScheme.primary)
                    androidx.compose.foundation.text.BasicTextField(
                        add,
                        { add = it.take(500) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (add.isNotBlank()) { vm.add(add.trim()); add = "" } }),
                        decorationBox = { inner -> Box(Modifier.padding(16.dp)) { if (add.isEmpty()) Text(stringResource(R.string.notizen_add_task), color = GateControlTheme.extraColors.muted); inner() } },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp)) { Snackbar(it) }
    }
    assignFor?.let { t ->
        val people = list?.let { NotizenLists.people(it) }.orEmpty().mapNotNull { p -> p.id?.let { NPersonPick(it, p.name.orEmpty(), null, null, it == me?.userId) } }
        PeopleDialog(people, t.assignee?.id, { id -> assignFor = null; vm.assign(t, id) }, { assignFor = null })
    }
    NotizenManageHost(
        manageState, manage, me, ui.nav, list?.area ?: ui.area, snack, notebookName = { it.name },
        onGone = { kind, id -> if (kind == "list" && id == list?.id && !left) { left = true; nav.back() } },
        showsUndo = { u -> u.kind != "list" || u.id != list?.id },
    )
}

/**
 * Under a list's title: whom it is shared with (the little pictures), its list days, and for a member who shared it
 * and whether they may only view it — with „Verlassen“.
 */
@Composable
private fun ListHead(list: com.gatecontrol.android.notizen.NList, me: com.gatecontrol.android.notizen.NMe, onLeave: () -> Unit) {
    val x = GateControlTheme.extraColors
    val days = daysText(list.days)
    if (!list.shared && days == null) return
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (list.shared) {
            Row {
                NotizenLists.people(list).take(3).forEachIndexed { i, p ->
                    NAvatar(p.name, 26.dp, me = p.id == me.userId, modifier = if (i > 0) Modifier.padding(start = 0.dp).offset(x = (-6 * i).dp) else Modifier)
                }
            }
        }
        val parts = listOfNotNull(
            if (list.family) stringResource(R.string.notizen_msg_family_list) else null,
            if (list.family) null else when (NotizenLists.shared(list)) {
                NotizenLists.Shared.BY_ME -> stringResource(R.string.notizen_shared_with, NotizenLists.others(list, me.userId).joinToString(", "))
                NotizenLists.Shared.WITH_ME -> stringResource(if (list.canEdit) R.string.notizen_shared_by else R.string.notizen_shared_by_read, list.owner?.name.orEmpty())
                NotizenLists.Shared.NO -> null
            },
            days?.let { stringResource(R.string.notizen_days_in_myday, it) },
        )
        Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = x.muted, modifier = Modifier.weight(1f))
        // plugin 1.6.0: the family's list cannot be left — the Familie plugin says who belongs to it
        if (list.shared && !list.isOwner && !me.readOnly && !list.family) {
            TextButton(onClick = onLeave) { Text(stringResource(R.string.notizen_leave), color = MaterialTheme.colorScheme.error) }
        }
    }
}

/**
 * What there is to say about the place of a task, under its details (plugin 1.5.0): someone else set it and my phone
 * waits for my consent („Annehmen“ / „Ablehnen“); the task also speaks up at other places of the kind; „Jeder …“ needs
 * the place search; and — hints, never a ban — this phone cannot remind yet (the location, also in the background).
 */
@Composable
internal fun PlaceNotes(
    place: com.gatecontrol.android.notizen.NPlace,
    me: com.gatecontrol.android.notizen.NMe,
    readOnly: Boolean,
    readiness: com.gatecontrol.android.familie.locate.FamiliePermissions.GeofenceReadiness,
    onConsent: (Boolean) -> Unit,
    onPermission: () -> Unit,
) {
    val x = GateControlTheme.extraColors
    val ready = com.gatecontrol.android.familie.locate.FamiliePermissions.GeofenceReadiness.READY
    val unavailable = com.gatecontrol.android.familie.locate.FamiliePermissions.GeofenceReadiness.UNAVAILABLE
    var state by remember { mutableStateOf(readiness) }
    val ask = com.gatecontrol.android.ui.familie.rememberLocationPermissionFlow(
        background = true,
        foregroundText = R.string.notizen_pl_perm_text,
        backgroundText = R.string.notizen_pl_perm_bg_text,
    ) { granted -> if (granted) { state = ready; onPermission() } }
    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val small = MaterialTheme.typography.bodySmall
        // plugin 1.6.0 (`placeMine`): the server says who may agree (`canConsent`) — everyone else of a shared list only
        // sees the state; without the word the app guesses as before
        val mayConsent = com.gatecontrol.android.notizen.NotizenTurns.canConsent(place, me)
        when (place.consent) {
            com.gatecontrol.android.notizen.NPlace.PENDING -> if (mayConsent) {
                Text(stringResource(R.string.notizen_pl_consent_me), style = small, color = x.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onConsent(true) }) { Text(stringResource(R.string.notizen_pl_accept)) }
                    TextButton(onClick = { onConsent(false) }) { Text(stringResource(R.string.notizen_pl_decline)) }
                }
            } else {
                Text(stringResource(R.string.notizen_pl_consent_wait), style = small, color = x.muted)
            }
            com.gatecontrol.android.notizen.NPlace.DECLINED -> {
                Text(stringResource(R.string.notizen_pl_consent_no), style = small, color = x.muted)
                // declined before: the person asked may still agree
                if (mayConsent) TextButton(onClick = { onConsent(true) }) { Text(stringResource(R.string.notizen_pl_accept)) }
            }
            else -> Unit
        }
        if (place.nearby && place.label != null) Text(stringResource(R.string.notizen_pl_nearby_hint, place.label!!), style = small, color = x.muted)
        if (place.any && !me.placeSearch) Text(stringResource(R.string.notizen_pl_needs_search, place.name), style = small, color = x.muted)
        // only where this phone is the one to watch the place
        if (place.watch && state != ready) {
            Text(stringResource(if (state == unavailable) R.string.notizen_pl_perm_none else R.string.notizen_pl_perm_hint), style = small, color = x.muted)
            if (state != unavailable && !readOnly) TextButton(onClick = ask) { Text(stringResource(R.string.familie_perm_grant)) }
        }
    }
}
