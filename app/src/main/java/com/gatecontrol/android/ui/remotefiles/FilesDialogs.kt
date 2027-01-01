package com.gatecontrol.android.ui.remotefiles

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.remotefiles.FEntry
import com.gatecontrol.android.remotefiles.FilesAsk
import com.gatecontrol.android.remotefiles.FilesKit
import com.gatecontrol.android.remotefiles.FilesText
import com.gatecontrol.android.remotefiles.TakenAnswer
import com.gatecontrol.android.ui.components.GcIconSquare
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.theme.GateControlTheme

/** The question [a] of the file area; [onAnswer] null: cancelled. Nothing typed here is kept anywhere. */
@Composable
internal fun AskDialog(a: FilesAsk, onAnswer: (Any?) -> Unit) {
    val password = a is FilesAsk.Password
    // a question whose answer decides about a running transfer does not go by a tap beside it
    val firm = a is FilesAsk.Taken
    Dialog(
        onDismissRequest = { if (!firm) onAnswer(null) },
        properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false, securePolicy = if (password) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
    ) {
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.imePadding().padding(horizontal = 20.dp, vertical = 24.dp).widthIn(max = 460.dp).fillMaxWidth().testTag("files_ask")) {
            Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 22.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { AskContent(a, onAnswer) }
        }
    }
}

@Composable
internal fun ColumnScope.AskContent(a: FilesAsk, onAnswer: (Any?) -> Unit) {
    when (a) {
        is FilesAsk.Choice -> Choice(a, onAnswer)
        is FilesAsk.Name -> Name(a, onAnswer)
        is FilesAsk.TypeName -> TypeName(a, onAnswer)
        is FilesAsk.Delete -> Delete(a, onAnswer)
        is FilesAsk.Taken -> Taken(a, onAnswer)
        is FilesAsk.Password -> Password(a, onAnswer)
        is FilesAsk.Whose -> Whose(a, onAnswer)
        is FilesAsk.Folder -> Folder(a, onAnswer)
        is FilesAsk.RightsOf -> RightsDialog(a, onAnswer)
    }
}

@Composable
private fun Title(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })

@Composable
private fun Line(text: String, warn: Boolean = false) =
    Text(text, style = MaterialTheme.typography.bodyMedium, color = if (warn) MaterialTheme.colorScheme.error else GateControlTheme.extraColors.muted)

/** What may be long scrolls, the buttons below stay. */
@Composable
private fun ColumnScope.Body(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(content: @Composable () -> Unit) = FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { content() }

@Composable
private fun Act(text: String, tag: String, danger: Boolean = false, strong: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val x = GateControlTheme.extraColors
    TextButton(onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag(tag)) {
        Text(text, color = if (!enabled) x.faint else if (danger) MaterialTheme.colorScheme.error else x.accentText, fontWeight = if (strong || danger) FontWeight.Bold else FontWeight.SemiBold)
    }
}

@Composable
private fun Cancel(onAnswer: (Any?) -> Unit) = Act(stringResource(R.string.cancel), "ask_cancel") { onAnswer(null) }

@Composable
private fun Names(list: List<FEntry>) {
    if (list.isEmpty()) return
    val x = GateControlTheme.extraColors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(x.panel2).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        list.take(5).forEach { e ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(look(e.kind).icon, contentDescription = null, tint = x.muted, modifier = Modifier.size(18.dp))
                Text(FilesKit.shown(e.name), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (e.type == "file") Text(FilesKit.size(e.size, locale()), style = MaterialTheme.typography.bodySmall, color = x.muted)
            }
        }
        if (list.size > 5) Text(pluralStringResource(R.plurals.files_and_more, list.size - 5, FilesKit.count(list.size - 5, locale())), style = MaterialTheme.typography.bodySmall, color = x.muted)
    }
}

