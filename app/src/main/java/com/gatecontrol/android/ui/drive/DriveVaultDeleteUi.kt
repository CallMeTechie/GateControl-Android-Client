package com.gatecontrol.android.ui.drive

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.R
import com.gatecontrol.android.drive.DArea
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultBlocking
import com.gatecontrol.android.drive.DVaultSummary
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DriveLogic
import com.gatecontrol.android.drive.DriveSettings
import com.gatecontrol.android.drive.vault.DriveVaultDelete
import com.gatecontrol.android.drive.vault.DriveVaultDeleteLogic
import com.gatecontrol.android.drive.vault.DriveVaultSession
import com.gatecontrol.android.ui.components.DeviceAuthResult
import com.gatecontrol.android.ui.components.GcIconSquare
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcMoreRow
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.components.rememberGcDeviceAuth
import com.gatecontrol.android.ui.theme.GateControlTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

// ─── "Tresor löschen" (Drive 1.35, feature `vaultDelete`) ───────────

/**
 * "Tresor löschen …" from the menu's sheet or the vault's key menu: the server's summary (what goes, whom it touches),
 * the way of this phone (its device after unlocking as usual, the recovery key, or a manager's word), the name typed,
 * then at once and for good. Folders of "Nur auf diesem Gerät" stop it ("Noch nicht möglich").
 */
