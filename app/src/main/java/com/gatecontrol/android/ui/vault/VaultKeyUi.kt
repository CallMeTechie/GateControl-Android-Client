package com.gatecontrol.android.ui.vault

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.R
import com.gatecontrol.android.drive.vault.DriveVaultCrypto
import com.gatecontrol.android.drive.vault.VaultKeyQuestion
import com.gatecontrol.android.drive.vault.VaultRotateQuestion
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.components.SecureScreenEffect
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.VaultCheck
import com.gatecontrol.android.vault.VaultRepository
import com.gatecontrol.android.vault.VaultView

/** Vaults whose new key a person has to look at, and vaults that need one: one line each, and the question behind it. */
@Composable
internal fun VaultKeyNotices(vaults: List<VaultView>, viewModel: VaultViewModel) {
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    vaults.filter { it.check != null }.forEach { v -> VaultKeyBar(v) { open = v.id } }
    val v = vaults.firstOrNull { it.id == open && it.check != null } ?: return
    val q = remember(v) { viewModel.keyQuestion(v.id) }
    VaultKeyDialog(v.name, q, onLater = { open = null }) { deny, changed ->
        viewModel.answerKey(v.id, q, deny) { ok -> if (ok) open = null else changed() }
    }
}

@Composable
internal fun VaultKeyBar(v: VaultView, onOpen: () -> Unit) = VaultKeyBar(v.name, v.check, v.denied, v.vault.personal, onOpen)

@Composable
private fun VaultKeyBar(name: String, check: VaultCheck?, denied: Boolean, personal: Boolean, onOpen: () -> Unit) {
    val (text, button) = when {
        check == VaultCheck.MEMBERS -> R.string.vault_key_bar_members to R.string.vault_key_bar_compare
        check == VaultCheck.EARLIER -> if (denied) R.string.vault_key_bar_back_denied to R.string.vault_key_bar_show else R.string.vault_key_bar_back to R.string.vault_key_bar_check
        denied -> R.string.vault_key_bar_denied to R.string.vault_key_bar_show
        personal -> R.string.vault_key_bar_own to R.string.vault_key_bar_check
        else -> R.string.vault_key_bar to R.string.vault_key_bar_check
    }
    GcBanner(tone = if (denied) GcTone.Error else GcTone.Warn, icon = GcIcons.Key) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(text, name), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            TextButton(onClick = onOpen, modifier = Modifier.align(Alignment.End)) { Text(stringResource(button)) }
        }
    }
}