@Composable
private fun Tick(text: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).toggleable(on, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(on, onCheckedChange = null, enabled = enabled)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ColumnScope.Choice(a: FilesAsk.Choice, onAnswer: (Any?) -> Unit) {
    Title(words(a.title))
    Body {
        Names(a.names)
        a.lines.forEach { Line(words(it), a.warn) }
    }
    Buttons {
        if (a.actions.isEmpty()) Act(stringResource(R.string.files_close), "ask_close") { onAnswer(null) } else Cancel(onAnswer)
        a.actions.forEach { x -> Act(words(x.label), "ask_${x.value}", danger = x.danger, strong = x.primary) { onAnswer(x.value) } }
    }
}

/** A field for a name: no suggestions, nothing learned, not part of a saved state. */
@Composable
private fun NameField(state: TextFieldState, label: String?, fault: String?, onDone: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    OutlinedTextField(
        state = state, lineLimits = TextFieldLineLimits.SingleLine, isError = fault != null, label = label?.let { { Text(it) } }, supportingText = fault?.let { { Text(it) } },
        shape = RoundedCornerShape(14.dp), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done), onKeyboardAction = { onDone() },
        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("ask_field"),
    )
}

@Composable
private fun ColumnScope.Name(a: FilesAsk.Name, onAnswer: (Any?) -> Unit) {
    // selected up to its ending
    val v = remember { TextFieldState(a.value, TextRange(0, a.value.lastIndexOf('.').takeIf { it > 0 } ?: a.value.length)) }
    var tried by remember { mutableStateOf(false) }
    val text = v.text.toString()
    val fault = FilesKit.nameFault(text)
    val go = {
        tried = true
        val now = v.text.toString()
        if (FilesKit.nameFault(now) == null) onAnswer(now)
    }
    Title(words(a.title))
    NameField(v, stringResource(R.string.files_name), fault?.takeIf { tried || text.isNotEmpty() }?.let { stringResource(FilesText.name(it)) }, go)
    Buttons {
        Cancel(onAnswer)
        Act(words(a.label), "ask_ok", strong = true, onClick = go)
    }
}

@Composable
private fun ColumnScope.TypeName(a: FilesAsk.TypeName, onAnswer: (Any?) -> Unit) {
    val v = remember { TextFieldState() }
    val ok = v.text.toString() == a.name
    val go = { if (v.text.toString() == a.name) onAnswer(a.name) }
    Title(words(a.title))
    Body {
        Line(stringResource(R.string.files_system_text, a.name), warn = true)
        Line(stringResource(R.string.files_system_type))
        NameField(v, null, null, go)
    }
    Buttons {
        Cancel(onAnswer)
        Act(words(a.label), "ask_ok", danger = true, enabled = ok, onClick = go)
    }
}

@Composable
private fun ColumnScope.Delete(a: FilesAsk.Delete, onAnswer: (Any?) -> Unit) {
    var forever by remember { mutableStateOf(false) }
    Title(words(a.title))
    Body {
        Names(a.names)
        Line(
            when {
                forever -> stringResource(R.string.files_forever_text)
                a.whose != null -> stringResource(R.string.files_del_text_of, FilesKit.shown(a.whose))
                else -> stringResource(R.string.files_del_text)
            },
            warn = forever,
        )
        if (a.mayForever) Tick(stringResource(R.string.files_del_forever), forever) { forever = it }
    }
    Buttons {
        Cancel(onAnswer)
        Act(stringResource(R.string.files_delete), "ask_ok", danger = true) { onAnswer(forever) }
    }
}

@Composable
private fun ColumnScope.Taken(a: FilesAsk.Taken, onAnswer: (Any?) -> Unit) {
    var all by remember { mutableStateOf(false) }
    Title(stringResource(R.string.files_taken_title, a.name))
    Line(stringResource(R.string.files_taken_text))
    if (a.many) Tick(stringResource(R.string.files_taken_all), all) { all = it }
    Buttons {
        Act(stringResource(R.string.files_taken_skip), "ask_skip") { onAnswer(TakenAnswer("skip", all)) }
        Act(stringResource(R.string.files_taken_replace), "ask_replace") { onAnswer(TakenAnswer("replace", all)) }
        Act(stringResource(R.string.files_taken_both), "ask_both", strong = true) { onAnswer(TakenAnswer("both", all)) }
    }
}