@HiltViewModel
class DriveVaultDeleteViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val delete: DriveVaultDelete,
    private val session: DriveVaultSession,
    private val settings: DriveSettings,
    val live: DriveLive,
) : ViewModel() {

    /** A folder of "Nur auf diesem Gerät" in the way: its name (when readable here) and the device it lies on. */
    data class BlockedFolder(val nodeId: Long, val parentId: Long?, val name: String?, val device: String?, val here: Boolean)

    sealed class Step {
        data object Loading : Step()
        /** The way of this device, the vault locked: the person confirms (as when opening it), then it opens. */
        data class Unlock(val vault: DVault, val summary: DVaultSummary) : Step()
        /** The question: [word] to type (the name, or „LÖSCHEN“), for the recovery way also the key. */
        data class Confirm(
            val vault: DVault,
            val summary: DVaultSummary,
            val way: String,
            val name: String?,
            val word: String,
            val typed: String = "",
            val recovery: String = "",
            val sending: Boolean = false,
            /** A code for [vaultDeleteText]. */
            val error: String? = null,
        ) : Step() {
            val ready: Boolean get() = !sending && DriveVaultDeleteLogic.ready(way, typed, word, recovery)
        }
        /** "Noch nicht möglich": folders kept on one device only. */
        data class Blocked(val vault: DVault, val folders: List<BlockedFolder>) : Step()
        /** Not possible for this person, or the summary could not be loaded ([code] for [vaultDeleteText]). */
        data class Refused(val code: String) : Step()
    }

    /** The vault was deleted (here): its name for the message, or null. [gone]: it was gone already. */
    data class Done(val name: String?, val gone: Boolean = false)

    private val _step = MutableStateFlow<Step?>(null)
    val step: StateFlow<Step?> = _step.asStateFlow()

    private val _done = MutableStateFlow<Done?>(null)
    val done: StateFlow<Done?> = _done.asStateFlow()

    private var job: Job? = null
    /** „LÖSCHEN“ in the language shown. */
    private var word = ""

    /** The phone has a screen lock: only then a vault opens (Drive 1.11). Replaced in the tests. */
    internal var secure: () -> Boolean = {
        context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure == true
    }

    /** "Tresor löschen …" chosen for [vault]; [word] is what a person without the key types („LÖSCHEN“). */
    fun start(vault: DVault, word: String) {
        if ((_step.value as? Step.Confirm)?.sending == true) return
        this.word = word
        job?.cancel()
        _step.value = Step.Loading
        job = viewModelScope.launch {
            val s = delete.summary(vault.id)
            if (s !is DResult.Ok) {
                val code = DriveVaultDeleteLogic.errorCode(s)
                if (code == DriveVaultDeleteLogic.ERR_GONE) delete.forget(vault.id)
                _step.value = Step.Refused(code)
                return@launch
            }
            val summary = s.value
            if (DriveVaultDeleteLogic.blocked(summary)) {
                _step.value = blocked(vault, summary.local)
                return@launch
            }
            val here = DVaultSummary.WAY_DEVICE in summary.ways && delete.approvedHere(vault)
            val way = DriveVaultDeleteLogic.way(summary, here, secure())
            when {
                way == null -> _step.value = Step.Refused(NOT_ALLOWED)
                way == DVaultSummary.WAY_DEVICE && !session.unlocked(vault.id) ->
                    // unlocked as usual: after the confirmation when the setting (or the device key) wants it
                    if (settings.current.vaultBiometric || session.deviceKeyNeedsAuth()) _step.value = Step.Unlock(vault, summary) else open(vault, summary)
                else -> confirm(vault, summary, way)
            }
        }
    }

    /** The person confirmed (fingerprint, face or PIN): the vault opens, its name is the word to type. */
    fun unlocked() {
        val u = _step.value as? Step.Unlock ?: return
        job?.cancel()
        _step.value = Step.Loading
        job = viewModelScope.launch {
            session.protectDeviceKey(settings.current.vaultBiometric)
            open(u.vault, u.summary)
        }
    }

    private suspend fun open(vault: DVault, summary: DVaultSummary) {
        session.allow(vault.id)
        val r = session.open(vault)
        if (r is DResult.Ok && r.value == DriveVaultSession.Access.Open) {
            confirm(vault, summary, DVaultSummary.WAY_DEVICE)
            return
        }
        // not opened here: another way of the person (a manager's, the recovery key), else the reason
        val other = DriveVaultDeleteLogic.way(summary, approvedHere = false, canUnlock = false)
        _step.value = if (other != null) confirmStep(vault, summary, other) else Step.Refused((r as? DResult.Failed)?.code ?: NOT_ALLOWED)
    }

    private fun confirm(vault: DVault, summary: DVaultSummary, way: String) {
        _step.value = confirmStep(vault, summary, way)
    }

    private fun confirmStep(vault: DVault, summary: DVaultSummary, way: String): Step.Confirm {
        val name = if (DriveVaultDeleteLogic.byName(way)) session.nameOf(vault) else null
        return Step.Confirm(vault, summary, way, name, DriveVaultDeleteLogic.confirmWord(way, name, word))
    }

    fun type(text: String) {
        val c = _step.value as? Step.Confirm ?: return
        if (!c.sending) _step.value = c.copy(typed = text.take(300), error = null)
    }

    fun typeRecovery(text: String) {
        val c = _step.value as? Step.Confirm ?: return
        if (!c.sending) _step.value = c.copy(recovery = text.take(120), error = null)
    }

    /** Sending reads the device key: the person confirms first when it is behind the confirmation. */
    fun needsAuthToSend(): Boolean = (_step.value as? Step.Confirm)?.way == DVaultSummary.WAY_DEVICE && session.deviceKeyNeedsAuth()

    /** "Endgültig löschen". */
    fun send() {
        val c = _step.value as? Step.Confirm ?: return
        if (!c.ready) return
        _step.value = c.copy(sending = true, error = null)
        job = viewModelScope.launch {
            when (val o = delete.delete(c.vault, c.way, c.recovery.takeIf { c.way == DVaultSummary.WAY_RECOVERY })) {
                is DriveVaultDelete.Outcome.Deleted -> {
                    _step.value = null
                    _done.value = Done(c.name)
                }
                is DriveVaultDelete.Outcome.Blocked -> _step.value = blocked(c.vault, o.folders)
                is DriveVaultDelete.Outcome.Failed -> if (o.code == DriveVaultDeleteLogic.ERR_GONE) {
                    _step.value = null
                    _done.value = Done(c.name, gone = true)
                } else {
                    _step.value = c.copy(sending = false, error = o.code)
                }
            }
        }
    }

    /** The dialog closes (not while the delete is under way: its outcome still comes). */
    fun dismiss() {
        if ((_step.value as? Step.Confirm)?.sending == true) return
        job?.cancel()
        _step.value = null
    }

    fun doneShown() {
        _done.value = null
    }

    private fun blocked(vault: DVault, folders: List<DVaultBlocking>): Step.Blocked {
        val me = runCatching { session.deviceId() }.getOrNull()
        return Step.Blocked(vault, folders.map { f ->
            BlockedFolder(f.nodeId, f.parentId, session.nameOfCipherOrNull(vault.id, f.nameCipher), f.deviceName, here = me != null && f.deviceId == me)
        })
    }

    companion object {
        const val NOT_ALLOWED = "vault_delete_not_allowed"
    }
}

