package com.gatecontrol.android.ui.remotefiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.R
import com.gatecontrol.android.remotefiles.FEntry
import com.gatecontrol.android.remotefiles.FilesKit
import com.gatecontrol.android.remotefiles.FilesService
import com.gatecontrol.android.remotefiles.FilesSession
import com.gatecontrol.android.remotefiles.FilesState
import com.gatecontrol.android.remotefiles.TransferUi
import com.gatecontrol.android.remotefiles.Words
import com.gatecontrol.android.ui.components.GcIconButton
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcMoreRow
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.theme.GateControlTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilesSheet(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface,
        scrimColor = GateControlTheme.extraColors.scrim, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) { Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 12.dp), content = content) }
}

@Composable
private fun SheetTitle(title: String, sub: String? = null) {
    Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (!sub.isNullOrEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** The plus: from the phone, or something new. */
@Composable
internal fun AddSheet(s: FilesState, session: FilesSession, host: FilesHost, onClose: () -> Unit) = FilesSheet(onClose) { AddContent(s, session, host, onClose) }

@Composable
internal fun ColumnScope.AddContent(s: FilesState, session: FilesSession, host: FilesHost, onClose: () -> Unit) {
    fun then(run: () -> Unit): () -> Unit = {
        onClose()
        run()
    }
    SheetTitle(stringResource(R.string.files_add_title, if (s.folderName == "/") stringResource(R.string.files_server_root) else s.folderName))
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
        GcMoreRow(GcIcons.Upload, stringResource(R.string.files_add_files), stringResource(R.string.files_add_files_sub), onClick = then(host.pickFiles))
        GcMoreRow(GcIcons.Photo, stringResource(R.string.files_add_photos), stringResource(R.string.files_add_photos_sub), onClick = then(host.pickPhotos))
        GcMoreRow(GcIcons.FolderMove, stringResource(R.string.files_upload_folder), onClick = then(host.pickFolder))
        GcMoreRow(GcIcons.FolderPlus, stringResource(R.string.files_new_folder), onClick = then(session::newFolder))
        GcMoreRow(GcIcons.File, stringResource(R.string.files_new_file), onClick = then(session.viewer::newFile))
    }
}

/** The three dots and „Mehr“: what goes with one entry or with several. */
@Composable
internal fun MoreSheet(s: FilesState, list: List<FEntry>, session: FilesSession, host: FilesHost, onClose: () -> Unit) = FilesSheet(onClose) { MoreContent(s, list, session, host, onClose) }

@Composable
internal fun ColumnScope.MoreContent(s: FilesState, list: List<FEntry>, session: FilesSession, host: FilesHost, onClose: () -> Unit) {
    val one = list.singleOrNull()
    fun then(run: () -> Unit): () -> Unit = {
        onClose()
        run()
    }
    if (one != null) SheetTitle(FilesKit.shown(one.name), entryLine(one, s.root)) else SheetTitle(pluralStringResource(R.plurals.files_picked, list.size, FilesKit.count(list.size, locale())))
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
        if (one != null) {
            if (one.isFolder) GcMoreRow(GcIcons.Folder, stringResource(R.string.files_open), onClick = then { session.enter(one) })
            one.dir?.let { d -> GcMoreRow(GcIcons.Folder, stringResource(R.string.files_find_place), onClick = then { session.openFolder(d) }) }
            if (one.maybeText) GcMoreRow(GcIcons.Note, stringResource(if (s.write) R.string.files_text_edit else R.string.files_text_view), onClick = then { session.viewer.text(one) })
            if (one.maybePicture) GcMoreRow(GcIcons.Photo, stringResource(R.string.files_text_view), onClick = then { session.viewer.picture(one) })
        }
        if (one == null || one.isFile || one.isFolder) {
            GcMoreRow(GcIcons.Download, stringResource(if (one?.isFile == true) R.string.files_to_phone else R.string.files_to_phone_zip), onClick = then { session.transfers.download(list) })
        }
        if (s.write) {
            GcMoreRow(GcIcons.Copy, stringResource(R.string.files_copy_to), onClick = then { session.paste(list, false) })
            GcMoreRow(GcIcons.FolderMove, stringResource(R.string.files_move_to), onClick = then { session.paste(list, true) })
            if (one != null) GcMoreRow(GcIcons.Edit, stringResource(R.string.files_rename), onClick = then { session.rename(one) })
        }
        if (one != null && (one.type == "file" || one.type == "dir")) GcMoreRow(GcIcons.Lock, stringResource(if (s.write) R.string.files_rights else R.string.files_rights_look), onClick = then { session.rights(one) })
        if (s.terminal && list.size <= 100) GcMoreRow(GcIcons.Terminal, pluralStringResource(R.plurals.files_path_insert, list.size, FilesKit.count(list.size, locale())), onClick = then { host.insert(list) })
        if (s.write) {
            GcRowDivider(Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            GcMoreRow(GcIcons.Trash, stringResource(R.string.files_delete), tint = MaterialTheme.colorScheme.error, onClick = then { session.remove(list) })
        }
    }
}

/** Each transfer with its own bar. */
@Composable
internal fun TransferSheet(s: FilesState, session: FilesSession, host: FilesHost, onClose: () -> Unit) = FilesSheet(onClose) { TransferContent(s, session, host) }

@Composable
internal fun ColumnScope.TransferContent(s: FilesState, session: FilesSession, host: FilesHost) {
    val run = s.transfers.filter { it.active }
    val title = FilesService.summary(run).map { words(it) }.joinToString(" · ").ifEmpty { stringResource(R.string.files_transfers) }
    SheetTitle(title)
    LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 460.dp)) {
        items(s.transfers.take(100), key = { it.id }) { t -> TransferRow(t, session.transfers.pasteNames[t.id], { session.transfers.stop(t.id) }, host.share) }
        if (s.transfers.size > 100) item {
            val more = s.transfers.size - 100
            Text(pluralStringResource(R.plurals.files_and_more, more, FilesKit.count(more, locale())), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 24.dp))
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) {
        if (s.transfers.any { it.saved != null }) TextButton(onClick = host.showDownloads) { Text(stringResource(R.string.files_down_show)) }
        if (run.isNotEmpty()) TextButton(onClick = session.transfers::stopAll) { Text(stringResource(R.string.files_up_stop_all)) }
        else if (s.transfers.isNotEmpty()) TextButton(onClick = session.transfers::clear) { Text(stringResource(R.string.files_transfers_clear)) }
    }
}

