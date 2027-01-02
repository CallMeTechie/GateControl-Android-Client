package com.gatecontrol.android.ui.vault

import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.ui.components.GcChevron
import com.gatecontrol.android.ui.components.GcIconButton
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcSecondaryButton
import com.gatecontrol.android.ui.components.GcSectionLabel
import com.gatecontrol.android.ui.components.GcSegmented
import com.gatecontrol.android.ui.components.GcSwitchRow
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.ui.theme.MonoFontFamily
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultApiKey
import com.gatecontrol.android.vault.VaultBackupCodes
import com.gatecontrol.android.vault.VaultGenerator
import com.gatecontrol.android.vault.VaultRepository
import com.gatecontrol.android.vault.VaultTags
import com.gatecontrol.android.vault.VaultTotp
import com.gatecontrol.android.vault.VaultWifiQr

/** The fields an entry type edits, in order (key → label); an API key's own form is [VaultApiKeyFields]. */
private fun fieldsOf(type: String): List<Pair<String, Int>> = when (type) {
    "login" -> listOf("username" to R.string.vault_field_username, "password" to R.string.vault_field_password, "totp" to R.string.vault_field_totp_secret)
    "totp" -> listOf("totp" to R.string.vault_field_totp_secret)
    "card" -> listOf("holder" to R.string.vault_field_holder, "number" to R.string.vault_field_number, "expiry" to R.string.vault_field_expiry, "cvc" to R.string.vault_field_cvc, "pin" to R.string.vault_field_pin)
    "wifi" -> listOf("ssid" to R.string.vault_field_ssid, "password" to R.string.vault_field_password, "security" to R.string.vault_field_security, "hidden" to R.string.vault_field_hidden)
    "identity" -> listOf("name" to R.string.vault_field_name, "email" to R.string.vault_field_email, "phone" to R.string.vault_field_phone, "address" to R.string.vault_field_address, "birthday" to R.string.vault_field_birthday)
    else -> emptyList()
}

private val SECRET_FIELDS = setOf("password", "cvc", "pin", "number", "totp", "secret")

/** A new entry of [type]: „apikey:aws“ is an API key with that template (picked in the template sheet). */
private fun newEntry(type: String?, context: android.content.Context): EntryData {
    val t = type?.substringBefore(':')
    if (t == VaultApiKey.TYPE) {
        val preset = type.substringAfter(':', VaultApiKey.PRESET_GENERIC).takeIf { it in VaultApiKey.PRESETS } ?: VaultApiKey.PRESET_GENERIC
        return withApiKeyPreset(EntryData(type = VaultApiKey.TYPE, title = ""), preset, context)
    }
    return EntryData(type = t?.takeIf { it in EntryData.TYPES } ?: "login", title = "")
}