/** A code of "Tresor löschen" as a sentence (null: not one of them). */
internal fun vaultDeleteText(context: Context, code: String): String? = when (code) {
    DriveVaultDeleteViewModel.NOT_ALLOWED -> context.getString(R.string.drive_vault_delete_not_allowed)
    DriveVaultDeleteLogic.ERR_DEVICE -> context.getString(R.string.drive_vault_delete_err_device)
    DriveVaultDeleteLogic.ERR_PROOF -> context.getString(R.string.drive_vault_delete_err_proof)
    DriveVaultDeleteLogic.ERR_RECOVERY -> context.getString(R.string.drive_vault_delete_err_recovery)
    DriveVaultDeleteLogic.ERR_MANAGE -> context.getString(R.string.drive_vault_delete_err_manage)
    DriveVaultDeleteLogic.ERR_FORBIDDEN -> context.getString(R.string.drive_vault_delete_err_forbidden)
    DriveVaultDeleteLogic.ERR_GONE -> context.getString(R.string.drive_vault_delete_err_gone)
    DriveVaultDeleteLogic.ERR_CONFIRM -> context.getString(R.string.drive_vault_delete_err_confirm)
    DriveVaultSession.CODE_AUTH -> context.getString(R.string.drive_vault_delete_err_auth)
    else -> null
}

private fun deleteText(context: Context, code: String): String = vaultDeleteText(context, code) ?: driveText(context, code)

/**
 * The dialogs of "Tresor löschen" for [viewModel]'s step: asks for the confirmation before the vault opens and before
 * the device's proof, says when it is done. [onFolders]: "Zu den Ordnern" (vault id, folder to show).
 */
@Composable
internal fun VaultDeleteHost(viewModel: DriveVaultDeleteViewModel, onFolders: (String, Long) -> Unit) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val done by viewModel.done.collectAsStateWithLifecycle()
    val me by viewModel.live.me.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val auth = rememberGcDeviceAuth()
    val openTitle = stringResource(R.string.drive_vault_gate_prompt)
    val proofTitle = stringResource(R.string.drive_vault_local_auth)
    val resources = LocalResources.current
    val goneText = stringResource(R.string.drive_vault_deleted_elsewhere)
    val plainText = stringResource(R.string.drive_vault_deleted_plain)
    LaunchedEffect(done) {
        val d = done ?: return@LaunchedEffect
        val text = when {
            d.gone -> goneText
            d.name != null -> resources.getString(R.string.drive_vault_deleted, d.name)
            else -> plainText
        }
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        viewModel.doneShown()
    }
    when (val s = step) {
        null -> Unit
        DriveVaultDeleteViewModel.Step.Loading -> VaultDeleteLoadingDialog(onDismiss = viewModel::dismiss)
        is DriveVaultDeleteViewModel.Step.Unlock -> LaunchedEffect(s) {
            if (auth.available()) {
                auth.authenticate(openTitle, null) { r -> if (r == DeviceAuthResult.SUCCESS) viewModel.unlocked() else viewModel.dismiss() }
            } else {
                viewModel.unlocked()
            }
        }
        is DriveVaultDeleteViewModel.Step.Confirm -> VaultDeleteDialog(
            step = s,
            area = me?.areas?.firstOrNull { it.id == s.summary.areaId },
            onType = viewModel::type,
            onRecovery = viewModel::typeRecovery,
            onSend = {
                if (viewModel.needsAuthToSend() && auth.available()) {
                    auth.authenticate(proofTitle, null) { r -> if (r == DeviceAuthResult.SUCCESS) viewModel.send() }
                } else {
                    viewModel.send()
                }
            },
            onDismiss = viewModel::dismiss,
        )
        is DriveVaultDeleteViewModel.Step.Blocked -> VaultDeleteBlockedDialog(
            folders = s.folders,
            onFolders = {
                viewModel.dismiss()
                onFolders(s.vault.id, s.folders.singleOrNull()?.parentId ?: s.vault.nodeId)
            },
            onDismiss = viewModel::dismiss,
        )
        is DriveVaultDeleteViewModel.Step.Refused -> VaultDeleteRefusedDialog(deleteText(context, s.code), onDismiss = viewModel::dismiss)
    }
}

@Composable
internal fun VaultDeleteLoadingDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.drive_vault_delete_title_locked)) },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.drive_vault_delete_loading))
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.drive_cancel)) } },
    )
}

