package com.gatecontrol.android.ui.vault

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcChevron
import com.gatecontrol.android.ui.components.GcChip
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcSecondaryButton
import com.gatecontrol.android.ui.components.GcSectionLabel
import com.gatecontrol.android.ui.components.GcSwitchRow
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.components.SecureScreenEffect
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.ui.theme.MonoFontFamily
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VaultBackupCodes
import com.gatecontrol.android.vault.VaultPdfText
import com.gatecontrol.android.vault.VaultRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

// ─── reading a file or a share (in memory only) ─────────────────────────────

/**
 * What the backup code import reads: the text (null with [error]), where it came from ([source]: file, pdf, paste,
 * manual) and, for a file, its [uri] and name. Read into memory only — no copy in the cache, nothing written.
 */
data class VaultBackupInput(
    val text: String?,
    val source: String,
    val fileName: String? = null,
    val uri: Uri? = null,
    val error: String? = null,
    /** Pasted from the clipboard: afterwards „Zwischenablage leeren?“. */
    val fromClipboard: Boolean = false,
)

/** How the original file can go after the import. */
enum class VaultBackupDelete { NONE, DOCUMENT, MEDIA }

object VaultBackupFiles {
    /** What a file picker / a share offers: text files and PDFs (some apps send a .txt as octet-stream). */
    val PICK_TYPES = arrayOf("text/*", "application/pdf", "application/octet-stream")

