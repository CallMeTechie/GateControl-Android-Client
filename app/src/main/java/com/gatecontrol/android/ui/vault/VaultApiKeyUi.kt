package com.gatecontrol.android.ui.vault

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gatecontrol.android.R
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcChevron
import com.gatecontrol.android.ui.components.GcChip
import com.gatecontrol.android.ui.components.GcFilterChip
import com.gatecontrol.android.ui.components.GcIconButton
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcSecondaryButton
import com.gatecontrol.android.ui.components.GcSegmented
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.notizen.NDatePicker
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.ui.theme.MonoFontFamily
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultApiKey
import com.gatecontrol.android.vault.VaultGenerator
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

// ─── labels ──────────────────────────────────────────────────────────

@Composable
fun apiKeyPresetLabel(p: String): String = stringResource(
    when (p) {
        VaultApiKey.PRESET_GITHUB -> R.string.vault_ak_preset_github
        VaultApiKey.PRESET_ACTIONS -> R.string.vault_ak_preset_actions
        VaultApiKey.PRESET_AWS -> R.string.vault_ak_preset_aws
        VaultApiKey.PRESET_OAUTH -> R.string.vault_ak_preset_oauth
        VaultApiKey.PRESET_SSH -> R.string.vault_ak_preset_ssh
        VaultApiKey.PRESET_KEYSTORE -> R.string.vault_ak_preset_keystore
        else -> R.string.vault_ak_preset_generic
    },
)

@Composable
private fun apiKeyPresetHint(p: String): String = stringResource(
    when (p) {
        VaultApiKey.PRESET_GITHUB -> R.string.vault_ak_preset_github_hint
        VaultApiKey.PRESET_ACTIONS -> R.string.vault_ak_preset_actions_hint
        VaultApiKey.PRESET_AWS -> R.string.vault_ak_preset_aws_hint
        VaultApiKey.PRESET_OAUTH -> R.string.vault_ak_preset_oauth_hint
        VaultApiKey.PRESET_SSH -> R.string.vault_ak_preset_ssh_hint
        VaultApiKey.PRESET_KEYSTORE -> R.string.vault_ak_preset_keystore_hint
        else -> R.string.vault_ak_preset_generic_hint
    },
)

/** What the template calls the secret: „Token“, „Secret Access Key“, „Privater Schlüssel“ … */
@Composable
fun apiKeySecretLabel(p: String): String = stringResource(
    when (p) {
        VaultApiKey.PRESET_GITHUB -> R.string.vault_ak_token
        VaultApiKey.PRESET_ACTIONS -> R.string.vault_ak_value
        VaultApiKey.PRESET_AWS -> R.string.vault_ak_aws_secret
        VaultApiKey.PRESET_OAUTH -> R.string.vault_ak_client_secret
        VaultApiKey.PRESET_SSH -> R.string.vault_ak_private_key
        VaultApiKey.PRESET_KEYSTORE -> R.string.vault_sk_file
        else -> R.string.vault_ak_secret
    },
)

@Composable
fun apiKeyIdLabel(p: String, short: Boolean = false): String = stringResource(
    when (p) {
        VaultApiKey.PRESET_AWS -> R.string.vault_ak_aws_key_id
        VaultApiKey.PRESET_OAUTH -> R.string.vault_ak_client_id
        VaultApiKey.PRESET_SSH -> R.string.vault_ak_public_key
        VaultApiKey.PRESET_KEYSTORE -> R.string.vault_sk_alias
        else -> if (short) R.string.vault_ak_key_id_short else R.string.vault_ak_key_id
    },
)

@Composable
fun apiKeyEnvNameLabel(p: String): String =
    stringResource(if (p == VaultApiKey.PRESET_ACTIONS) R.string.vault_ak_actions_name else R.string.vault_ak_env_name)

/** production → „Produktion“; another client's value as it is. */
@Composable
fun apiKeyEnvironmentLabel(e: String): String = when (e) {
    "production" -> stringResource(R.string.vault_ak_env_production)
    "staging" -> stringResource(R.string.vault_ak_env_staging)
    "test" -> stringResource(R.string.vault_ak_env_test)
    "development" -> stringResource(R.string.vault_ak_env_development)
    else -> e
}