/** Whose the vault is, as the dialog's second line: private, nobody's any more, or shared with how many people. */
@Composable
private fun vaultDeleteScope(s: DVaultSummary, area: DArea?): String = when {
    s.keyless -> stringResource(R.string.drive_vault_delete_keyless)
    s.scope == "mine" -> stringResource(R.string.drive_vault_delete_private)
    else -> {
        val whose = when (s.scope) {
            "family" -> stringResource(R.string.drive_vault_whose_family)
            "team" -> area?.label?.let { stringResource(R.string.drive_vault_whose_team, it) }
            else -> area?.label
        }
        listOfNotNull(whose, pluralStringResource(R.plurals.drive_vault_delete_people, s.people, s.people)).joinToString(" · ")
    }
}

/**
 * The question (draft pictures 2 and 3, without a trash): the numbers, whom it touches, what it means — at once and for
 * good —, the name (or „LÖSCHEN“) typed, for the recovery way the key. "Endgültig löschen" works only once it fits.
 */
@Composable
internal fun VaultDeleteDialog(
    step: DriveVaultDeleteViewModel.Step.Confirm,
    area: DArea?,
    onType: (String) -> Unit,
    onRecovery: (String) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    val byName = DriveVaultDeleteLogic.byName(step.way) && step.name != null
    AlertDialog(
        onDismissRequest = { if (!step.sending) onDismiss() },
        icon = {
            GcIconSquare(size = 48.dp, background = MaterialTheme.colorScheme.error.copy(alpha = 0.12f)) {
                Icon(GcIcons.Trash, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(24.dp))
            }
        },
        title = {
            Text(
                if (byName) stringResource(R.string.drive_vault_delete_title, step.name!!) else stringResource(R.string.drive_vault_delete_title_locked),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                VaultDeleteContent(step, area, byName, onType, onRecovery)
            }
        },
        confirmButton = { VaultDeleteGoButton(step, onSend) },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !step.sending) { Text(stringResource(R.string.drive_cancel)) } },
    )
}

/** The question's body: the numbers, whom it touches, what it means, the fields (its own part for the UI tests). */
@Composable
internal fun VaultDeleteContent(
    step: DriveVaultDeleteViewModel.Step.Confirm,
    area: DArea?,
    byName: Boolean,
    onType: (String) -> Unit,
    onRecovery: (String) -> Unit,
) {
    val x = GateControlTheme.extraColors
    val context = LocalContext.current
    val s = step.summary
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(x.panel2).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            pluralStringResource(R.plurals.drive_vault_delete_files, s.files, s.files) + " · " + DriveLogic.size(s.bytes),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(vaultDeleteScope(s, area), style = MaterialTheme.typography.bodySmall, color = x.muted)
    }
    val text = when {
        step.way == DVaultSummary.WAY_MANAGE && s.keyless -> R.string.drive_vault_delete_text_keyless
        // Drive 1.37: a manager also while devices are approved
        step.way == DVaultSummary.WAY_MANAGE -> R.string.drive_vault_delete_text_manage
        s.scope == "mine" -> R.string.drive_vault_delete_text
        else -> R.string.drive_vault_delete_text_shared
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(GcIcons.Alert, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp).padding(top = 2.dp))
        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
    if (!s.keyless) Text(stringResource(R.string.drive_vault_delete_offline), style = MaterialTheme.typography.bodyMedium, color = x.muted)
    // Drive 1.37: one approved device of the person is enough — this phone need not be one
    if (step.way == DVaultSummary.WAY_MEMBER) Text(stringResource(R.string.drive_vault_delete_member_text), style = MaterialTheme.typography.bodyMedium, color = x.muted)
    if (step.way == DVaultSummary.WAY_RECOVERY) {
        Text(stringResource(R.string.drive_vault_delete_recovery_text), style = MaterialTheme.typography.bodyMedium, color = x.muted)
        GcTextField(
            value = step.recovery,
            onValueChange = onRecovery,
            label = stringResource(R.string.drive_vault_recovery_title),
            hint = stringResource(R.string.drive_vault_recover_hint),
            mono = true,
            enabled = !step.sending,
            modifier = Modifier.testTag("vault-delete-recovery"),
        )
    }
    GcTextField(
        value = step.typed,
        onValueChange = onType,
        label = if (byName) stringResource(R.string.drive_vault_delete_type_name) else stringResource(R.string.drive_vault_delete_type_word, step.word),
        placeholder = step.word,
        enabled = !step.sending,
        modifier = Modifier.testTag("vault-delete-name"),
    )
    step.error?.let { Text(deleteText(context, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
}

/** "Endgültig löschen" in red: only once the word (and for the recovery way the key) is typed. */
@Composable
internal fun VaultDeleteGoButton(step: DriveVaultDeleteViewModel.Step.Confirm, onSend: () -> Unit) {
    Button(
        onClick = onSend,
        enabled = step.ready,
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
    ) {
        if (step.sending) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onError)
        } else {
            Icon(GcIcons.Trash, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Text(stringResource(R.string.drive_vault_delete_go), modifier = Modifier.padding(start = 8.dp))
    }
}

/** "Noch nicht möglich" (draft picture 5): the folders kept on one device only and where they lie. */
@Composable
internal fun VaultDeleteBlockedDialog(folders: List<DriveVaultDeleteViewModel.BlockedFolder>, onFolders: () -> Unit, onDismiss: () -> Unit) {
    val x = GateControlTheme.extraColors
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            GcIconSquare(size = 48.dp, background = x.warnBg) { Icon(GcIcons.Alert, contentDescription = null, tint = x.warn, modifier = Modifier.size(24.dp)) }
        },
        title = { Text(stringResource(R.string.drive_vault_delete_blocked_title), textAlign = TextAlign.Center) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.drive_vault_delete_blocked_text), style = MaterialTheme.typography.bodyMedium)
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(x.panel2).padding(vertical = 4.dp)) {
                    folders.forEachIndexed { i, f ->
                        if (i > 0) GcRowDivider(Modifier.padding(horizontal = 12.dp))
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(GcIcons.Folder, contentDescription = null, tint = x.muted, modifier = Modifier.size(18.dp))
                            Text(
                                f.name ?: stringResource(R.string.drive_vault_delete_folder_locked),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Text(
                                if (f.here) stringResource(R.string.drive_vault_delete_on_this_device)
                                else stringResource(R.string.drive_vault_delete_on_device, f.device ?: stringResource(R.string.drive_vault_delete_device_unknown)),
                                style = MaterialTheme.typography.bodySmall,
                                color = x.muted,
                            )
                        }
                    }
                }
                Text(stringResource(R.string.drive_vault_delete_blocked_hint), style = MaterialTheme.typography.bodyMedium, color = x.muted)
            }
        },
        confirmButton = { TextButton(onClick = onFolders) { Text(stringResource(R.string.drive_vault_delete_blocked_go)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.drive_vault_local_close)) } },
    )
}