/** [onAnswer]: deny (nobody made the key), and what to do when something else is asked by now. */
@Composable
internal fun VaultKeyDialog(name: String, q: VaultRepository.Question, onLater: () -> Unit, files: Boolean = false, onAnswer: (Boolean, () -> Unit) -> Unit) {
    val x = GateControlTheme.extraColors
    var sure by remember(q) { mutableStateOf(emptySet<Int>()) }
    var busy by remember(q) { mutableStateOf(false) }
    var changed by remember(q) { mutableStateOf(false) }
    val members = q.check == VaultCheck.MEMBERS
    val back = q.check == VaultCheck.EARLIER
    val wrong = q.own?.none == true
    val part = q.own?.takeIf { !it.all && !it.none }
    val asked = if (members) q.members.map { it.userId } else listOf(0)
    fun answer(deny: Boolean) {
        busy = true
        onAnswer(deny) { busy = false; changed = true }
    }
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(if (members) R.string.vault_key_members_title else if (q.own != null) R.string.vault_key_own_title else if (back) R.string.vault_key_back_title else R.string.vault_key_title, name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(if (members) R.string.vault_key_members_sub else if (q.own != null) R.string.vault_key_own_sub else if (back) (if (files) R.string.vault_key_files_back_sub else R.string.vault_key_back_sub) else R.string.vault_key_sub))
                if (members) {
                    q.members.forEach { m ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.vault_key_members_number, m.name), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            if (m.changed) Text(stringResource(R.string.vault_key_members_changed, m.name), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            VaultSafetyNumber(m.safetyNumber)
                            Sure(stringResource(R.string.vault_key_members_same, m.name), m.userId in sure) { sure = if (it) sure + m.userId else sure - m.userId }
                        }
                    }
                    Text(stringResource(R.string.vault_key_members_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
                } else {
                    if (wrong) GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.vault_key_own_not_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            Text(stringResource(R.string.vault_key_own_not_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                    } else if (part != null) {
                        GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(R.string.vault_key_own_part_title, part.titles.size, part.total), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                                Text(pluralStringResource(R.plurals.vault_key_own_part_rest, part.total - part.titles.size, part.total - part.titles.size) + " " + stringResource(R.string.vault_key_own_part_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                        // all of them: only so one sees whether something is missing
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = 200.dp).border(1.dp, x.border, RoundedCornerShape(12.dp)).verticalScroll(rememberScrollState()).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            part.titles.forEach { Text("•  $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface) }
                        }
                    } else {
                        Text(stringResource(if (q.own?.empty == true) R.string.vault_key_own_empty_title else if (q.own != null) R.string.vault_key_own_ask_title else if (back) R.string.vault_key_back_ask_title else R.string.vault_key_ask_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        Text(stringResource(if (q.own?.empty == true) R.string.vault_key_own_empty_text else if (q.own != null) R.string.vault_key_own_ask_text else if (files) R.string.vault_key_files_ask_text else R.string.vault_key_ask_text))
                    }
                    if (back) Text(stringResource(if (files) R.string.vault_key_files_back_after else R.string.vault_key_back_after))
                    if (!wrong) Sure(stringResource(if (q.own?.empty == true) R.string.vault_key_own_empty_sure else if (part != null) R.string.vault_key_own_part_sure else if (q.own != null) R.string.vault_key_own_sure else if (back) R.string.vault_key_back_sure else R.string.vault_key_sure), 0 in sure) { sure = if (it) setOf(0) else emptySet() }
                }
                if (changed) Text(stringResource(R.string.vault_key_changed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!wrong) GcPrimaryButton(stringResource(if (members) R.string.vault_key_members_ok else R.string.vault_key_ok), onClick = { answer(false) }, enabled = !busy && !changed && sure.containsAll(asked), loading = busy)
                if (!members && q.own == null && !q.denied) GcOutlineButton(stringResource(R.string.vault_key_nobody), onClick = { answer(true) }, enabled = !busy && !changed, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = onLater) { Text(stringResource(R.string.vault_key_later)) }
            }
        },
    )
}

@Composable
private fun Sure(text: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!on) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(on, onCheckedChange = null)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** The same question for a vault folder (Drive) or a Tresor notebook: the line, and the dialog behind it. */
@Composable
internal fun FilesKeyNotice(name: String, q: VaultKeyQuestion?, modifier: Modifier = Modifier, onAnswer: (VaultKeyQuestion, Boolean, (Boolean) -> Unit) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    if (q == null) return
    Box(modifier) { VaultKeyBar(name, q.check, q.denied, false) { open = true } }
    if (!open) return
    // what was asked about stays in the window: is it another key by now, the answer says so
    val asked = remember { q }
    VaultKeyDialog(name, VaultRepository.Question(asked.check, asked.code, asked.denied), onLater = { open = false }, files = true) { deny, changed ->
        onAnswer(asked, deny) { ok -> if (ok) open = false else changed() }
    }
}

/** What is ticked and typed before a new key ([VaultDevicesDialog]). */
internal class DevicesAnswer(val q: VaultRotateQuestion) {
    val numbers = q.devices.associate { d -> d.deviceId to runCatching { DriveVaultCrypto.safetyNumber(DriveVaultCrypto.unb64u(d.publicKey)) }.getOrNull() }
    var same by mutableStateOf(emptySet<String>())
    var typed by mutableStateOf("")
    var fresh by mutableStateOf(false)
    private val recovery = q.recoveryPub != null
    val ready get() = q.devices.all { it.deviceId in same && numbers[it.deviceId] != null } && (!recovery || fresh || typed.length >= 40)
    fun compared(): Map<String, String> = numbers.mapNotNull { (k, v) -> if (v != null && k in same) k to v else null }.toMap()
    fun key(): String? = typed.takeIf { recovery && !fresh }
    fun newKey(): Boolean = recovery && fresh
}

/**
 * Before a vault folder or Tresor gets a new key: the numbers of the devices not compared here yet, and its recovery key, typed
 * once (or a new one). [onOk]: device → compared number, the typed recovery key, and whether a new one is made.
 */
@Composable
internal fun VaultDevicesDialog(
    name: String,
    q: VaultRotateQuestion,
    notes: Boolean,
    busy: Boolean,
    wrongRecovery: Boolean,
    onDismiss: () -> Unit,
    onOk: (Map<String, String>, String?, Boolean) -> Unit,
) {
    val a = remember(q) { DevicesAnswer(q) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_key_devices_title)) },
        text = {
            // the recovery key is typed here
            SecureScreenEffect()
            VaultDevicesBody(name, a, notes, wrongRecovery)
        },
        confirmButton = { VaultDevicesButtons(a, busy, onDismiss, onOk) },
    )
}

@Composable
internal fun VaultDevicesBody(name: String, a: DevicesAnswer, notes: Boolean, wrongRecovery: Boolean) {
    val x = GateControlTheme.extraColors
    val devices = a.q.devices
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(if (notes) R.string.vault_key_devices_sub_notes else R.string.vault_key_devices_sub, name) + if (devices.isEmpty()) "" else " " + stringResource(R.string.vault_key_devices_ask))
        devices.forEach { d ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(d.name ?: stringResource(R.string.vault_key_devices_unnamed), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                VaultSafetyNumber(a.numbers[d.deviceId] ?: "?")
                Sure(stringResource(R.string.vault_key_devices_same), d.deviceId in a.same) { a.same = if (it) a.same + d.deviceId else a.same - d.deviceId }
            }
        }
        if (devices.isNotEmpty()) {
            Text(stringResource(if (notes) R.string.vault_key_devices_where_notes else R.string.vault_key_devices_where), style = MaterialTheme.typography.bodySmall, color = x.muted)
        }
        if (a.q.recoveryPub != null) {
            if (a.fresh) {
                Text(stringResource(R.string.vault_key_devices_recovery), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(R.string.vault_key_devices_fresh_hint))
                TextButton(onClick = { a.fresh = false }) { Text(stringResource(R.string.vault_key_devices_keep)) }
            } else {
                GcTextField(
                    a.typed, { a.typed = it.take(80) }, stringResource(R.string.vault_key_devices_recovery), mono = true,
                    hint = stringResource(R.string.vault_key_devices_recovery_hint),
                    error = if (wrongRecovery) stringResource(R.string.drive_code_recovery_key) else null,
                )
                TextButton(onClick = { a.fresh = true }) { Text(stringResource(R.string.vault_key_devices_fresh)) }
            }
        }
    }
}

