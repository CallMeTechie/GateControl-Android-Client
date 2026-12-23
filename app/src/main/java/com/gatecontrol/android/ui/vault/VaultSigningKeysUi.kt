package com.gatecontrol.android.ui.vault

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcChevron
import com.gatecontrol.android.ui.components.GcChip
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcSecondaryButton
import com.gatecontrol.android.ui.components.GcSubpageBar
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.ui.theme.MonoFontFamily
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultApiKey
import com.gatecontrol.android.vault.VaultPrivateKeys
import com.gatecontrol.android.vault.VaultSigningKeys
import com.gatecontrol.android.vault.VaultSigningKeys.Candidate
import com.gatecontrol.android.vault.VaultSigningKeys.Card
import com.gatecontrol.android.vault.VaultSigningKeys.Status
import com.gatecontrol.android.vault.VaultView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ─── entry points ────────────────────────────────────────────────────

/** The tile „Signing-Keys“ under the export sources of the import (mockup A1). */
@Composable
fun VaultSigningKeysTile(onClick: () -> Unit) {
    val x = GateControlTheme.extraColors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).border(1.dp, x.border, RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(x.accentBg), contentAlignment = Alignment.Center) {
            Icon(GcIcons.Key, contentDescription = null, tint = x.accentText, modifier = Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.vault_sk_tile), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.vault_sk_tile_fmt), style = MaterialTheme.typography.bodySmall, color = x.muted)
        }
        GcChevron()
    }
}

// ─── the review (mockups A2, A3, A6) ─────────────────────────────────

/** Reads the chosen files (at most [VaultSigningKeys.MAX_BYTES] + 1 bytes each: a bigger one is „Zu groß“). */
private fun readFiles(context: Context, uris: List<Uri>): List<VaultSigningKeys.KeyFile> = uris.map { uri ->
    var name: String? = null
    var size = -1L
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0)
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
    }
    val bytes = runCatching {
        context.contentResolver.openInputStream(uri)?.use { s ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            while (out.size() <= VaultSigningKeys.MAX_BYTES) {
                val n = s.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull() ?: ByteArray(0)
    VaultSigningKeys.KeyFile(name ?: uri.lastPathSegment.orEmpty().substringAfterLast('/'), bytes, if (size >= 0) size else bytes.size.toLong())
}

/**
 * „Signing-Keys prüfen“: the system file picker (several files, no type filter — Android calls `.pub` a Publisher file
 * and `.key` / `.jks` octet-stream), then one card per later entry with its passwords, the target vault, the import.
 */
@Composable
fun VaultSigningKeysScreen(onBack: () -> Unit, onForgot: () -> Unit, viewModel: VaultViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vaults by viewModel.vaults.collectAsStateWithLifecycle()
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    var fileCount by remember { mutableStateOf(0) }
    var cards by remember { mutableStateOf<List<Card>?>(null) }
    var reading by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(setOf<Int>()) }
    var target by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf<Int?>(null) }
    var launched by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            reading = true
            done = null
            val read = withContext(Dispatchers.IO) { readFiles(context, uris) }
            cards = withContext(Dispatchers.Default) { VaultSigningKeys.cards(VaultSigningKeys.group(read.map(VaultSigningKeys::read))) }
            fileCount = read.size
            checking = emptySet()
            reading = false
        }
    }
    VaultLockGate(viewModel, onForgot) {
        LaunchedEffect(Unit) { if (!launched) { launched = true; pick.launch(arrayOf("*/*")) } }
        val writable = vaults.filter { it.vault.canWrite }
        if (target == null) target = writable.firstOrNull { it.vault.personal }?.id ?: writable.firstOrNull()?.id
        val known = remember(entries) { VaultSigningKeys.knownFingerprints(entries.filter { !it.trashed }.map { it.data }) }
        Column(Modifier.fillMaxSize()) {
            GcSubpageBar(stringResource(R.string.vault_sk_title), onBack = onBack, backDescription = stringResource(R.string.vault_back))
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                VaultSigningKeysReview(
                    fileCount = fileCount, cards = cards, known = known, reading = reading, checking = checking,
                    vaults = vaults, writable = writable, target = target, onTarget = { target = it },
                    busy = busy, done = done,
                    onPick = { pick.launch(arrayOf("*/*")) },
                    onChange = { i, c -> cards = cards?.toMutableList()?.also { it[i] = c } },
                    onCheck = { i, run ->
                        val list = cards ?: return@VaultSigningKeysReview
                        checking = checking + i
                        scope.launch {
                            val c = withContext(Dispatchers.Default) { run(list[i]) }
                            cards = cards?.toMutableList()?.also { if (i < it.size) it[i] = c }
                            checking = checking - i
                        }
                    },
                    onImport = {
                        val list = VaultSigningKeys.entries(cards.orEmpty(), known)
                        val t = target
                        if (list.isNotEmpty() && t != null) {
                            busy = true
                            viewModel.import(t, list) { n -> busy = false; done = n }
                        }
                    },
                )
            }
        }
    }
}