@Composable
private fun TransferRow(t: TransferUi, pasting: Words?, onStop: () -> Unit, onShare: (TransferUi) -> Unit) {
    val x = GateControlTheme.extraColors
    val name = pasting?.let { words(it) } ?: FilesKit.shown(t.name)
    val share = when {
        t.state == TransferUi.State.DONE -> 1f
        (t.size ?: 0) > 0 -> (t.done.toFloat() / t.size!!).coerceIn(0f, 1f)
        else -> 0f
    }
    val says = when (t.state) {
        TransferUi.State.WAIT -> stringResource(R.string.files_up_wait)
        TransferUi.State.STOPPED -> stringResource(R.string.files_up_stopped)
        TransferUi.State.FAILED -> ""
        TransferUi.State.DONE -> stringResource(if (t.kind == TransferUi.Kind.DOWN) R.string.files_down_done else R.string.files_up_done)
        TransferUi.State.RUN -> when {
            t.note != null -> words(t.note)
            t.size == null -> if (t.done > 0) FilesKit.size(t.done, locale()) else stringResource(R.string.files_down_prepare)
            else -> listOfNotNull("${(share * 100).toInt().coerceAtMost(99)} %", t.left?.let { left(it) }).joinToString(" · ")
        }
    }
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(says, style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1)
            when {
                t.active -> GcIconButton(GcIcons.Close, stringResource(R.string.files_up_stop, name), onStop, size = 40.dp, iconSize = 18.dp)
                t.saved != null -> GcIconButton(GcIcons.Share, stringResource(R.string.files_down_share), { onShare(t) }, size = 40.dp, iconSize = 18.dp, tint = x.accentText)
                else -> GcIconSpace(t)
            }
        }
        if (t.state == TransferUi.State.RUN && t.size == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 12.dp).height(4.dp), trackColor = x.panel2)
        else LinearProgressIndicator(
            progress = { share }, modifier = Modifier.fillMaxWidth().padding(end = 12.dp).height(4.dp), trackColor = x.panel2, drawStopIndicator = {},
            color = if (t.state == TransferUi.State.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        if (t.state == TransferUi.State.FAILED && t.note != null) Text(words(t.note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp, end = 12.dp))
    }
}

@Composable
private fun GcIconSpace(t: TransferUi) {
    val done = t.state == TransferUi.State.DONE
    Icon(if (done) GcIcons.Check else GcIcons.Minus, contentDescription = null, tint = if (done) GateControlTheme.extraColors.accentText else GateControlTheme.extraColors.faint, modifier = Modifier.padding(11.dp).height(18.dp))
}

@Composable
private fun left(sec: Int): String = if (sec < 90) stringResource(R.string.files_left_seconds, sec.coerceAtLeast(1).toString()) else stringResource(R.string.files_left_minutes, ((sec + 30) / 60).toString())