@Composable
fun apiKeyKindLabel(k: VaultApiKey.Kind): String = stringResource(
    when (k) {
        VaultApiKey.Kind.GITHUB_CLASSIC -> R.string.vault_ak_kind_github_classic
        VaultApiKey.Kind.GITHUB_FINE -> R.string.vault_ak_kind_github_fine
        VaultApiKey.Kind.GITHUB_OAUTH -> R.string.vault_ak_kind_github_oauth
        VaultApiKey.Kind.AWS_KEY_ID -> R.string.vault_ak_kind_aws_key_id
        VaultApiKey.Kind.AWS_TEMP_KEY_ID -> R.string.vault_ak_kind_aws_temp
        VaultApiKey.Kind.STRIPE_TEST -> R.string.vault_ak_kind_stripe_test
        VaultApiKey.Kind.STRIPE_LIVE -> R.string.vault_ak_kind_stripe_live
        VaultApiKey.Kind.GITLAB -> R.string.vault_ak_kind_gitlab
        VaultApiKey.Kind.SLACK_BOT -> R.string.vault_ak_kind_slack_bot
        VaultApiKey.Kind.SLACK_USER -> R.string.vault_ak_kind_slack_user
        VaultApiKey.Kind.PRIVATE_KEY -> R.string.vault_ak_kind_private_key
    },
)

/** An ISO day as the screens show it („14.12.2026“); not a day: as it is. */
fun apiKeyDate(iso: String): String =
    VaultApiKey.day(iso)?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) ?: iso

/** The list's second line of an API key: service · variable · environment · short key ID. */
@Composable
fun apiKeySubtitle(d: EntryData): String = listOf(
    d.field("service"),
    d.field("envName"),
    d.field("environment").takeIf { it.isNotBlank() }?.let { apiKeyEnvironmentLabel(it) }.orEmpty(),
    d.field("keyId").takeIf { it.isNotBlank() }?.let { VaultApiKey.shortId(it) }.orEmpty(),
).filter { it.isNotBlank() }.joinToString(" · ")

// ─── template ────────────────────────────────────────────────────────

/** The extra fields each template brings (in the app's language): name and whether hidden. */
private fun templateCustom(preset: String, context: Context): List<EntryData.CustomField> = when (preset) {
    VaultApiKey.PRESET_AWS -> listOf(EntryData.CustomField(context.getString(R.string.vault_ak_region), "", false))
    VaultApiKey.PRESET_OAUTH -> listOf(EntryData.CustomField(context.getString(R.string.vault_ak_redirect), "", false))
    VaultApiKey.PRESET_SSH -> listOf(
        EntryData.CustomField(context.getString(R.string.vault_ak_fingerprint), "", false),
        EntryData.CustomField(context.getString(R.string.vault_ak_passphrase), "", true),
    )
    else -> emptyList()
}

private fun templateService(preset: String): String? = when (preset) {
    VaultApiKey.PRESET_GITHUB -> "GitHub"
    VaultApiKey.PRESET_ACTIONS -> "GitHub Actions"
    VaultApiKey.PRESET_AWS -> "AWS"
    else -> null
}

/**
 * Applies a template: `preset`, the service when empty, its extra fields — the empty ones another template had added
 * go again. Only names and suggestions; nothing the user typed is changed.
 */
fun withApiKeyPreset(d: EntryData, preset: String, context: Context): EntryData {
    val all = VaultApiKey.PRESETS.flatMap { templateCustom(it, context) }.map { it.name }.toSet()
    val kept = d.custom.filter { !(it.value.isEmpty() && it.name in all) }
    val add = templateCustom(preset, context).filter { t -> kept.none { it.name == t.name } }
    var f = d.fields + ("preset" to preset)
    val oldService = templateService(VaultApiKey.preset(d))
    val service = d.field("service")
    templateService(preset)?.let { if (service.isBlank() || service == oldService) f = f + ("service" to it) }
    if (templateService(preset) == null && service == oldService && oldService != null) f = f - "service"
    return d.copy(fields = f, custom = kept + add)
}