/** The review's content, without the file picker and the view model (also for the screenshots). */
@Composable
fun VaultSigningKeysReview(
    fileCount: Int,
    cards: List<Card>?,
    known: Set<String>,
    reading: Boolean,
    checking: Set<Int>,
    vaults: List<VaultView>,
    writable: List<VaultView>,
    target: String?,
    onTarget: (String) -> Unit,
    busy: Boolean,
    done: Int?,
    onPick: () -> Unit,
    onChange: (Int, Card) -> Unit,
    onCheck: (Int, (Card) -> Card) -> Unit,
    onImport: () -> Unit,
) {
    val x = GateControlTheme.extraColors
    if (reading) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.vault_sk_reading), style = MaterialTheme.typography.bodyMedium, color = x.muted)
        }
        return
    }
    if (cards == null) {
        Text(stringResource(R.string.vault_sk_empty), style = MaterialTheme.typography.bodyMedium, color = x.muted, modifier = Modifier.padding(horizontal = 4.dp))
        GcPrimaryButton(stringResource(R.string.vault_sk_pick), onClick = onPick, icon = GcIcons.File, minHeight = 52.dp)
        return
    }
    val dup = remember(cards, known) { VaultSigningKeys.duplicates(cards, known) }
    val possible = cards.indices.count { cards[it].candidate !is Candidate.Skipped && !dup[it] }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            pluralStringResource(R.plurals.vault_sk_files, fileCount, fileCount) + " · " + pluralStringResource(R.plurals.vault_sk_found, possible, possible),
            style = MaterialTheme.typography.bodyMedium, color = x.muted, modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        GcSecondaryButton(stringResource(R.string.vault_sk_pick_other), onClick = onPick, fillWidth = false)
    }
    cards.forEachIndexed { i, card ->
        SigningKeyCard(card, dup[i], i in checking, onChange = { onChange(i, it) }, onCheck = { onCheck(i, it) })
    }
    // the entries once everything fits: the chosen cards that are no skipped file and no duplicate
    val count = cards.indices.count { cards[it].include && cards[it].candidate !is Candidate.Skipped && !dup[it] }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.vault_import_into), style = MaterialTheme.typography.titleSmall, color = x.muted)
        var menu by remember { mutableStateOf(false) }
        Box {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                    .border(1.dp, x.border2, RoundedCornerShape(14.dp)).clickable(role = Role.Button) { menu = true }.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(vaultName(vaults.firstOrNull { it.id == target }), modifier = Modifier.weight(1f))
                GcChevron()
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                writable.forEach { v -> DropdownMenuItem(text = { Text(v.name) }, onClick = { onTarget(v.id); menu = false }) }
            }
        }
    }
    GcBanner(tone = GcTone.Info, icon = GcIcons.Shield) { Text(stringResource(R.string.vault_sk_info), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium) }
    if (done != null) {
        GcBanner(tone = GcTone.Ok, icon = GcIcons.Check) { Text(pluralStringResource(R.plurals.vault_import_done, done, done), color = MaterialTheme.colorScheme.onSurface) }
    } else {
        GcPrimaryButton(
            pluralStringResource(R.plurals.vault_import_button, count, count),
            enabled = VaultSigningKeys.canImport(cards, known) && target != null && checking.isEmpty(), loading = busy, minHeight = 52.dp, onClick = onImport,
        )
    }
}