/** Generated password in the sheet: digits blue, symbols amber (mockup A6). */
@Composable
private fun ColoredPassword(text: String) {
    val x = GateControlTheme.extraColors
    val s = buildAnnotatedString {
        text.forEach { c ->
            when {
                c.isDigit() -> withStyle(SpanStyle(color = x.blue)) { append(c) }
                !c.isLetterOrDigit() -> withStyle(SpanStyle(color = x.warn)) { append(c) }
                else -> append(c)
            }
        }
    }
    Text(s, fontFamily = MonoFontFamily, fontSize = 20.sp, letterSpacing = 1.sp, modifier = Modifier.fillMaxWidth())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultGeneratorSheet(onDismiss: () -> Unit, onUse: (String) -> Unit) {
    val x = GateControlTheme.extraColors
    var o by remember { mutableStateOf(VaultGenerator.Options()) }
    var pw by remember { mutableStateOf(VaultGenerator.generate(o)) }
    fun set(n: VaultGenerator.Options) {
        o = n
        pw = VaultGenerator.generate(n)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.vault_generate), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(x.panel2).border(1.dp, x.border2, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    GcIconButton(GcIcons.Refresh, stringResource(R.string.vault_gen_again), onClick = { pw = VaultGenerator.generate(o) }, size = 44.dp, tint = MaterialTheme.colorScheme.onSurface)
                }
            }
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background).padding(16.dp)) { ColoredPassword(pw) }
            GcSegmented(
                options = listOf(false to stringResource(R.string.vault_gen_random), true to stringResource(R.string.vault_gen_words)),
                selected = o.words, onSelect = { set(o.copy(words = it)) },
            )
            if (o.words) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.vault_gen_word_count), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text("${o.wordCount}", fontFamily = MonoFontFamily)
                }
                Slider(o.wordCount.toFloat(), onValueChange = { set(o.copy(wordCount = it.toInt())) }, valueRange = 3f..8f, steps = 4, colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary, activeTrackColor = MaterialTheme.colorScheme.primary))
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.vault_gen_length), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text("${o.length}", fontFamily = MonoFontFamily)
                }
                Slider(o.length.toFloat(), onValueChange = { set(o.copy(length = it.toInt())) }, valueRange = 8f..64f, colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary, activeTrackColor = MaterialTheme.colorScheme.primary))
                VaultRowsCard {
                    GcSwitchRow(description = null, label = stringResource(R.string.vault_gen_upper), checked = o.upper, onCheckedChange = { set(o.copy(upper = it)) })
                    GcSwitchRow(description = null, label = stringResource(R.string.vault_gen_digits), checked = o.digits, onCheckedChange = { set(o.copy(digits = it)) })
                    GcSwitchRow(description = null, label = stringResource(R.string.vault_gen_symbols), checked = o.symbols, onCheckedChange = { set(o.copy(symbols = it)) })
                    GcSwitchRow(description = null, label = stringResource(R.string.vault_gen_ambiguous), checked = o.avoidAmbiguous, onCheckedChange = { set(o.copy(avoidAmbiguous = it)) })
                }
            }
            GcPrimaryButton(stringResource(R.string.vault_gen_use), onClick = { onUse(pw) }, minHeight = 52.dp)
        }
    }
}