/** „Welche Art von Schlüssel?“ — after „API-Key / Secret“ in the type picker. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultApiKeyTemplateSheet(onDismiss: () -> Unit, onBack: () -> Unit, onPick: (String) -> Unit, onImportFile: (() -> Unit)? = null) {
    val x = GateControlTheme.extraColors
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.vault_ak_template_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
            VaultRowsCard {
                VaultApiKey.PICKABLE.forEachIndexed { i, p ->
                    if (i > 0) GcRowDivider()
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(role = Role.Button) { onPick(p) }.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (p == VaultApiKey.PRESET_GENERIC) VaultKeyAvatar() else VaultLetter(apiKeyPresetLabel(p))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(apiKeyPresetLabel(p), style = MaterialTheme.typography.titleMedium)
                            Text(apiKeyPresetHint(p), style = MaterialTheme.typography.bodySmall, color = x.muted)
                        }
                    }
                }
            }
            // signing keys from files (.jks, .p12, .key, .pub, .pem, .ppk): to the review of the import
            if (onImportFile != null) {
                VaultRowsCard {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(role = Role.Button, onClick = onImportFile).padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(x.accentBg), contentAlignment = Alignment.Center) {
                            Icon(GcIcons.File, contentDescription = null, tint = x.accentText, modifier = Modifier.size(20.dp))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.vault_sk_from_file), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.vault_sk_from_file_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
                        }
                    }
                }
            }
            Text(stringResource(R.string.vault_ak_template_tip), style = MaterialTheme.typography.bodySmall, color = x.muted, modifier = Modifier.padding(horizontal = 4.dp))
            GcSecondaryButton(stringResource(R.string.vault_back), onClick = onBack, fillWidth = false)
        }
    }
}

/** The square of an API key in lists and heads: a key instead of a letter (mockup). */
@Composable
fun VaultKeyAvatar(modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val x = GateControlTheme.extraColors
    Box(modifier.size(size).clip(RoundedCornerShape(if (size > 48.dp) 16.dp else 12.dp)).background(x.proBg), contentAlignment = Alignment.Center) {
        Icon(GcIcons.Key, contentDescription = null, tint = x.pro, modifier = Modifier.size(if (size > 48.dp) 26.dp else 20.dp))
    }
}

/** An entry's square: a key for an API key, „?“ for an unknown type, else its first letter. */
@Composable
fun VaultAvatar(d: EntryData, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val x = GateControlTheme.extraColors
    when {
        d.type == VaultApiKey.TYPE -> VaultKeyAvatar(modifier, size)
        !d.known -> Box(modifier.size(size).clip(RoundedCornerShape(if (size > 48.dp) 16.dp else 12.dp)).background(x.accentBg), contentAlignment = Alignment.Center) {
            Text("?", color = x.accentText, fontWeight = FontWeight.Bold, fontSize = if (size > 48.dp) 22.sp else 16.sp)
        }
        else -> VaultLetter(d.title, modifier, size)
    }
}

/** The mark in a list row: „läuft in 9 Tagen ab“, „abgelaufen“, or „App aktualisieren“ for an unknown type. */
@Composable
fun VaultEntryTag(d: EntryData, today: LocalDate) {
    if (!d.known) return GcChip(stringResource(R.string.vault_unknown_tag), tone = GcTone.Warn, small = true)
    val e = VaultApiKey.expiry(d, today)?.takeIf { it.reminds } ?: return
    when {
        e.expired -> GcChip(stringResource(R.string.vault_ak_tag_expired), tone = GcTone.Error, small = true)
        e.days == 0L -> GcChip(stringResource(R.string.vault_ak_tag_today), tone = GcTone.Warn, small = true)
        else -> GcChip(pluralStringResource(R.plurals.vault_ak_tag_days, e.days.toInt(), e.days.toInt()), tone = GcTone.Warn, small = true)
    }
}

// ─── form ────────────────────────────────────────────────────────────

/** A field that opens a menu or a picker (the style of the vault choice). */
@Composable
private fun PickerRow(label: String, text: String, onClick: () -> Unit, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null, menu: @Composable () -> Unit = {}) {
    val x = GateControlTheme.extraColors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, color = x.muted)
        Box {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                    .border(1.dp, x.border2, RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onClick).padding(start = 14.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (trailing != null) trailing() else GcChevron()
            }
            menu()
        }
    }
}

/** „Vorlage“: the six templates as chips (above the title, mockup). */
@Composable
fun VaultApiKeyPresetPicker(draft: EntryData, onChange: (EntryData) -> Unit) {
    val x = GateControlTheme.extraColors
    val context = LocalContext.current
    val current = VaultApiKey.preset(draft)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.vault_ak_template), style = MaterialTheme.typography.titleSmall, color = x.muted)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // a keystore only comes from its file: its chip shows only on such an entry
            (if (current == VaultApiKey.PRESET_KEYSTORE) VaultApiKey.PRESETS else VaultApiKey.PICKABLE).forEach { p ->
                GcFilterChip(apiKeyPresetLabel(p), p == current, onClick = { if (p != current) onChange(withApiKeyPreset(draft, p, context)) })
            }
        }
        Text(stringResource(R.string.vault_ak_template_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
    }
}