@Composable
private fun kindLabel(card: Card): String {
    val ctx = LocalContext.current
    return when (val c = card.candidate) {
        is Candidate.Keystore -> {
            val kind = stringResource(if (c.item.pkcs12) R.string.vault_sk_kind_p12 else R.string.vault_sk_kind_jks)
            val opened = card.opened
            if (opened == null) kind + " · " + stringResource(R.string.vault_sk_need_password)
            else { val n = opened.count { it.isKey }; kind + " · " + pluralStringResource(R.plurals.vault_sk_keys, n, n) }
        }
        is Candidate.PemKeystore -> listOfNotNull(
            stringResource(R.string.vault_sk_kind_pem),
            if (card.needsPassphrase) stringResource(if (card.unlocked) R.string.vault_sk_passphrase_ok else R.string.vault_sk_need_passphrase) else null,
        ).joinToString(" · ")
        is Candidate.Ssh -> listOfNotNull(
            VaultPrivateKeys.algorithmLabel(card.publicBlob) ?: stringResource(if (c.publicOnly) R.string.vault_sk_kind_pub else R.string.vault_sk_kind_key),
            if (c.private != null && c.public != null) stringResource(R.string.vault_sk_pair) else null,
            if (c.publicOnly) stringResource(R.string.vault_sk_no_private) else null,
            if (card.needsPassphrase) stringResource(if (card.unlocked) R.string.vault_sk_passphrase_ok else R.string.vault_sk_need_passphrase) else null,
        ).joinToString(" · ")
        is Candidate.Skipped -> when (c.item.reason) {
            VaultSigningKeys.Skip.TOO_BIG -> stringResource(R.string.vault_sk_skip_big, Formatter.formatShortFileSize(ctx, c.item.file.size))
            VaultSigningKeys.Skip.CORRUPT -> stringResource(R.string.vault_sk_skip_corrupt)
            VaultSigningKeys.Skip.NO_KEY -> stringResource(R.string.vault_sk_skip_none)
            VaultSigningKeys.Skip.UNSUPPORTED -> stringResource(R.string.vault_sk_skip_unsupported)
        }
    }
}

@Composable
private fun StatusChip(card: Card, status: Status) {
    val (text, tone) = when {
        !card.include && status != Status.SKIPPED -> stringResource(R.string.vault_sk_st_off) to GcTone.Neutral
        status == Status.READY -> stringResource(R.string.vault_sk_st_ready) to GcTone.Ok
        status == Status.PUBLIC_ONLY -> stringResource(R.string.vault_sk_st_public) to GcTone.Info
        status == Status.DUPLICATE -> stringResource(R.string.vault_sk_st_dup) to GcTone.Neutral
        status == Status.KEY_WRONG -> stringResource(R.string.vault_sk_st_check) to GcTone.Warn
        status == Status.SKIPPED -> when ((card.candidate as Candidate.Skipped).item.reason) {
            VaultSigningKeys.Skip.TOO_BIG -> stringResource(R.string.vault_sk_st_big) to GcTone.Error
            VaultSigningKeys.Skip.UNSUPPORTED -> stringResource(R.string.vault_sk_st_unsupported) to GcTone.Neutral
            else -> stringResource(R.string.vault_sk_st_skipped) to GcTone.Neutral
        }
        // locked or wrong: a pair waiting for its passphrase says „Paar“, the rest „Gesperrt“
        (card.candidate as? Candidate.Ssh)?.let { it.private != null && it.public != null } == true -> stringResource(R.string.vault_sk_st_pair) to GcTone.Info
        else -> stringResource(R.string.vault_sk_st_locked) to GcTone.Warn
    }
    GcChip(text, tone = tone, small = true)
}

@Composable
private fun SigningKeyCard(card: Card, duplicate: Boolean, checking: Boolean, onChange: (Card) -> Unit, onCheck: ((Card) -> Card) -> Unit) {
    val x = GateControlTheme.extraColors
    val status = VaultSigningKeys.status(card, duplicate)
    val c = card.candidate
    val title = when (c) {
        is Candidate.Ssh -> if (c.private != null && c.public != null) {
            val pub = c.public.file.name
            c.private.file.name + " + " + if (VaultSigningKeys.baseName(pub) == VaultSigningKeys.baseName(c.private.file.name)) "." + pub.substringAfterLast('.') else pub
        } else c.files.first().name
        else -> c.files.first().name
    }
    VaultRowsCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val skipped = status == Status.SKIPPED || !card.include
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(if (skipped) x.panel2 else x.accentBg), contentAlignment = Alignment.Center) {
                    Icon(if (c is Candidate.Skipped) GcIcons.File else GcIcons.Key, contentDescription = null, tint = if (skipped) x.muted else x.accentText, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(kindLabel(card), style = MaterialTheme.typography.bodySmall, color = x.muted)
                }
                StatusChip(card, status)
            }
            if (c is Candidate.Skipped) return@Column
            if (card.include) {
                when (status) {
                    Status.DUPLICATE -> Text(stringResource(R.string.vault_sk_dup), style = MaterialTheme.typography.bodySmall, color = x.muted)
                    else -> CardBody(card, status, checking, onChange, onCheck)
                }
            }
            GcSecondaryButton(
                stringResource(if (card.include) R.string.vault_sk_exclude else R.string.vault_sk_include),
                onClick = { onChange(card.copy(include = !card.include)) }, fillWidth = false,
            )
        }
    }
}