/** New entry ([type]) or an existing one ([id]); [vaultHint] preselects the vault. */
@Composable
fun VaultEditScreen(
    id: String?,
    type: String?,
    vaultHint: String?,
    onDone: (String) -> Unit,
    onBack: () -> Unit,
    onForgot: () -> Unit,
    viewModel: VaultViewModel = hiltViewModel(),
) {
    val x = GateControlTheme.extraColors
    val context = LocalContext.current
    val vaults by viewModel.vaults.collectAsStateWithLifecycle()
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    VaultLockGate(viewModel, onForgot) {
        val existing = remember(id) { id?.let { viewModel.repository.entry(it) } }
        // the tags of every vault (outside the trash): the suggestions below the tag field
        val tagIndex = remember(entries) { VaultTags.index(entries.filter { !it.trashed }.map { it.vaultId to it.data.shownTags }) }
        // an entry of an unknown type is never edited here (read-only fallback view)
        if (existing != null && !existing.data.known) {
            LaunchedEffect(Unit) { onBack() }
            return@VaultLockGate
        }
        val start = remember(id, type) { existing?.data ?: newEntry(type, context) }
        val writable = vaults.filter { it.vault.canWrite }
        var draft by remember(id) { mutableStateOf(start) }
        var vaultId by rememberSaveable(id) {
            mutableStateOf(existing?.vaultId ?: writable.firstOrNull { it.id == vaultHint }?.id ?: writable.firstOrNull { it.vault.personal }?.id ?: writable.firstOrNull()?.id)
        }
        var generator by remember { mutableStateOf(false) }
        var wifiNearby by remember { mutableStateOf(false) }
        var totpScan by remember { mutableStateOf(false) }
        var discard by remember { mutableStateOf(false) }
        var vaultMenu by remember { mutableStateOf(false) }
        var matchMenu by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        val hasWifi = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI) }
        // the editor's order of the tags is no change (they are stored sorted)
        val dirty = draft.copy(tags = VaultTags.normalize(draft.tags)) != start || (existing != null && vaultId != existing.vaultId)
        BackHandler(enabled = dirty) { discard = true }
        val msgTitle = stringResource(R.string.vault_edit_title_required)
        val msgReadOnly = stringResource(R.string.vault_save_readonly)
        val msgTooLarge = stringResource(R.string.vault_save_too_large)
        val msgLocked = stringResource(R.string.vault_save_locked)

        fun save() {
            val title = draft.title.trim().ifEmpty {
                // a 2FA code may take its title from the otpauth link, an API key from its service
                if (draft.type == VaultApiKey.TYPE) draft.field("service").trim() else VaultTotp.label(draft.totp).orEmpty()
            }
            if (title.isEmpty()) return run { error = msgTitle }
            val target = vaultId ?: return run { error = msgReadOnly }
            busy = true
            val done: (VaultRepository.Save) -> Unit = { r ->
                busy = false
                when (r) {
                    is VaultRepository.Save.Ok -> onDone(r.id)
                    VaultRepository.Save.ReadOnly -> error = msgReadOnly
                    VaultRepository.Save.TooLarge -> error = msgTooLarge
                    VaultRepository.Save.Locked -> error = msgLocked
                    VaultRepository.Save.KeyCheck -> error = viewModel.text(R.string.vault_key_first)
                    VaultRepository.Save.OnHold -> error = viewModel.text(R.string.vault_key_on_hold)
                    VaultRepository.Save.UnknownKey -> error = viewModel.text(R.string.vault_key_unknown)
                    // the person is asked (VaultLockGate); the form stays as it is
                    is VaultRepository.Save.Changed -> error = null
                }
            }
            val data = draft.copy(title = title)
            if (existing != null) viewModel.saveOnTop(existing, target, data, done) else viewModel.save(null, target, data, done)
        }

        Column(Modifier.fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                GcIconButton(GcIcons.Close, stringResource(R.string.vault_cancel), onClick = { if (dirty) discard = true else onBack() }, size = 44.dp, tint = MaterialTheme.colorScheme.onBackground)
                Text(
                    if (existing != null) stringResource(R.string.vault_edit_title) else stringResource(
                        when (draft.type) {
                            "totp" -> R.string.vault_new_totp
                            "note" -> R.string.vault_new_note
                            "card" -> R.string.vault_new_card
                            "wifi" -> R.string.vault_new_wifi
                            "identity" -> R.string.vault_new_identity
                            VaultApiKey.TYPE -> R.string.vault_new_apikey
                            else -> R.string.vault_new_login
                        },
                    ),
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 17.sp), modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { save() }, enabled = !busy) {
                    Text(stringResource(R.string.vault_save), color = x.accentText, style = MaterialTheme.typography.titleMedium)
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (draft.type == VaultApiKey.TYPE) VaultApiKeyPresetPicker(draft) { draft = it }
                GcTextField(draft.title, { draft = draft.copy(title = it) }, stringResource(R.string.vault_field_title))
                if (draft.type == VaultApiKey.TYPE) VaultApiKeyFields(draft) { draft = it }
                fieldsOf(draft.type).forEach { (key, label) ->
                    val v = draft.field(key)
                    val update: (String) -> Unit = { nv -> draft = draft.copy(fields = draft.fields + (key to nv)) }
                    when {
                        key == "password" -> VaultPasswordField(v, update, stringResource(label), trailingExtra = {
                            GcIconButton(GcIcons.Refresh, stringResource(R.string.vault_generate), onClick = { generator = true }, size = 44.dp, iconSize = 20.dp)
                        })
                        key in SECRET_FIELDS && key != "totp" -> VaultPasswordField(v, update, stringResource(label))
                        key == "totp" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            GcTextField(
                                v, update, stringResource(label), mono = true,
                                error = if (v.isNotBlank() && VaultTotp.parse(v) == null) stringResource(R.string.vault_totp_invalid) else null,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            )
                            GcSecondaryButton(stringResource(R.string.vault_qr_scan), onClick = { totpScan = true }, icon = GcIcons.Qr, fillWidth = false)
                        }
                        key == "ssid" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            GcTextField(v, update, stringResource(label), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                            if (hasWifi) GcSecondaryButton(stringResource(R.string.vault_wifi_nearby), onClick = { wifiNearby = true }, icon = GcIcons.Wifi, fillWidth = false)
                        }
                        key == "address" -> GcTextField(v, update, stringResource(label), singleLine = false)
                        // „Verstecktes Netz“: fields.hidden "true" (gone when off) — the QR code and a share get H:true
                        key == "hidden" -> VaultRowsCard {
                            GcSwitchRow(
                                label = stringResource(label), description = stringResource(R.string.vault_field_hidden_hint),
                                checked = VaultWifiQr.hiddenOn(v), onCheckedChange = { update(VaultWifiQr.hiddenValue(it)) },
                                icon = GcIcons.Wifi,
                            )
                        }
                        else -> GcTextField(
                            v, update, stringResource(label),
                            keyboardOptions = when (key) {
                                "email", "username" -> KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false)
                                "phone" -> KeyboardOptions(keyboardType = KeyboardType.Phone)
                                "number", "expiry" -> KeyboardOptions(keyboardType = KeyboardType.Number)
                                else -> KeyboardOptions.Default
                            },
                        )
                    }
                }
                if (draft.type == "login") {
                    val urls = draft.urls.ifEmpty { listOf("") }
                    urls.forEachIndexed { i, u ->
                        GcTextField(u, { nv -> draft = draft.copy(urls = urls.toMutableList().also { it[i] = nv }) }, stringResource(R.string.vault_field_url),
                            placeholder = "example.com", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                    }
                    // „Passt zu“: the whole domain (default, no `match`) or only exactly these addresses (`match: "exact"`)
                    if (urls.any { it.isNotBlank() } || draft.match != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.vault_field_match), style = MaterialTheme.typography.titleSmall, color = x.muted)
                            Box {
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                                        .border(1.dp, x.border2, RoundedCornerShape(14.dp)).clickable(role = Role.Button) { matchMenu = true }.padding(horizontal = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        stringResource(if (draft.exactMatch) R.string.vault_match_exact else R.string.vault_match_domain),
                                        style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f),
                                    )
                                    GcChevron()
                                }
                                DropdownMenu(matchMenu, onDismissRequest = { matchMenu = false }) {
                                    // back to the domain: the key goes (an unknown value of another client stays until changed here)
                                    DropdownMenuItem(text = { Text(stringResource(R.string.vault_match_domain)) }, onClick = {
                                        if (draft.exactMatch) draft = draft.copy(match = null)
                                        matchMenu = false
                                    })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.vault_match_exact)) }, onClick = {
                                        draft = draft.copy(match = EntryData.MATCH_EXACT)
                                        matchMenu = false
                                    })
                                }
                            }
                            Text(stringResource(R.string.vault_match_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
                        }
                    }
                    draft.apps.forEachIndexed { i, a ->
                        GcTextField(a, { nv -> draft = draft.copy(apps = draft.apps.toMutableList().also { it[i] = nv }) }, stringResource(R.string.vault_field_app),
                            mono = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                            trailingIcon = { GcIconButton(GcIcons.Close, stringResource(R.string.vault_custom_remove), onClick = { draft = draft.copy(apps = draft.apps.filterIndexed { j, _ -> j != i }) }, size = 44.dp, iconSize = 18.dp) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GcSecondaryButton(stringResource(R.string.vault_add_url), onClick = { draft = draft.copy(urls = urls + "") }, icon = GcIcons.Plus, fillWidth = false)
                        GcSecondaryButton(stringResource(R.string.vault_add_app), onClick = { draft = draft.copy(apps = draft.apps + "") }, icon = GcIcons.Plus, fillWidth = false)
                    }
                }
                // plugin 1.8.0: the backup codes of a login / 2FA entry, one per line (a later version's format: not here)
                if (draft.type in VaultBackupCodes.TYPES) {
                    if (draft.backupEditable) {
                        var codesText by remember(id) { mutableStateOf(VaultBackupCodes.toText(start.backup)) }
                        if (codesText.isNotBlank()) com.gatecontrol.android.ui.components.SecureScreenEffect()
                        GcTextField(
                            codesText, { t -> codesText = t; draft = VaultBackupCodes.fromText(draft, t) }, stringResource(R.string.vault_bk_edit_field),
                            singleLine = false, mono = true, hint = stringResource(R.string.vault_bk_edit_hint),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                        )
                    } else {
                        Text(stringResource(R.string.vault_bk_later), style = MaterialTheme.typography.bodySmall, color = x.muted)
                    }
                }
                // vault
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.vault_field_vault), style = MaterialTheme.typography.titleSmall, color = x.muted)
                    Box {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                                .border(1.dp, x.border2, RoundedCornerShape(14.dp)).clickable(role = Role.Button) { vaultMenu = true }.padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val v = vaults.firstOrNull { it.id == vaultId }
                            Icon(if (v?.vault?.personal != false) GcIcons.Lock else GcIcons.Users, null, tint = x.muted, modifier = Modifier.size(18.dp))
                            Text(vaultName(v), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            GcChevron()
                        }
                        DropdownMenu(vaultMenu, onDismissRequest = { vaultMenu = false }) {
                            writable.forEach { v -> DropdownMenuItem(text = { Text(v.name) }, onClick = { vaultId = v.id; vaultMenu = false }) }
                        }
                    }
                }
                // tags (plugin 1.7.0): chips, suggestions of the target vault first
                VaultTagEditor(draft, { draft = draft.copy(tags = it) }, tagIndex, vaultId, vaults)
                GcTextField(draft.notes, { draft = draft.copy(notes = it) }, stringResource(R.string.vault_field_notes), singleLine = false)
                // more fields
                GcSectionLabel(stringResource(R.string.vault_custom_fields))
                draft.custom.forEachIndexed { i, c ->
                    VaultRowsCard {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            fun upd(n: EntryData.CustomField) { draft = draft.copy(custom = draft.custom.toMutableList().also { it[i] = n }) }
                            GcTextField(c.name, { upd(c.copy(name = it)) }, stringResource(R.string.vault_custom_name),
                                trailingIcon = { GcIconButton(GcIcons.Close, stringResource(R.string.vault_custom_remove), onClick = { draft = draft.copy(custom = draft.custom.filterIndexed { j, _ -> j != i }) }, size = 44.dp, iconSize = 18.dp) })
                            if (c.secret) VaultPasswordField(c.value, { upd(c.copy(value = it)) }, stringResource(R.string.vault_custom_value))
                            else GcTextField(c.value, { upd(c.copy(value = it)) }, stringResource(R.string.vault_custom_value))
                            GcSwitchRow(description = null, label = stringResource(R.string.vault_custom_secret), checked = c.secret, onCheckedChange = { upd(c.copy(secret = it)) })
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GcSecondaryButton(stringResource(R.string.vault_custom_add), onClick = { draft = draft.copy(custom = draft.custom + EntryData.CustomField("", "", false)) }, icon = GcIcons.Plus, fillWidth = false)
                    if (draft.type == VaultApiKey.TYPE) {
                        GcSecondaryButton(stringResource(R.string.vault_ak_add_secret_field), onClick = { draft = draft.copy(custom = draft.custom + EntryData.CustomField("", "", true)) }, icon = GcIcons.Key, fillWidth = false)
                    }
                }
                if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
            }
        }
        if (generator) {
            VaultGeneratorSheet(onDismiss = { generator = false }, onUse = { pw ->
                draft = draft.copy(fields = draft.fields + ("password" to pw))
                generator = false
            })
        }
        if (totpScan) {
            VaultTotpScanDialog(onDismiss = { totpScan = false }, onPick = { acc ->
                var f = draft.fields + ("totp" to acc.uri)
                // a login also takes the account name when it has no user name yet
                if (draft.type == "login" && draft.field("username").isBlank() && acc.name.isNotBlank()) f = f + ("username" to acc.name)
                draft = draft.copy(title = draft.title.ifBlank { acc.issuer.ifBlank { acc.name } }, fields = f)
                totpScan = false
            })
        }
        if (wifiNearby) {
            VaultWifiSheet(viewModel.wifiScanner, onDismiss = { wifiNearby = false }, onPick = { n ->
                draft = draft.copy(
                    title = draft.title.ifBlank { n.ssid },
                    fields = draft.fields + ("ssid" to n.ssid) + ("security" to n.security),
                )
                wifiNearby = false
            })
        }
        if (discard) {
            AlertDialog(
                onDismissRequest = { discard = false },
                text = { Text(stringResource(R.string.vault_discard)) },
                confirmButton = { TextButton(onClick = { discard = false; onBack() }) { Text(stringResource(R.string.vault_discard_yes), color = MaterialTheme.colorScheme.error) } },
                dismissButton = { TextButton(onClick = { discard = false }) { Text(stringResource(R.string.vault_keep_editing)) } },
            )
        }
        LaunchedEffect(vaults) { if (vaultId == null) vaultId = writable.firstOrNull()?.id }
    }
}