/**
 * The fields of an API key in the form (mockup „Formular“): service, the secret with the local prefix recognition and
 * the generator, environment, key ID, scopes, expiry with reminder, created, variable name, websites.
 */
@Composable
fun VaultApiKeyFields(draft: EntryData, onChange: (EntryData) -> Unit) {
    val x = GateControlTheme.extraColors
    val context = LocalContext.current
    val today = remember { LocalDate.now() }
    val preset = VaultApiKey.preset(draft)
    var generator by remember { mutableStateOf(false) }
    var envMenu by remember { mutableStateOf(false) }
    var remindMenu by remember { mutableStateOf(false) }
    var datePick by remember { mutableStateOf<String?>(null) }
    fun set(k: String, v: String) = onChange(draft.copy(fields = if (v.isEmpty()) draft.fields - k else draft.fields + (k to v)))

    GcTextField(draft.field("service"), { set("service", it) }, stringResource(R.string.vault_ak_service), hint = stringResource(R.string.vault_ak_service_hint))

    // the secret: a paste of a known key picks the template, the service and (for some) the environment
    val secret = draft.field("secret")
    val kind = remember(secret) { VaultApiKey.detect(secret) }
    val onSecret: (String) -> Unit = { nv ->
        val was = VaultApiKey.detect(secret)
        val now = VaultApiKey.detect(nv)
        var d = draft.copy(fields = if (nv.isEmpty()) draft.fields - "secret" else draft.fields + ("secret" to nv))
        if (now != null && now != was) {
            if (VaultApiKey.preset(d) == VaultApiKey.PRESET_GENERIC && now.preset != VaultApiKey.PRESET_GENERIC) d = withApiKeyPreset(d, now.preset, context)
            now.service?.let { s -> if (d.field("service").isBlank()) d = d.copy(fields = d.fields + ("service" to s)) }
            now.environment?.let { e -> if (d.field("environment").isBlank()) d = d.copy(fields = d.fields + ("environment" to e)) }
        }
        onChange(d)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (preset == VaultApiKey.PRESET_SSH || secret.contains('\n')) {
            // a private key has many lines: an ordinary text box (the screen is FLAG_SECURE)
            GcTextField(secret, onSecret, apiKeySecretLabel(preset), mono = true, singleLine = false,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
        } else {
            VaultPasswordField(secret, onSecret, apiKeySecretLabel(preset), trailingExtra = {
                GcIconButton(GcIcons.Refresh, stringResource(R.string.vault_ak_generate), onClick = { generator = true }, size = 44.dp, iconSize = 20.dp)
            })
        }
        if (kind != null) {
            if (VaultApiKey.isKeyIdKind(kind)) {
                Text(stringResource(R.string.vault_ak_detected_key_id, apiKeyKindLabel(kind)), style = MaterialTheme.typography.bodySmall, color = x.warn)
                GcSecondaryButton(stringResource(R.string.vault_ak_move_to_key_id), onClick = {
                    onChange(draft.copy(fields = draft.fields - "secret" + ("keyId" to secret.trim())))
                }, fillWidth = false)
            } else {
                Text(stringResource(R.string.vault_ak_detected, apiKeyKindLabel(kind)), style = MaterialTheme.typography.bodySmall, color = x.accentText)
            }
        }
    }

    // environment
    val env = draft.field("environment")
    PickerRow(
        stringResource(R.string.vault_ak_environment), if (env.isBlank()) "—" else apiKeyEnvironmentLabel(env), onClick = { envMenu = true },
        menu = {
            DropdownMenu(envMenu, onDismissRequest = { envMenu = false }) {
                DropdownMenuItem(text = { Text("—") }, onClick = { set("environment", ""); envMenu = false })
                VaultApiKey.ENVIRONMENTS.forEach { e ->
                    DropdownMenuItem(text = { Text(apiKeyEnvironmentLabel(e)) }, onClick = { set("environment", e); envMenu = false })
                }
            }
        },
    )
    GcTextField(draft.field("keyId"), { set("keyId", it) }, apiKeyIdLabel(preset), placeholder = stringResource(R.string.vault_ak_optional), mono = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
    GcTextField(draft.field("scopes"), { set("scopes", it) }, stringResource(R.string.vault_ak_scopes),
        placeholder = stringResource(R.string.vault_ak_scopes_ph), hint = stringResource(R.string.vault_ak_scopes_hint))

    // expiry: a day, quick choices, the reminder
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val expires = draft.field("expires")
        PickerRow(
            stringResource(R.string.vault_ak_expires), if (expires.isBlank()) stringResource(R.string.vault_ak_q_never) else apiKeyDate(expires),
            onClick = { datePick = "expires" },
            trailing = if (expires.isNotBlank()) ({ GcIconButton(GcIcons.Close, stringResource(R.string.vault_ak_clear_date), onClick = { set("expires", "") }, size = 44.dp, iconSize = 18.dp) }) else null,
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("30d" to R.string.vault_ak_q_30, "90d" to R.string.vault_ak_q_90, "1y" to R.string.vault_ak_q_1y, "never" to R.string.vault_ak_q_never).forEach { (k, l) ->
                val value = VaultApiKey.plus(today, k)
                GcFilterChip(stringResource(l), selected = if (value == null) expires.isBlank() else expires == value, onClick = { set("expires", value.orEmpty()) })
            }
        }
        if (expires.isNotBlank()) {
            val remind = VaultApiKey.remindDays(draft)
            PickerRow(
                stringResource(R.string.vault_ak_remind),
                if (remind == 0) stringResource(R.string.vault_ak_remind_off) else stringResource(R.string.vault_ak_remind_days, remind),
                onClick = { remindMenu = true },
                menu = {
                    DropdownMenu(remindMenu, onDismissRequest = { remindMenu = false }) {
                        VaultApiKey.REMIND_CHOICES.forEach { d ->
                            DropdownMenuItem(
                                text = { Text(if (d == 0) stringResource(R.string.vault_ak_remind_off) else stringResource(R.string.vault_ak_remind_days, d)) },
                                onClick = { set("remind", if (d == VaultApiKey.DEFAULT_REMIND) "" else d.toString()); remindMenu = false },
                            )
                        }
                    }
                },
            )
        }
        Text(stringResource(R.string.vault_ak_expires_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
    }
    val created = draft.field("created")
    PickerRow(
        stringResource(R.string.vault_ak_created), if (created.isBlank()) "—" else apiKeyDate(created), onClick = { datePick = "created" },
        trailing = if (created.isNotBlank()) ({ GcIconButton(GcIcons.Close, stringResource(R.string.vault_ak_clear_date), onClick = { set("created", "") }, size = 44.dp, iconSize = 18.dp) }) else null,
    )
    val envName = draft.field("envName")
    GcTextField(
        envName, { set("envName", it.trim()) }, apiKeyEnvNameLabel(preset), mono = true, placeholder = stringResource(R.string.vault_ak_env_name_ph),
        error = if (envName.isNotBlank() && !VaultApiKey.validVarName(envName)) stringResource(R.string.vault_ak_env_name_invalid) else null,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
    )
    // websites: where the key is managed (never offered by autofill)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.vault_ak_websites), style = MaterialTheme.typography.titleSmall, color = x.muted)
        draft.urls.forEachIndexed { i, u ->
            GcTextField(
                u, { nv -> onChange(draft.copy(urls = draft.urls.toMutableList().also { it[i] = nv })) }, stringResource(R.string.vault_field_url),
                placeholder = stringResource(R.string.vault_ak_website_ph), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                trailingIcon = { GcIconButton(GcIcons.Close, stringResource(R.string.vault_ak_remove_website), onClick = { onChange(draft.copy(urls = draft.urls.filterIndexed { j, _ -> j != i })) }, size = 44.dp, iconSize = 18.dp) },
            )
        }
        GcSecondaryButton(stringResource(R.string.vault_ak_add_website), onClick = { onChange(draft.copy(urls = draft.urls + "")) }, icon = GcIcons.Plus, fillWidth = false)
        Text(stringResource(R.string.vault_ak_no_autofill), style = MaterialTheme.typography.bodySmall, color = x.muted)
    }

    if (generator) VaultSecretGeneratorSheet(onDismiss = { generator = false }, onUse = { onSecret(it); generator = false })
    datePick?.let { key ->
        NDatePicker(
            initial = draft.field(key).takeIf { VaultApiKey.day(it) != null }, today = today.toString(),
            onPick = { set(key, it); datePick = null }, onDismiss = { datePick = null },
            onClear = { set(key, ""); datePick = null },
        )
    }
}

/** „Secret erzeugen“: random bytes as hex or base64url, or random characters (mockup „Secret erzeugen“). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultSecretGeneratorSheet(onDismiss: () -> Unit, onUse: (String) -> Unit) {
    val x = GateControlTheme.extraColors
    var format by remember { mutableStateOf(VaultGenerator.SecretFormat.HEX) }
    var bytes by remember { mutableIntStateOf(32) }
    var value by remember { mutableStateOf(VaultGenerator.secret(format, bytes)) }
    fun again() {
        value = VaultGenerator.secret(format, bytes)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 28.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.vault_ak_generate), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                GcIconButton(GcIcons.Refresh, stringResource(R.string.vault_gen_again), onClick = { again() }, size = 44.dp, tint = MaterialTheme.colorScheme.onSurface)
            }
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background).padding(16.dp)) {
                Text(value, fontFamily = MonoFontFamily, fontSize = 15.sp)
            }
            Text(stringResource(R.string.vault_ak_gen_strength, VaultGenerator.secretBits(format, bytes), value.length), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            GcSegmented(
                options = listOf(
                    VaultGenerator.SecretFormat.HEX to stringResource(R.string.vault_ak_gen_hex),
                    VaultGenerator.SecretFormat.BASE64URL to stringResource(R.string.vault_ak_gen_b64),
                    VaultGenerator.SecretFormat.CHARS to stringResource(R.string.vault_ak_gen_chars),
                ),
                selected = format, onSelect = { format = it; again() },
            )
            Text(stringResource(R.string.vault_ak_gen_length, bytes), style = MaterialTheme.typography.titleSmall)
            Slider(
                bytes.toFloat(), onValueChange = { bytes = it.toInt(); again() }, valueRange = 16f..64f,
                colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary, activeTrackColor = MaterialTheme.colorScheme.primary),
            )
            Text(stringResource(R.string.vault_ak_gen_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
            GcPrimaryButton(stringResource(R.string.vault_ak_gen_use), onClick = { onUse(value) }, minHeight = 52.dp)
        }
    }
}

// ─── detail ──────────────────────────────────────────────────────────

/** The expiry notice above an API key's fields: expired (red) or near (amber), with the actions of the mockup. */
@Composable
fun VaultApiKeyExpiryNotice(d: EntryData, canWrite: Boolean, onRotate: () -> Unit, onRemindOff: () -> Unit) {
    val today = remember { LocalDate.now() }
    val e = VaultApiKey.expiry(d, today) ?: return
    if (!e.expired && !e.soon) return
    val date = apiKeyDate(e.date.toString())
    GcBanner(tone = if (e.expired) GcTone.Error else GcTone.Warn, icon = GcIcons.Alert) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val days = kotlin.math.abs(e.days).toInt()
            Text(
                when {
                    e.expired -> pluralStringResource(R.plurals.vault_ak_expired_since, days, date, days)
                    e.days == 0L -> stringResource(R.string.vault_ak_expires_today, date)
                    else -> pluralStringResource(R.plurals.vault_ak_expires_in, days, date, days)
                },
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
            )
            Text(stringResource(if (e.expired) R.string.vault_ak_expired_hint else R.string.vault_ak_soon_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            if (canWrite) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GcOutlineButton(stringResource(if (e.expired) R.string.vault_ak_enter_new else R.string.vault_ak_mark_rotated), onClick = onRotate, icon = GcIcons.Refresh, fillWidth = false)
                    if (e.remind > 0) GcSecondaryButton(stringResource(R.string.vault_ak_remind_turn_off), onClick = onRemindOff, fillWidth = false)
                }
            }
        }
    }
}