@Composable
private fun CardBody(card: Card, status: Status, checking: Boolean, onChange: (Card) -> Unit, onCheck: ((Card) -> Card) -> Unit) {
    val x = GateControlTheme.extraColors
    when (val c = card.candidate) {
        is Candidate.Keystore -> {
            if (card.opened == null) {
                VaultPasswordField(
                    card.password, { onChange(card.copy(password = it, wrong = false)) }, stringResource(R.string.vault_sk_store_pw),
                    error = if (card.wrong) stringResource(R.string.vault_sk_store_wrong) else null,
                )
                GcOutlineButton(stringResource(R.string.vault_sk_unlock), onClick = { onCheck(VaultSigningKeys::unlock) }, icon = GcIcons.Lock, loading = checking, enabled = !checking)
                return
            }
            val opened = card.opened
            var menu by remember { mutableStateOf(false) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.vault_sk_alias), style = MaterialTheme.typography.titleSmall, color = x.muted)
                Box {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                            .border(1.dp, x.border2, RoundedCornerShape(14.dp)).clickable(role = Role.Button, enabled = opened.size > 1) { menu = true }.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(card.alias.orEmpty(), modifier = Modifier.weight(1f), fontFamily = MonoFontFamily)
                        if (opened.size > 1) GcChevron()
                    }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        opened.forEach { a -> DropdownMenuItem(text = { Text(a.name) }, onClick = { menu = false; onCheck { VaultSigningKeys.chooseAlias(it, a.name) } }) }
                    }
                }
            }
            if (card.chosen?.isKey == true) {
                if (card.keySame) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.vault_sk_key_pw), style = MaterialTheme.typography.titleSmall, color = x.muted)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                                .border(1.dp, x.border2, RoundedCornerShape(14.dp)).padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(stringResource(R.string.vault_sk_key_same), modifier = Modifier.weight(1f))
                            Icon(GcIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        }
                    }
                } else {
                    VaultPasswordField(
                        card.keyPassword, { onChange(card.copy(keyPassword = it)) }, stringResource(R.string.vault_sk_key_pw),
                        error = if (card.keyWrong) stringResource(R.string.vault_sk_key_wrong) else null,
                    )
                    if (!card.keyOk) GcOutlineButton(stringResource(R.string.vault_sk_check), onClick = { onCheck(VaultSigningKeys::checkKey) }, loading = checking, enabled = !checking)
                }
            }
            card.chosen?.cert?.let { cert ->
                Text(
                    stringResource(R.string.vault_sk_cert, VaultSigningKeys.shortFingerprint(cert.sha256), apiKeyDate(cert.notAfter.toString())),
                    style = MaterialTheme.typography.bodySmall, color = x.muted,
                )
            }
        }
        is Candidate.PemKeystore -> {
            if (card.needsPassphrase && !card.unlocked) PassphraseInput(card, checking, onChange, onCheck)
            c.item.certs.firstOrNull()?.let { cert ->
                Text(
                    stringResource(R.string.vault_sk_cert, VaultSigningKeys.shortFingerprint(cert.sha256), apiKeyDate(cert.notAfter.toString())),
                    style = MaterialTheme.typography.bodySmall, color = x.muted,
                )
            }
        }
        is Candidate.Ssh -> {
            if (card.needsPassphrase && !card.unlocked) PassphraseInput(card, checking, onChange, onCheck)
            if (c.publicOnly && status == Status.PUBLIC_ONLY) {
                GcBanner(tone = GcTone.Info, icon = GcIcons.Key) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.vault_sk_pub_only_title, c.public!!.file.name), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        Text(stringResource(R.string.vault_sk_pub_only), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        is Candidate.Skipped -> Unit
    }
}

@Composable
private fun PassphraseInput(card: Card, checking: Boolean, onChange: (Card) -> Unit, onCheck: ((Card) -> Card) -> Unit) {
    VaultPasswordField(
        card.password, { onChange(card.copy(password = it, wrong = false)) }, stringResource(R.string.vault_sk_passphrase),
        error = if (card.wrong) stringResource(R.string.vault_sk_passphrase_wrong) else null,
        hint = if (card.wrong) null else stringResource(R.string.vault_sk_passphrase_hint),
    )
    GcOutlineButton(stringResource(R.string.vault_sk_check), onClick = { onCheck(VaultSigningKeys::unlock) }, loading = checking, enabled = !checking)
}