@Composable
internal fun VaultDevicesButtons(a: DevicesAnswer, busy: Boolean, onDismiss: () -> Unit, onOk: (Map<String, String>, String?, Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        GcPrimaryButton(stringResource(R.string.vault_key_devices_ok), onClick = { onOk(a.compared(), a.key(), a.newKey()) }, enabled = a.ready && !busy, loading = busy)
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_key_later)) }
    }
}

/** Waiting changes nothing opens any more ([ids]): said once, and given up only when the person confirms that. */
@Composable
internal fun VaultStuckNotice(ids: Set<String>, onDrop: (Set<String>) -> Unit) {
    var asked by remember { mutableStateOf<Set<String>?>(null) }
    if (ids.isNotEmpty()) {
        GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) {
            Column(Modifier.weight(1f)) {
                Text(pluralStringResource(R.plurals.vault_stuck, ids.size, ids.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = { asked = ids }, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.vault_stuck_drop)) }
            }
        }
    }
    asked?.let { which ->
        AlertDialog(
            onDismissRequest = { asked = null },
            title = { Text(pluralStringResource(R.plurals.vault_stuck_title, which.size, which.size)) },
            text = { Text(pluralStringResource(R.plurals.vault_stuck_text, which.size)) },
            confirmButton = { TextButton(onClick = { asked = null; onDrop(which) }) { Text(stringResource(R.string.vault_stuck_drop), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { asked = null }) { Text(stringResource(R.string.vault_stuck_keep)) } },
        )
    }
}
