package com.gatecontrol.android.ui.vault

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.R
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultApiKey
import com.gatecontrol.android.vault.VaultEntryMerge
import com.gatecontrol.android.vault.VaultRepository
import com.gatecontrol.android.vault.VaultView

/** Shown as they are; any other part (password, secret, PIN …) and the further fields only on request. */
private val OPEN_PARTS = setOf(
    "title", "type", "fav", "notes", "urls", "apps", "tags", "match",
    "fields.username", "fields.email", "fields.ssid", "fields.security", "fields.name", "fields.phone", "fields.address", "fields.birthday",
    "fields.holder", "fields.expiry", "fields.service", "fields.environment", "fields.scopes", "fields.envName", "fields.expires", "fields.created",
)

private val LABELS = mapOf(
    "title" to R.string.vault_field_title, "type" to R.string.vault_changed_type, "fav" to R.string.vault_changed_fav, "notes" to R.string.vault_field_notes,
    "urls" to R.string.vault_field_url, "apps" to R.string.vault_field_app, "tags" to R.string.vault_tags_field, "custom" to R.string.vault_custom_fields,
    "match" to R.string.vault_field_match, "backup" to R.string.vault_changed_backup,
    "fields.username" to R.string.vault_field_username, "fields.password" to R.string.vault_field_password, "fields.totp" to R.string.vault_field_totp,
    "fields.holder" to R.string.vault_field_holder, "fields.number" to R.string.vault_field_number, "fields.expiry" to R.string.vault_field_expiry,
    "fields.cvc" to R.string.vault_field_cvc, "fields.pin" to R.string.vault_field_pin, "fields.ssid" to R.string.vault_field_ssid,
    "fields.security" to R.string.vault_field_security, "fields.hidden" to R.string.vault_field_hidden, "fields.name" to R.string.vault_field_name,
    "fields.email" to R.string.vault_field_email, "fields.phone" to R.string.vault_field_phone, "fields.address" to R.string.vault_field_address,
    "fields.birthday" to R.string.vault_field_birthday, "fields.service" to R.string.vault_ak_service, "fields.secret" to R.string.vault_ak_secret,
    "fields.keyId" to R.string.vault_ak_key_id, "fields.environment" to R.string.vault_ak_environment, "fields.scopes" to R.string.vault_ak_scopes,
    "fields.envName" to R.string.vault_ak_env_name, "fields.expires" to R.string.vault_ak_expires, "fields.created" to R.string.vault_ak_created,
)

private val TYPES = mapOf(
    "login" to R.string.vault_type_login, "totp" to R.string.vault_type_totp, "note" to R.string.vault_type_note, "card" to R.string.vault_type_card,
    "wifi" to R.string.vault_type_wifi, "identity" to R.string.vault_type_identity, VaultApiKey.TYPE to R.string.vault_type_apikey,
)

/** The name of a part of an entry ([VaultEntryMerge]) as the forms call it. */
internal fun vaultPartLabel(context: Context, part: String): String = LABELS[part]?.let(context::getString) ?: part.removePrefix("fields.")

private fun partText(context: Context, part: String, d: EntryData): String = when (part) {
    "type" -> TYPES[d.type]?.let(context::getString) ?: d.type
    "fav" -> if (d.fav) context.getString(R.string.vault_field_on) else ""
    "match" -> context.getString(if (d.exactMatch) R.string.vault_match_exact else R.string.vault_match_domain)
    else -> VaultEntryMerge.text(part, d)
}

/** Who changed it: a member of its vault, this person on another device, or not known. */
internal fun vaultChangedBy(context: Context, now: Entry, vaults: List<VaultView>, me: Int?): String {
    val device = now.device.orEmpty()
    if (me != null && now.updatedBy == me) return if (device.isEmpty()) context.getString(R.string.vault_changed_some) else context.getString(R.string.vault_changed_own, device)
    val who = vaults.firstOrNull { it.id == now.vaultId }?.vault?.members?.firstOrNull { it.userId == now.updatedBy }?.name.orEmpty()
    return if (who.isEmpty()) context.getString(R.string.vault_changed_some) else context.getString(R.string.vault_changed_by, who)
}

/** „Inzwischen geändert“: nothing was saved yet, the person decides ([onKeep]; [onLater]: on with the form). */
@Composable
internal fun VaultChangedDialog(
    changed: VaultRepository.Save.Changed,
    mine: EntryData,
    who: String,
    onLater: () -> Unit,
    onKeep: (VaultRepository.Keep) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val x = GateControlTheme.extraColors
    var shown by remember { mutableStateOf(false) }
    val now = changed.now
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.vault_changed_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (now != null) who else stringResource(if (changed.trashed) R.string.vault_changed_trash else R.string.vault_changed_deleted))
                if (now != null) {
                    changed.parts.forEach { part ->
                        val secret = part !in OPEN_PARTS
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(vaultPartLabel(context, part), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Side(stringResource(R.string.vault_changed_theirs), partText(context, part, now.data), secret && !shown, Modifier.weight(1f))
                                Side(stringResource(R.string.vault_changed_yours), partText(context, part, mine), secret && !shown, Modifier.weight(1f))
                            }
                        }
                    }
                    if (changed.parts.any { it !in OPEN_PARTS }) {
                        TextButton(onClick = { shown = !shown }, modifier = Modifier.align(Alignment.End)) { Text(stringResource(if (shown) R.string.vault_changed_hide else R.string.vault_changed_show)) }
                    }
                    Text(stringResource(R.string.vault_changed_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
                }
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                GcPrimaryButton(stringResource(if (now != null) R.string.vault_changed_copy else R.string.vault_changed_as_new), onClick = { onKeep(VaultRepository.Keep.COPY) })
                if (now != null) GcOutlineButton(stringResource(R.string.vault_changed_mine), onClick = { onKeep(VaultRepository.Keep.MINE) })
                TextButton(onClick = onLater) { Text(stringResource(R.string.vault_changed_later)) }
            }
        },
    )
}

@Composable
private fun Side(label: String, text: String, hidden: Boolean, modifier: Modifier) {
    val x = GateControlTheme.extraColors
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(x.panel2).padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = x.muted)
        Text(
            if (text.isEmpty()) stringResource(R.string.vault_changed_none) else if (hidden) "•".repeat(10) else text,
            style = MaterialTheme.typography.bodyMedium, color = if (text.isEmpty()) x.muted else MaterialTheme.colorScheme.onSurface,
        )
    }
}