/** Not possible for this person (or not now): said plainly. */
@Composable
internal fun VaultDeleteRefusedDialog(text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.drive_vault_delete_title_locked)) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.drive_vault_local_close)) } },
    )
}

/**
 * A long press on a vault in the menu (draft picture 1): its name and whose it is, "Öffnen", "Sicherung exportieren"
 * (only while folders of it are kept on this phone) and — where Drive can — "Tresor löschen …" in red.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultActionsSheet(
    title: String,
    subtitle: String,
    onOpen: () -> Unit,
    onExport: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        VaultActionsContent(title, subtitle, onOpen, onExport, onDelete, onDismiss)
    }
}

@Composable
internal fun VaultActionsContent(
    title: String,
    subtitle: String,
    onOpen: () -> Unit,
    onExport: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val x = GateControlTheme.extraColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(bottom = 24.dp)) {
        Row(Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GcIconSquare(size = 36.dp, background = x.warnBg) { Icon(GcIcons.Lock, contentDescription = null, tint = x.warn, modifier = Modifier.size(18.dp)) }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, modifier = Modifier.semantics { heading() })
                if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = x.muted)
            }
        }
        GcMoreRow(icon = GcIcons.LockOpen, title = stringResource(R.string.drive_open)) { onDismiss(); onOpen() }
        if (onExport != null) {
            GcMoreRow(icon = GcIcons.Download, title = stringResource(R.string.drive_vault_local_export), description = stringResource(R.string.drive_vault_actions_export_desc)) {
                onDismiss()
                onExport()
            }
        }
        if (onDelete != null) {
            GcRowDivider(Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            Box {
                GcMoreRow(
                    icon = GcIcons.Trash,
                    title = stringResource(R.string.drive_vault_delete),
                    description = stringResource(R.string.drive_vault_delete_hint),
                    tint = MaterialTheme.colorScheme.error,
                ) { onDismiss(); onDelete() }
            }
        }
    }
}