/**
 * The sudo password: only in this field and only until it is sent. The window cannot be photographed, no password app may
 * fill or keep it, and the field is not part of any saved state (a plain [remember], not `rememberTextFieldState`).
 */
@Composable
private fun ColumnScope.Password(a: FilesAsk.Password, onAnswer: (Any?) -> Unit) {
    val field = remember { TextFieldState() }
    val focus = remember { FocusRequester() }
    val view = LocalView.current
    DisposableEffect(view) {
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        (view.rootView ?: view).importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        onDispose {
            field.clearText()
            field.undoState.clearHistory()
        }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val go = {
        if (field.text.isNotEmpty()) {
            val v = CharArray(field.text.length) { field.text[it] }
            field.clearText()
            field.undoState.clearHistory()
            onAnswer(v)
        }
    }
    Title(stringResource(R.string.files_root_open))
    Body {
        Line(stringResource(R.string.files_root_ask, a.account))
        OutlinedSecureTextField(
            state = field, label = { Text(stringResource(R.string.files_root_password)) }, isError = a.wrong != null, shape = RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Go), onKeyboardAction = { go() },
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("ask_password"),
        )
        a.wrong?.let { Line(words(it), warn = true) }
        Line(stringResource(R.string.files_root_kept))
    }
    Buttons {
        Cancel(onAnswer)
        Act(stringResource(R.string.files_next), "ask_ok", strong = true, enabled = field.text.isNotEmpty(), onClick = go)
    }
}