// ─── the entry (mockups A4, A5) ──────────────────────────────────────

/** „Java-Keystore“, „PKCS#12-Keystore“, „Zertifikat (PEM)“ or „SSH-Schlüssel“ under the title; null for other API keys. */
@Composable
fun signingKindLabel(d: EntryData): String? {
    if (d.type != VaultApiKey.TYPE) return null
    return when (d.field("preset")) {
        VaultApiKey.PRESET_SSH -> stringResource(R.string.vault_ak_preset_ssh)
        VaultApiKey.PRESET_KEYSTORE -> when (remember(d) { VaultSigningKeys.stored(d)?.kind }) {
            "JKS" -> stringResource(R.string.vault_sk_kind_jks)
            "PEM" -> stringResource(R.string.vault_sk_kind_pem)
            "PKCS#12" -> stringResource(R.string.vault_sk_kind_p12)
            else -> stringResource(R.string.vault_ak_preset_keystore)
        }
        else -> null
    }
}

/** „Gültig“ of a `keystore` entry: from – until, coloured like the expiry. */
@Composable
fun VaultKeystoreValidRow(d: EntryData, from: String, until: String) {
    val x = GateControlTheme.extraColors
    val today = remember { java.time.LocalDate.now() }
    val e = VaultApiKey.expiry(d, today)
    VaultFieldRow(
        stringResource(R.string.vault_sk_valid),
        stringResource(R.string.vault_sk_valid_value, if (from.isBlank()) "…" else apiKeyDate(from), if (until.isBlank()) "…" else apiKeyDate(until)),
        valueColor = when {
            e?.expired == true -> MaterialTheme.colorScheme.error
            e?.soon == true -> x.warn
            else -> MaterialTheme.colorScheme.onSurface
        },
    )
}

/** The warning when the stored file no longer is the imported one (`fileSha256`). */
@Composable
fun VaultSigningKeyIntegrityNotice(d: EntryData) {
    val broken = remember(d) { VaultSigningKeys.integrityBroken(d) }
    if (!broken) return
    GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) {
        Text(stringResource(R.string.vault_sk_changed), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * The file actions of a signing key: a keystore „.jks speichern“ (system save dialog, original name) and „Als Base64“
 * (clipboard, cleared as usual); an SSH key „Privaten Schlüssel speichern“ and „.pub speichern“ (LF line ends).
 */
@Composable
fun VaultSigningKeyActions(d: EntryData, clipboardSeconds: Int, onMessage: (String) -> Unit) {
    if (d.type != VaultApiKey.TYPE) return
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = pending
        pending = null
        if (uri == null || bytes == null) return@rememberLauncherForActivityResult
        val ok = runCatching { context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } != null }.getOrDefault(false)
        onMessage(resources.getString(if (ok) R.string.vault_sk_saved else R.string.vault_sk_save_failed))
    }
    fun save(file: Pair<String, ByteArray>) {
        pending = file.second
        saver.launch(file.first)
    }
    when (d.field("preset")) {
        VaultApiKey.PRESET_KEYSTORE -> {
            val stored = remember(d) { VaultSigningKeys.stored(d) } ?: return
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GcPrimaryButton(stringResource(R.string.vault_sk_save, stored.ext), onClick = { save(stored.name to stored.bytes) }, icon = GcIcons.Download, modifier = Modifier.weight(1f), minHeight = 52.dp)
                GcOutlineButton(stringResource(R.string.vault_sk_copy_b64), onClick = {
                    val label = resources.getString(R.string.vault_sk_b64_label)
                    VaultClipboard.copy(context, java.util.Base64.getEncoder().encodeToString(stored.bytes), true, clipboardSeconds)
                    onMessage(resources.getString(R.string.vault_copied_secret, label, clipboardSeconds))
                }, icon = GcIcons.Copy, modifier = Modifier.weight(1f), minHeight = 52.dp)
            }
        }
        VaultApiKey.PRESET_SSH -> {
            val priv = remember(d) { VaultSigningKeys.sshPrivateFile(d) }
            val pub = remember(d) { VaultSigningKeys.sshPublicFile(d) }
            if (priv == null && pub == null) return
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (priv != null) GcPrimaryButton(stringResource(R.string.vault_sk_save_private), onClick = { save(priv) }, icon = GcIcons.Download, minHeight = 52.dp)
                if (pub != null) GcOutlineButton(stringResource(R.string.vault_sk_save_pub), onClick = { save(pub) }, icon = GcIcons.Download)
            }
        }
    }
}