/** The copy actions under an API key's fields: the secret, the key ID, „Als Umgebungsvariablen kopieren“. */
@Composable
fun VaultApiKeyActions(d: EntryData, clipboardSeconds: Int, onCopied: (String) -> Unit) {
    val x = GateControlTheme.extraColors
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val preset = VaultApiKey.preset(d)
    val secretLabel = apiKeySecretLabel(preset)
    val idLabel = apiKeyIdLabel(preset, short = true)
    val envLabel = stringResource(R.string.vault_ak_env_vars)
    fun copy(label: String, value: String, secret: Boolean) {
        VaultClipboard.copy(context, value, secret, clipboardSeconds)
        onCopied(if (secret) resources.getString(R.string.vault_copied_secret, label, clipboardSeconds) else resources.getString(R.string.vault_copied))
    }
    val secret = d.field("secret")
    val keyId = d.field("keyId")
    val env = remember(d) { VaultApiKey.envVars(d) }
    if (secret.isEmpty() && keyId.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // a keystore's secret is its file: „Als Base64“ above ([VaultSigningKeyActions])
        if (secret.isNotEmpty() && preset != VaultApiKey.PRESET_KEYSTORE) GcPrimaryButton(stringResource(R.string.vault_copy_x, secretLabel), onClick = { copy(secretLabel, secret, true) }, icon = GcIcons.Copy, minHeight = 52.dp)
        if (keyId.isNotEmpty()) GcOutlineButton(stringResource(R.string.vault_copy_x, idLabel), onClick = { copy(idLabel, keyId, false) }, icon = GcIcons.Copy)
        if (env != null) GcOutlineButton(stringResource(R.string.vault_ak_copy_env), onClick = { copy(envLabel, env, true) }, icon = GcIcons.Terminal)
        if (secret.isNotEmpty() && clipboardSeconds > 0) {
            Text(stringResource(R.string.vault_ak_clipboard_note, clipboardSeconds), style = MaterialTheme.typography.bodySmall, color = x.muted, modifier = Modifier.padding(horizontal = 4.dp))
        }
    }
}