@Composable
private fun ColumnScope.Whose(a: FilesAsk.Whose, onAnswer: (Any?) -> Unit) {
    var pick by remember { mutableStateOf("folder") }
    val kinds = listOfNotNull("folder" to stringResource(R.string.files_whose_folder, a.owner), "root" to "root", a.account?.let { "account" to it })
    Title(pluralStringResource(R.plurals.files_whose, a.n))
    Body {
        Line(stringResource(if (a.made) R.string.files_whose_new else R.string.files_whose_text, a.folder, a.owner))
        kinds.forEach { (k, label) ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).selectable(pick == k, role = Role.RadioButton) { pick = k }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(pick == k, onClick = null)
                Text(label, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    Buttons {
        Cancel(onAnswer)
        Act(stringResource(if (a.made) R.string.files_create else R.string.files_upload), "ask_ok", strong = true) { onAnswer(pick) }
    }
}

@Composable
private fun ColumnScope.Folder(a: FilesAsk.Folder, onAnswer: (Any?) -> Unit) {
    val b by a.browse.ui.collectAsStateWithLifecycle()
    val x = GateControlTheme.extraColors
    Title(words(a.title))
    Crumbs(b.crumbs) { a.browse.open(it) }
    Box(Modifier.weight(1f, fill = false).heightIn(min = 220.dp, max = 360.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(x.panel2)) {
        val fault = b.fault
        when {
            fault != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Line(words(fault), warn = true)
                if (b.dir != null) Act(stringResource(R.string.files_back), "ask_back") { a.browse.back() }
            }
            b.folders.isEmpty() && !b.loading -> Text(stringResource(R.string.files_no_folders), color = x.muted, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(20.dp))
            else -> LazyColumn {
                items(b.folders, key = { it.id }) { e ->
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { a.browse.into(e) }.heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GcIconSquare(size = 36.dp, background = x.accentBg) { Icon(GcIcons.Folder, contentDescription = null, tint = x.accentText, modifier = Modifier.size(18.dp)) }
                        Text(FilesKit.shown(e.name), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        if (b.loading) CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp), strokeWidth = 3.dp)
    }
    b.becomes?.takeIf { b.fault == null }?.let { Line(stringResource(R.string.files_paste_whose, it)) }
    Buttons {
        Cancel(onAnswer)
        Act(words(a.label), "ask_ok", strong = true, enabled = b.dir != null && !b.loading && b.fault == null) { onAnswer(b.dir) }
    }
}

// ─── Rights ───

/** Who may do what with one file or folder: three lines to tick, as numbers below for those who know them. */
@Composable
private fun ColumnScope.RightsDialog(a: FilesAsk.RightsOf, onAnswer: (Any?) -> Unit) {
    val r = a.rights
    val dir = r.type == "dir"
    val off = !r.mine || !a.write
    var mode by remember { mutableIntStateOf(r.mode) }
    var more by remember { mutableStateOf(r.mode > 511) }
    val x = GateControlTheme.extraColors
    fun flip(bit: Int) {
        mode = mode xor bit
    }
    Title(if (off) stringResource(R.string.files_rights_look) + ": " + a.entry.name else stringResource(R.string.files_rights_title, a.entry.name))
    Body {
        Line(stringResource(if (dir) R.string.files_rights_dir else R.string.files_rights_file))
        val cols = listOf(stringResource(R.string.files_rights_read), stringResource(R.string.files_rights_write), stringResource(if (dir) R.string.files_rights_enter else R.string.files_rights_run))
        Column(Modifier.clip(RoundedCornerShape(14.dp)).background(x.panel2).padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1.3f))
                cols.forEach { Text(it, style = MaterialTheme.typography.labelMedium, color = x.muted, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)) }
            }
            listOf(stringResource(R.string.files_rights_owner, r.owner) to 6, stringResource(R.string.files_rights_group, r.group) to 3, stringResource(R.string.files_rights_others) to 0).forEach { (who, shift) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(who, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.3f))
                    listOf(4, 2, 1).forEachIndexed { i, b ->
                        val bit = b shl shift
                        val desc = stringResource(R.string.files_rights_cell, who, cols[i])
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp).toggleable(mode and bit != 0, enabled = !off, role = Role.Checkbox) { flip(bit) }.semantics { contentDescription = desc }.testTag("right_$bit"),
                            contentAlignment = Alignment.Center,
                        ) { Checkbox(mode and bit != 0, onCheckedChange = null, enabled = !off) }
                    }
                }
            }
        }
        Text(stringResource(R.string.files_rights_code, mode.toString(8).padStart(3, '0')), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = com.gatecontrol.android.ui.theme.MonoFontFamily))
        if (!off || r.mode > 511) {
            if (!more) TextButton(onClick = { more = true }) { Text(stringResource(R.string.files_rights_more), color = x.accentText) }
            else {
                Text(stringResource(R.string.files_rights_more), style = MaterialTheme.typography.titleSmall)
                // without a meaning here: only shown when it is set
                if (!dir || r.mode and 2048 != 0) Tick(stringResource(R.string.files_rights_setuid, r.owner), mode and 2048 != 0, !off) { flip(2048) }
                Tick(stringResource(if (dir) R.string.files_rights_setgid_dir else R.string.files_rights_setgid, r.group), mode and 1024 != 0, !off) { flip(1024) }
                if (dir || r.mode and 512 != 0) Tick(stringResource(R.string.files_rights_sticky), mode and 512 != 0, !off) { flip(512) }
            }
        }
        val adds = mode and r.mode.inv() and 3072
        if (adds != 0) Line(stringResource(if (dir) R.string.files_rights_special_dir else R.string.files_rights_special, if (adds and 2048 != 0) r.owner else r.group), warn = true)
        when {
            !a.write -> Line(stringResource(R.string.files_read_only))
            !r.mine -> Line(stringResource(if (a.viaRoot) R.string.files_rights_not_mine_root else R.string.files_rights_not_mine, r.owner))
            dir -> Line(stringResource(R.string.files_rights_only_itself))
        }
    }
    Buttons {
        if (off) {
            Act(stringResource(R.string.files_close), "ask_close") { onAnswer(null) }
        } else {
            Cancel(onAnswer)
            Act(stringResource(R.string.files_rights_do), "ask_ok", danger = mode and r.mode.inv() and 3072 != 0, strong = true, enabled = mode != r.mode) { onAnswer(mode) }
        }
    }
}