    /** A file → its text (a PDF through [VaultPdfText]); runs off the main thread. */
    fun read(context: Context, uri: Uri): VaultBackupInput {
        val r = context.contentResolver
        val name = runCatching {
            r.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        val type = runCatching { r.getType(uri) }.getOrNull()
        val bytes = runCatching {
            r.openInputStream(uri)?.use { s ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (out.size() <= VaultPdfText.MAX_BYTES) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                buf.fill(0)
                out.toByteArray()
            }
        }.getOrNull() ?: return VaultBackupInput(null, "file", name, uri, error = "unreadable")
        try {
            if (bytes.size > VaultPdfText.MAX_BYTES) return VaultBackupInput(null, "file", name, uri, error = "pdf_large")
            val pdf = type == "application/pdf" || (bytes.size >= 5 && String(bytes, 0, minOf(bytes.size, 1024), Charsets.ISO_8859_1).contains("%PDF-"))
            if (pdf) {
                val (text, error) = VaultPdfText.text(bytes)
                return VaultBackupInput(text, "pdf", name, uri, error = error)
            }
            val text = VaultBackupCodes.decode(bytes)
            if (text.length > VaultBackupCodes.MAX_TEXT) return VaultBackupInput(null, "file", name, uri, error = "too_large")
            return VaultBackupInput(text, "file", name, uri)
        } finally {
            bytes.fill(0)
        }
    }

    /** Can the original go: a document that allows it, a media file (the system asks), or not at all. */
    fun deletable(context: Context, uri: Uri): VaultBackupDelete = runCatching {
        when {
            uri.authority == MediaStore.AUTHORITY -> VaultBackupDelete.MEDIA
            DocumentsContract.isDocumentUri(context, uri) -> context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use { c ->
                if (c.moveToFirst() && (c.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0) VaultBackupDelete.DOCUMENT else VaultBackupDelete.NONE
            } ?: VaultBackupDelete.NONE
            else -> VaultBackupDelete.NONE
        }
    }.getOrDefault(VaultBackupDelete.NONE)

    /** The clipboard's text (null: none). */
    fun clipboardText(context: Context): String? = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun clearClipboard(context: Context) {
        runCatching { (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.clearPrimaryClip() }
    }
}

/** An input's error as one line. */
@Composable
private fun backupErrorText(code: String): String = stringResource(
    when (code) {
        "too_large" -> R.string.vault_bk_err_too_large
        "pdf_large" -> R.string.vault_bk_err_pdf_large
        "encrypted" -> R.string.vault_bk_err_encrypted
        "no_text" -> R.string.vault_bk_err_no_text
        "too_many" -> R.string.vault_bk_err_too_many
        "clipboard" -> R.string.vault_bk_err_clipboard_empty
        else -> R.string.vault_bk_err_unreadable
    },
)

// ─── the section of an entry ────────────────────────────────────────────────

/** A code as the list shows it hidden: its groups as dots ("•••• ••••"). */
private fun masked(code: String): String = code.map { if (it == ' ' || it == '-') it else '•' }.joinToString("")

@Composable
private fun backupSourceText(source: String?): String? = when (source) {
    "file" -> stringResource(R.string.vault_bk_src_file)
    "pdf" -> stringResource(R.string.vault_bk_src_pdf)
    "paste" -> stringResource(R.string.vault_bk_src_paste)
    "manual" -> stringResource(R.string.vault_bk_src_manual)
    "note" -> stringResource(R.string.vault_bk_src_note)
    "import" -> stringResource(R.string.vault_bk_src_import)
    else -> null
}

/** The badge of a list row („7/10“): yellow at 2 or fewer, red at none. */
@Composable
fun VaultBackupBadge(d: EntryData) {
    val info = VaultBackupCodes.summary(d) ?: return
    val desc = stringResource(R.string.vault_bk_badge_desc, info.left, info.total)
    GcChip(
        "${info.left}/${info.total}",
        tone = when (info.state) {
            VaultBackupCodes.STATE_EMPTY -> GcTone.Error
            VaultBackupCodes.STATE_LOW -> GcTone.Warn
            else -> GcTone.Neutral
        },
        small = true,
        modifier = Modifier.semantics { contentDescription = desc },
    )
}

/**
 * „Backup-Codes“ of a login / 2FA entry: the count, the codes with a tick each, hidden until „Anzeigen“ (60 s, or
 * until the page is left), „Nächsten kopieren“, „Importieren“. A tap on a code copies it ([onCopied] offers „Als
 * verbraucht“) — copying never ticks. [canTick] false (read access, emergency access, the trash): no ticks, no import.
 */
@Composable
fun VaultBackupSection(
    data: EntryData,
    canTick: Boolean,
    clipboardSeconds: Int,
    readOnlyHint: Boolean,
    onTick: (key: String, used: Boolean) -> Unit,
    onImport: () -> Unit,
    onCopied: (VaultBackupCodes.Code) -> Unit,
) {
    val x = GateControlTheme.extraColors
    val context = LocalContext.current
    if (!VaultBackupCodes.place(data)) return
    if (!data.backupEditable) {
        GcBanner(tone = GcTone.Info, icon = GcIcons.Key) {
            Text(stringResource(R.string.vault_bk_later), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    val codes = remember(data.backup) { VaultBackupCodes.codes(data.backup) }
    val info = remember(data.backup) { VaultBackupCodes.info(data.backup) }
    if (codes.isEmpty() || info == null) {
        if (canTick) GcSecondaryButton(stringResource(R.string.vault_bk_import_codes), onClick = onImport, icon = GcIcons.Key, fillWidth = false)
        return
    }
    var shown by remember { mutableStateOf(false) }
    // hidden again after 60 s (and when the page goes: the state goes with it)
    LaunchedEffect(shown) {
        if (shown) {
            delay(60_000)
            shown = false
        }
    }
    if (shown) SecureScreenEffect()
    fun copy(c: VaultBackupCodes.Code) {
        VaultClipboard.copy(context, c.c, true, clipboardSeconds)
        onCopied(c)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            GcSectionLabel(stringResource(R.string.vault_bk_title), Modifier.weight(1f))
            GcChip(
                if (info.single) stringResource(if (info.left == 0) R.string.vault_bk_single_used else R.string.vault_bk_single) else stringResource(R.string.vault_bk_left, info.left, info.total),
                tone = when (info.state) {
                    VaultBackupCodes.STATE_EMPTY -> GcTone.Error
                    VaultBackupCodes.STATE_LOW -> GcTone.Warn
                    else -> GcTone.Ok
                },
                small = true,
            )
        }
        when (info.state) {
            VaultBackupCodes.STATE_EMPTY -> GcBanner(tone = GcTone.Error, icon = GcIcons.Alert) {
                Text(stringResource(R.string.vault_bk_empty), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
            }
            VaultBackupCodes.STATE_LOW -> GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) {
                Text(pluralStringResource(R.plurals.vault_bk_low, info.left, info.left), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
            }
        }
        VaultRowsCard {
            codes.forEachIndexed { i, c ->
                if (i > 0) GcRowDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = if (canTick) 4.dp else 16.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (canTick) {
                        val desc = stringResource(if (c.isUsed) R.string.vault_bk_untick_desc else R.string.vault_bk_tick_desc, if (shown || c.isUsed) c.c else stringResource(R.string.vault_bk_hidden_desc))
                        Checkbox(
                            checked = c.isUsed, onCheckedChange = { onTick(c.key, it) },
                            colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
                            modifier = Modifier.semantics { contentDescription = desc },
                        )
                    }
                    // used codes stay visible, struck through, to compare with the printout
                    val visible = shown || c.isUsed
                    Text(
                        if (visible) c.c else masked(c.c),
                        fontFamily = MonoFontFamily, fontWeight = FontWeight.Medium,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (c.isUsed) x.faint else MaterialTheme.colorScheme.onSurface,
                        textDecoration = if (c.isUsed) TextDecoration.LineThrough else null,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).clickable(role = Role.Button) { copy(c) }.padding(vertical = 14.dp),
                    )
                    com.gatecontrol.android.ui.components.GcIconButton(
                        GcIcons.Copy, stringResource(R.string.vault_bk_copy_desc, if (visible) c.c else stringResource(R.string.vault_bk_hidden_desc)),
                        onClick = { copy(c) }, size = 44.dp, iconSize = 18.dp,
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            GcSecondaryButton(
                stringResource(if (shown) R.string.vault_bk_hide else R.string.vault_bk_show), onClick = { shown = !shown },
                icon = if (shown) GcIcons.EyeOff else GcIcons.Eye, fillWidth = false,
            )
            val next = codes.firstOrNull { !it.isUsed }
            if (next != null) GcSecondaryButton(stringResource(R.string.vault_bk_copy_next), onClick = { copy(next) }, icon = GcIcons.Copy, fillWidth = false)
        }
        if (canTick) GcSecondaryButton(stringResource(R.string.vault_bk_import), onClick = onImport, icon = GcIcons.Download, fillWidth = false)
        if (readOnlyHint) Text(stringResource(R.string.vault_bk_read_only), style = MaterialTheme.typography.bodySmall, color = x.muted, modifier = Modifier.padding(horizontal = 4.dp))
        val footer = listOfNotNull(
            info.added?.let { day ->
                val src = backupSourceText(info.source)
                if (src != null) stringResource(R.string.vault_bk_footer_added_src, apiKeyDate(day), src) else stringResource(R.string.vault_bk_footer_added, apiKeyDate(day))
            },
            info.lastUsed?.let { stringResource(R.string.vault_bk_footer_used, apiKeyDate(it)) },
        ).joinToString(" · ")
        if (footer.isNotEmpty()) Text(footer, style = MaterialTheme.typography.bodySmall, color = x.faint, modifier = Modifier.padding(horizontal = 4.dp))
    }
}

/** „„3385 6102“ kopiert · ALS VERBRAUCHT“ at the bottom of the entry, gone after a few seconds. */
@Composable
fun VaultBackupCopiedBar(code: VaultBackupCodes.Code?, canTick: Boolean, onMark: (VaultBackupCodes.Code) -> Unit, onGone: () -> Unit, modifier: Modifier = Modifier) {
    if (code == null) return
    LaunchedEffect(code) {
        delay(6000)
        onGone()
    }
    Row(
        modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.onBackground)
            .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 44.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(GcIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
        Text(
            stringResource(R.string.vault_bk_copied, code.c), color = MaterialTheme.colorScheme.background, style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (canTick && !code.isUsed) {
            TextButton(onClick = { onMark(code); onGone() }) {
                Text(stringResource(R.string.vault_bk_mark_used).uppercase(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

/** „In der Notiz stehen 10 Backup-Codes. Übernehmen?“ — with a dialog that may remove the lines / the field. */
@Composable
fun VaultBackupOfferNotice(data: EntryData, onTake: (EntryData) -> Unit) {
    val offer = remember(data) { VaultBackupCodes.offer(data) } ?: return
    var open by remember { mutableStateOf(false) }
    val n = offer.codes.size
    val text = if (offer.from == VaultBackupCodes.FROM_NOTE) pluralStringResource(R.plurals.vault_bk_offer_note, n, n) else pluralStringResource(R.plurals.vault_bk_offer_custom, n, n, offer.name)
    GcBanner(tone = GcTone.Info, icon = GcIcons.Key) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            GcOutlineButton(stringResource(R.string.vault_bk_offer_take), onClick = { open = true }, icon = GcIcons.Key, fillWidth = false)
        }
    }
    if (open) {
        var remove by remember { mutableStateOf(true) }
        val info = VaultBackupCodes.info(data.backup)
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.vault_bk_offer_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecureScreenEffect()
                    Text(offer.codes.joinToString("\n") { it.c + if (it.used) " ✓" else "" }, fontFamily = MonoFontFamily, style = MaterialTheme.typography.bodyMedium)
                    if (info != null) Text(stringResource(R.string.vault_bk_replace, info.total, info.used), style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.warn)
                    GcSwitchRow(
                        label = stringResource(if (offer.from == VaultBackupCodes.FROM_NOTE) R.string.vault_bk_offer_remove_note else R.string.vault_bk_offer_remove_field),
                        description = null, checked = remove, onCheckedChange = { remove = it },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    open = false
                    onTake(VaultBackupCodes.takeOver(data, offer, remove = remove))
                }) { Text(stringResource(R.string.vault_bk_offer_take)) }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.vault_cancel)) } },
        )
    }
}

// ─── the import ─────────────────────────────────────────────────────────────

/** Where the codes go: an entry, or a new login ([NEW]). */
private const val NEW = "\u0000new"

/** A code of the preview: chosen or not (a code that looks different is not chosen at first). */
private data class Pick(val c: String, val used: Boolean, val sure: Boolean, val chosen: Boolean)

/**
 * „Backup-Codes importieren“ (mockups 2 and 3): the text of a file, a share or the clipboard → the codes (the
 * reference's parser), a preview to correct, where they go (the entry that fits, a new login, another one), then
 * „Originaldatei löschen?“ / „Zwischenablage leeren?“. [start]: what a share or the import page brought;
 * [fixedEntry]: opened from an entry (the target is set). [onClose] with the entry the codes went to (null: none).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultBackupImportSheet(
    viewModel: VaultViewModel,
    start: VaultBackupInput?,
    fixedEntry: String?,
    onClose: (String?) -> Unit,
) {
    val x = GateControlTheme.extraColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val vaults by viewModel.vaults.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf(start) }
    var typed by remember { mutableStateOf("") }
    var reading by remember { mutableStateOf(false) }
    var picks by remember { mutableStateOf<List<Pick>?>(null) }
    var parsed by remember { mutableStateOf<VaultBackupCodes.Parsed?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    var target by remember { mutableStateOf<String?>(fixedEntry) }
    var newTitle by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var newVault by remember { mutableStateOf<String?>(null) }
    var vaultMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // after the save: „Originaldatei löschen?“ / „Zwischenablage leeren?“ (both never chosen ahead)
    var savedId by remember { mutableStateOf<String?>(null) }
    var askDelete by remember { mutableStateOf(false) }
    var askClipboard by remember { mutableStateOf(false) }
    val writable = vaults.filter { it.vault.canWrite }
    val writableIds = writable.map { it.id }.toSet()
    val candidates = entries.filter { !it.trashed && it.vaultId in writableIds && it.data.known && it.data.type in VaultBackupCodes.TYPES && it.data.backupEditable }
    val msgReadOnly = stringResource(R.string.vault_save_readonly)
    val msgTooLarge = stringResource(R.string.vault_save_too_large)
    val msgLocked = stringResource(R.string.vault_save_locked)
    val msgKeyFirst = stringResource(R.string.vault_key_first)
    val msgOnHold = stringResource(R.string.vault_key_on_hold)
    val msgUnknownKey = stringResource(R.string.vault_key_unknown)
    val msgSaved = stringResource(R.string.vault_bk_saved)
    val msgDeleted = stringResource(R.string.vault_bk_deleted)
    val msgDeleteFailed = stringResource(R.string.vault_bk_delete_failed)
    val msgCleared = stringResource(R.string.vault_bk_clip_cleared)
    val msgNoTarget = stringResource(R.string.vault_bk_no_target)
    val defaultTitle = stringResource(R.string.vault_bk_title)

    fun take(i: VaultBackupInput) {
        input = i
        error = null
        editing = null
        val text = i.text
        if (text == null) {
            parsed = null
            picks = null
            return
        }
        val r = VaultBackupCodes.parse(text, i.fileName)
        parsed = r
        picks = r.codes.map { Pick(it.c, it.used, it.sure, it.sure) }
        if (fixedEntry == null) {
            val t = VaultBackupCodes.target(candidates.map(VaultBackupCodes::targetEntry), r.service, r.account, writableIds)
            target = t.best ?: NEW
        }
        if (newTitle.isBlank()) newTitle = r.service
    }
    LaunchedEffect(Unit) { start?.let { take(it) } }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            reading = true
            val i = withContext(Dispatchers.IO) { VaultBackupFiles.read(context, uri) }
            reading = false
            take(i)
        }
    }
    val mediaDelete = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_OK) Toast.makeText(context, msgDeleted, Toast.LENGTH_SHORT).show()
        if (input?.fromClipboard == true) askClipboard = true else onClose(savedId)
    }

    fun finishAfterSave() {
        val i = input
        val uri = i?.uri
        when {
            uri != null && VaultBackupFiles.deletable(context, uri) != VaultBackupDelete.NONE -> askDelete = true
            uri != null -> {
                Toast.makeText(context, R.string.vault_bk_delete_elsewhere, Toast.LENGTH_LONG).show()
                onClose(savedId)
            }
            i?.fromClipboard == true -> askClipboard = true
            else -> onClose(savedId)
        }
    }

    fun save() {
        val chosen = picks.orEmpty().filter { it.chosen }
        if (chosen.isEmpty()) return
        val codes = chosen.map { VaultBackupCodes.NewCode(it.c, it.used) }
        val source = input?.source ?: "manual"
        val t = target ?: return run { error = msgNoTarget }
        busy = true
        error = null
        val done: (VaultRepository.Save) -> Unit = { r ->
            busy = false
            when (r) {
                is VaultRepository.Save.Ok -> {
                    savedId = r.id
                    Toast.makeText(context, msgSaved, Toast.LENGTH_SHORT).show()
                    finishAfterSave()
                }
                VaultRepository.Save.ReadOnly -> error = msgReadOnly
                VaultRepository.Save.TooLarge -> error = msgTooLarge
                VaultRepository.Save.Locked -> error = msgLocked
                VaultRepository.Save.KeyCheck -> error = msgKeyFirst
                VaultRepository.Save.OnHold -> error = msgOnHold
                VaultRepository.Save.UnknownKey -> error = msgUnknownKey
                is VaultRepository.Save.Changed -> error = null
            }
        }
        if (t == NEW) {
            val vault = newVault ?: writable.firstOrNull { it.vault.personal }?.id ?: writable.firstOrNull()?.id ?: return run { busy = false; error = msgReadOnly }
            val title = newTitle.trim().ifEmpty { parsed?.service.orEmpty() }.ifEmpty { defaultTitle }
            viewModel.save(null, vault, VaultBackupCodes.newEntry(title, codes, source), done)
        } else {
            val e = viewModel.repository.entry(t) ?: return run { busy = false; error = msgReadOnly }
            viewModel.saveOnTop(e, e.vaultId, VaultBackupCodes.apply(e.data, codes, source), done)
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy && savedId == null) onClose(null) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        // the codes are shown in the clear here: no screenshot, no recording
        SecureScreenEffect()
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val r = parsed
            val list = picks
            if (r == null || list == null) {
                // ── where the text comes from ──
                Text(stringResource(R.string.vault_bk_import_codes), style = MaterialTheme.typography.headlineSmall)
                input?.error?.let { e ->
                    GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) { Text(backupErrorText(e), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GcOutlineButton(stringResource(R.string.vault_bk_pick_file), onClick = { pick.launch(VaultBackupFiles.PICK_TYPES) }, icon = GcIcons.File, modifier = Modifier.weight(1f))
                    GcOutlineButton(stringResource(R.string.vault_bk_paste), onClick = {
                        val t = VaultBackupFiles.clipboardText(context)
                        if (t == null) input = VaultBackupInput(null, "paste", error = "clipboard")
                        else if (t.length > VaultBackupCodes.MAX_TEXT) input = VaultBackupInput(null, "paste", error = "too_large", fromClipboard = true)
                        else take(VaultBackupInput(t, "paste", fromClipboard = true))
                    }, icon = GcIcons.Copy, modifier = Modifier.weight(1f))
                }
                if (reading) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                GcTextField(
                    typed, { typed = it.take(VaultBackupCodes.MAX_TEXT) }, stringResource(R.string.vault_bk_text_label), singleLine = false, mono = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                Text(stringResource(R.string.vault_bk_source_info), style = MaterialTheme.typography.bodySmall, color = x.muted)
                GcPrimaryButton(stringResource(R.string.vault_bk_read_button), onClick = { take(VaultBackupInput(typed, "manual")) }, enabled = typed.isNotBlank(), minHeight = 52.dp)
                GcSecondaryButton(stringResource(R.string.vault_cancel), onClick = { onClose(null) })
                return@Column
            }
            // ── what was found ──
            val chosen = list.count { it.chosen }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(pluralStringResource(R.plurals.vault_bk_found, list.size, list.size), style = MaterialTheme.typography.headlineSmall)
                val sub = listOfNotNull(input?.fileName, r.service.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.vault_bk_service_found, it) }).joinToString(" · ")
                if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val text = editing
            if (text != null) {
                GcTextField(
                    text, { editing = it }, stringResource(R.string.vault_bk_edit_label), singleLine = false, mono = true,
                    hint = stringResource(R.string.vault_bk_edit_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                GcOutlineButton(stringResource(R.string.vault_bk_edit_done), onClick = {
                    picks = text.split('\n').mapNotNull { raw ->
                        var t = VaultBackupCodes.jsTrim(raw)
                        val used = t.endsWith("✓") || t.endsWith("✔")
                        if (used) t = VaultBackupCodes.jsTrim(t.dropLast(1))
                        VaultBackupCodes.clean(t).takeIf { it.isNotEmpty() }?.let { Pick(it, used, true, true) }
                    }.distinctBy { VaultBackupCodes.key(it.c) }.take(VaultBackupCodes.MAX_CODES)
                    editing = null
                }, icon = GcIcons.Check, fillWidth = false)
            } else {
                if (list.isEmpty()) {
                    GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) { Text(stringResource(R.string.vault_bk_none), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium) }
                } else {
                    VaultRowsCard {
                        list.chunked(2).forEachIndexed { row, pair ->
                            if (row > 0) GcRowDivider()
                            Row(Modifier.fillMaxWidth()) {
                                pair.forEach { p ->
                                    val idx = list.indexOf(p)
                                    Row(
                                        Modifier.weight(1f).heightIn(min = 48.dp)
                                            .background(if (!p.sure) x.warnBg else Color.Transparent)
                                            .clickable(role = Role.Checkbox) { picks = list.toMutableList().also { it[idx] = p.copy(chosen = !p.chosen) } }
                                            .padding(horizontal = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(checked = p.chosen, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary))
                                        Text(
                                            p.c, fontFamily = MonoFontFamily, style = MaterialTheme.typography.bodyMedium,
                                            color = if (!p.sure) x.warn else if (p.used) x.faint else MaterialTheme.colorScheme.onSurface,
                                            textDecoration = if (p.used) TextDecoration.LineThrough else null,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
                val odd = list.count { !it.sure }
                if (odd > 0) Text(pluralStringResource(R.plurals.vault_bk_odd, odd, odd), style = MaterialTheme.typography.bodySmall, color = x.warn)
                if (r.single) Text(stringResource(R.string.vault_bk_single_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
                val sure = list.count { it.sure }
                if (r.expected != null && r.expected != sure && !r.single) Text(stringResource(R.string.vault_bk_expected, r.expected!!, sure), style = MaterialTheme.typography.bodySmall, color = x.muted)
                r.error?.let { Text(backupErrorText(it), style = MaterialTheme.typography.bodySmall, color = x.warn) }
                GcSecondaryButton(stringResource(R.string.vault_bk_edit), onClick = {
                    editing = list.filter { it.chosen || !it.sure }.joinToString("\n") { it.c + if (it.used) " ✓" else "" }
                }, icon = GcIcons.Edit, fillWidth = false)
            }

            // ── where they go ──
            GcSectionLabel(stringResource(R.string.vault_bk_save_in), Modifier.padding(start = 4.dp, top = 4.dp))
            val ranked = remember(r, candidates.size) {
                VaultBackupCodes.target(candidates.map(VaultBackupCodes::targetEntry), r.service, r.account, writableIds).ranked
            }
            val byId = candidates.associateBy { it.id }
            val shownTargets = (listOfNotNull(fixedEntry?.let { byId[it] }) + ranked.mapNotNull { byId[it.id] } +
                listOfNotNull(target?.takeIf { it != NEW }?.let { byId[it] })).distinctBy { it.id }
            val whyById = ranked.associate { it.id to it.why }
            VaultRowsCard {
                shownTargets.forEachIndexed { i, e ->
                    if (i > 0) GcRowDivider()
                    TargetRow(e, selected = target == e.id, why = whyById[e.id].orEmpty(), onClick = { target = e.id })
                }
                if (shownTargets.isNotEmpty()) GcRowDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.RadioButton) { target = NEW }.padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(target == NEW, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = MaterialTheme.colorScheme.primary))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (newTitle.isNotBlank()) stringResource(R.string.vault_bk_new_entry, newTitle.trim()) else stringResource(R.string.vault_bk_new_entry_plain),
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(stringResource(R.string.vault_bk_new_hint), style = MaterialTheme.typography.bodySmall, color = x.muted)
                    }
                }
                GcRowDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button) { searching = !searching }.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(GcIcons.Search, null, tint = x.muted, modifier = Modifier.size(20.dp))
                    Text(stringResource(R.string.vault_bk_search), style = MaterialTheme.typography.bodyLarge, color = x.muted, modifier = Modifier.weight(1f))
                }
            }
            if (searching) {
                GcTextField(query, { query = it }, stringResource(R.string.vault_bk_search_label))
                val q = query.trim()
                val found = if (q.isEmpty()) emptyList() else candidates.filter { it.data.title.contains(q, ignoreCase = true) || it.data.username.contains(q, ignoreCase = true) }.take(8)
                if (found.isNotEmpty()) {
                    VaultRowsCard {
                        found.forEachIndexed { i, e ->
                            if (i > 0) GcRowDivider()
                            TargetRow(e, selected = target == e.id, why = emptyList(), onClick = { target = e.id; searching = false; query = "" })
                        }
                    }
                }
            }
            if (target == NEW) {
                GcTextField(newTitle, { newTitle = it }, stringResource(R.string.vault_bk_new_title))
                if (writable.size > 1) {
                    val v = writable.firstOrNull { it.id == newVault } ?: writable.firstOrNull { it.vault.personal } ?: writable.first()
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.vault_field_vault), style = MaterialTheme.typography.titleSmall, color = x.muted)
                        Box {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                                    .border(1.dp, x.border2, RoundedCornerShape(14.dp)).clickable(role = Role.Button) { vaultMenu = true }.padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(v.name, modifier = Modifier.weight(1f))
                                GcChevron()
                            }
                            DropdownMenu(vaultMenu, onDismissRequest = { vaultMenu = false }) {
                                writable.forEach { w -> DropdownMenuItem(text = { Text(w.name) }, onClick = { newVault = w.id; vaultMenu = false }) }
                            }
                        }
                    }
                }
            } else {
                val info = target?.let { byId[it] }?.let { VaultBackupCodes.info(it.data.backup) }
                if (info != null) {
                    GcBanner(tone = GcTone.Warn, icon = GcIcons.Alert) {
                        Text(stringResource(R.string.vault_bk_replace, info.total, info.used), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            GcPrimaryButton(
                pluralStringResource(R.plurals.vault_bk_save_button, chosen, chosen), onClick = { save() },
                enabled = chosen > 0 && editing == null && target != null && savedId == null, loading = busy, minHeight = 52.dp,
            )
            GcSecondaryButton(stringResource(R.string.vault_cancel), onClick = { onClose(savedId) })
        }
    }

    if (askDelete) {
        val i = input
        AlertDialog(
            onDismissRequest = { },
            title = { Text(stringResource(R.string.vault_bk_delete_title)) },
            text = { Text(stringResource(R.string.vault_bk_delete_text, i?.fileName ?: "…")) },
            confirmButton = {
                TextButton(onClick = {
                    askDelete = false
                    val uri = i?.uri
                    if (uri != null && VaultBackupFiles.deletable(context, uri) == VaultBackupDelete.MEDIA) {
                        // the system asks itself (and deletes)
                        val ok = runCatching {
                            mediaDelete.launch(IntentSenderRequest.Builder(MediaStore.createDeleteRequest(context.contentResolver, listOf(uri)).intentSender).build())
                        }.isSuccess
                        if (!ok) {
                            Toast.makeText(context, msgDeleteFailed, Toast.LENGTH_LONG).show()
                            onClose(savedId)
                        }
                        return@TextButton
                    }
                    val ok = uri != null && runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)
                    Toast.makeText(context, if (ok) msgDeleted else msgDeleteFailed, Toast.LENGTH_LONG).show()
                    if (i?.fromClipboard == true) askClipboard = true else onClose(savedId)
                }) { Text(stringResource(R.string.vault_bk_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { askDelete = false; onClose(savedId) }) { Text(stringResource(R.string.vault_bk_keep)) } },
        )
    }
    if (askClipboard) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text(stringResource(R.string.vault_bk_clear_clip_title)) },
            text = { Text(stringResource(R.string.vault_bk_clear_clip_text)) },
            confirmButton = {
                TextButton(onClick = {
                    askClipboard = false
                    VaultBackupFiles.clearClipboard(context)
                    Toast.makeText(context, msgCleared, Toast.LENGTH_SHORT).show()
                    onClose(savedId)
                }) { Text(stringResource(R.string.vault_bk_clear)) }
            },
            dismissButton = { TextButton(onClick = { askClipboard = false; onClose(savedId) }) { Text(stringResource(R.string.vault_bk_keep)) } },
        )
    }
}

/** One entry the codes can go to: its letter, title, user name and why it fits. */
@Composable
private fun TargetRow(e: Entry, selected: Boolean, why: List<String>, onClick: () -> Unit) {
    val x = GateControlTheme.extraColors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.RadioButton, onClick = onClick).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = MaterialTheme.colorScheme.primary))
        VaultAvatar(e.data)
        Column(Modifier.weight(1f)) {
            Text(e.data.title.ifBlank { "–" }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val reasons = why.distinct().map {
                when (it) {
                    "title" -> stringResource(R.string.vault_bk_why_title)
                    "user" -> stringResource(R.string.vault_bk_why_user)
                    "url" -> stringResource(R.string.vault_bk_why_url)
                    else -> stringResource(R.string.vault_bk_why_app)
                }
            }
            val sub = listOfNotNull(e.data.username.takeIf { it.isNotBlank() }, reasons.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.vault_bk_fits, it.joinToString(" + ")) })
            if (sub.isNotEmpty()) Text(sub.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        VaultBackupBadge(e.data)
    }
}