/** „Schlüssel erneuert?“: the new value and expiry; „Zuletzt rotiert“ becomes today, the old value stays in the history. */
@Composable
fun VaultApiKeyRotateDialog(d: EntryData, onDismiss: () -> Unit, onSave: (EntryData) -> Unit) {
    val x = GateControlTheme.extraColors
    val today = remember { LocalDate.now() }
    val preset = VaultApiKey.preset(d)
    var value by remember { mutableStateOf("") }
    var choice by remember { mutableStateOf("90d") }
    val same = value.isNotEmpty() && value == d.field("secret")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_ak_rotate_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.vault_ak_rotate_text, d.title), style = MaterialTheme.typography.bodyMedium)
                VaultPasswordField(
                    value, { value = it }, "${stringResource(R.string.vault_ak_rotate_new)} · ${apiKeySecretLabel(preset)}",
                    error = if (same) stringResource(R.string.vault_ak_rotate_same) else null,
                    hint = if (value.isNotEmpty() && !same) stringResource(R.string.vault_ak_rotate_differs) else null,
                )
                Text(stringResource(R.string.vault_ak_expires), style = MaterialTheme.typography.titleSmall, color = x.muted)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("30d" to R.string.vault_ak_q_30, "90d" to R.string.vault_ak_q_90, "1y" to R.string.vault_ak_q_1y, "never" to R.string.vault_ak_q_never).forEach { (k, l) ->
                        GcFilterChip(stringResource(l), choice == k, onClick = { choice = k })
                    }
                }
                VaultApiKey.plus(today, choice)?.let { Text(apiKeyDate(it), style = MaterialTheme.typography.bodyMedium) }
                Text(stringResource(R.string.vault_ak_rotate_today, apiKeyDate(today.toString())), style = MaterialTheme.typography.bodySmall, color = x.muted)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(VaultApiKey.rotate(d, value, VaultApiKey.plus(today, choice), today)) }, enabled = value.isNotEmpty() && !same) {
                Text(stringResource(R.string.vault_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) } },
    )
}

/** A note with keys in it: the offer „In API-Key umwandeln …“ (mockup „Notiz“). */
@Composable
fun VaultNoteKeysNotice(count: Int, onConvert: () -> Unit) {
    GcBanner(tone = GcTone.Info, icon = GcIcons.Key) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(pluralStringResource(R.plurals.vault_ak_note_found, count, count), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            GcOutlineButton(stringResource(R.string.vault_ak_convert), onClick = onConvert, icon = GcIcons.Key, fillWidth = false)
        }
    }
}

/**
 * „Notiz in API-Key umwandeln“: what was found (each can be left out), this entry or new ones, and whether the found
 * lines leave the note. [onDone] gets the changed note (null: unchanged) and the new entries.
 */
@Composable
fun VaultNoteConvertDialog(note: EntryData, onDismiss: () -> Unit, onDone: (changedNote: EntryData?, newEntries: List<EntryData>) -> Unit) {
    val x = GateControlTheme.extraColors
    val found = remember(note) { VaultApiKey.scanNote(note.notes) }
    val fallbackTitle = stringResource(R.string.vault_ak_private_key)
    var picked by remember(found) { mutableStateOf(found.indices.toSet()) }
    var services by remember(found) { mutableStateOf(found.map { it.service }) }
    var thisEntry by remember { mutableStateOf(found.size == 1) }
    var remove by remember { mutableStateOf(true) }
    val chosen = found.indices.filter { it in picked }.map { i -> found[i].copy(service = services[i].trim(), title = found[i].title.ifBlank { services[i].ifBlank { fallbackTitle } }) }
    val canThis = chosen.size == 1
    val asThis = thisEntry && canThis
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_ak_convert_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.vault_ak_convert_text, note.title), style = MaterialTheme.typography.bodyMedium, color = x.muted)
                if (found.size >= 1) {
                    GcSegmented(
                        options = listOf(true to stringResource(R.string.vault_ak_convert_this), false to pluralStringResource(R.plurals.vault_ak_convert_new, chosen.size, chosen.size)),
                        selected = asThis, onSelect = { if (!it || canThis) thisEntry = it },
                    )
                }
                found.forEachIndexed { i, f ->
                    VaultRowsCard {
                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.Top) {
                            Checkbox(i in picked, onCheckedChange = { on -> picked = if (on) picked + i else picked - i })
                            Column(Modifier.weight(1f).padding(top = 6.dp, end = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(f.title.ifBlank { fallbackTitle }, style = MaterialTheme.typography.titleSmall)
                                val known = f.kind?.service
                                if (known != null) {
                                    Text(stringResource(R.string.vault_ak_by_prefix, known), style = MaterialTheme.typography.bodySmall, color = x.muted)
                                } else {
                                    GcTextField(services[i], { nv -> services = services.toMutableList().also { it[i] = nv } }, stringResource(R.string.vault_ak_service_short))
                                }
                                Text(maskPreview(f.secret), fontFamily = MonoFontFamily, style = MaterialTheme.typography.bodySmall, color = x.muted)
                                if (f.envName.isNotEmpty()) Text("${stringResource(R.string.vault_ak_env_name)}: ${f.envName}", style = MaterialTheme.typography.bodySmall, color = x.muted)
                                if (f.expires.isNotEmpty()) Text("${stringResource(R.string.vault_ak_expires_short)}: ${apiKeyDate(f.expires)}", style = MaterialTheme.typography.bodySmall, color = x.muted)
                            }
                        }
                    }
                }
                Text(stringResource(R.string.vault_ak_convert_rest), style = MaterialTheme.typography.bodySmall, color = x.muted)
                if (!asThis) {
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Checkbox) { remove = !remove }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(remove, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                        Column {
                            Text(stringResource(R.string.vault_ak_convert_remove), style = MaterialTheme.typography.bodyMedium)
                            Text(stringResource(R.string.vault_ak_convert_remove_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = chosen.isNotEmpty(), onClick = {
                val rest = VaultApiKey.noteWithout(note.notes, chosen)
                if (asThis) {
                    // this entry becomes the API key; the lines not recognised stay as its note
                    val f = chosen.single()
                    onDone(note.copy(type = VaultApiKey.TYPE, fields = f.fields(), notes = rest), emptyList())
                } else {
                    // the new API keys take the note's tags (plugin 1.7.0)
                    onDone(if (remove) note.copy(notes = rest) else null, chosen.map { it.toEntry().copy(tags = note.shownTags) })
                }
            }) {
                Text(if (asThis) stringResource(R.string.vault_ak_convert_go) else pluralStringResource(R.plurals.vault_ak_convert_new, chosen.size, chosen.size))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) } },
    )
}

/** „ghp_••••••••XXXX“: enough to tell keys apart, not enough to use one. */
fun maskPreview(secret: String): String {
    val s = secret.lineSequence().first().trim()
    return if (s.length >= 16) s.take(4) + "••••••••" + s.takeLast(4) else "••••••••"
}

/** An entry of a type this version does not know: read only, everything hidden, nothing lost (mockup „Ältere Version“). */
@Composable
fun VaultUnknownNotice() {
    GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.vault_unknown_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(stringResource(R.string.vault_unknown_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
