package com.gatecontrol.android.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.R
import com.gatecontrol.android.account.Unsent
import com.gatecontrol.android.account.UnsentAnswer
import com.gatecontrol.android.account.UnsentKind

/** „3 Nachrichten sind noch nicht gesendet. Beim Wechsel gehen sie verloren. Trotzdem wechseln?“ — before another sign-in takes the place of this one. */
@Composable
fun UnsentDialog(unsent: Unsent, onAnswer: (UnsentAnswer) -> Unit) {
    val downloadsOnly = unsent.waiting.all { it.first == UnsentKind.DOWNLOADS }
    val unclear = unsent.unclear
    val title = when {
        unclear != null -> R.string.account_unclear_title
        downloadsOnly -> R.string.account_downloads_title
        else -> R.string.account_unsent_title
    }
    AlertDialog(
        onDismissRequest = { onAnswer(UnsentAnswer.LATER) },
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text(stringResource(title), style = MaterialTheme.typography.headlineMedium) },
        text = {
            val waiting = unsent.waiting
            val messages = waiting.singleOrNull()?.takeIf { it.first == UnsentKind.MESSAGES && unclear == null }?.second
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (unsent.personUnknown) Text(stringResource(R.string.account_person_unknown))
                if (messages != null) {
                    Text(pluralStringResource(R.plurals.account_unsent_messages_only, messages, messages))
                } else {
                    if (unclear != null) {
                        // downloads are not sent: they are kept or deleted
                        val sent = waiting.none { it.first == UnsentKind.DOWNLOADS }
                        Text(stringResource(if (sent) R.string.account_unclear_waiting else R.string.account_unclear_here))
                    }
                    Column { waiting.forEach { (kind, n) -> Text("• " + pluralStringResource(labelOf(kind), n, n)) } }
                    when {
                        unclear == null -> Text(stringResource(R.string.account_unsent_question))
                        unclear.newNumber -> Text(stringResource(R.string.account_unclear_number))
                        unclear.unnamed -> Text(stringResource(R.string.account_unclear_unnamed))
                        unclear.newName == null -> Text(stringResource(R.string.account_unclear_server))
                        unclear.newName.isBlank() -> Text(stringResource(R.string.account_unclear_name_unknown))
                        else -> Text(stringResource(R.string.account_unclear_name, unclear.newName))
                    }
                    if (unclear != null) Text(stringResource(if (downloadsOnly) R.string.account_unclear_delete else R.string.account_unclear_discard))
                }
            }
        },
        confirmButton = {
            if (unclear != null) {
                TextButton(onClick = { onAnswer(UnsentAnswer.KEEP) }) { Text(stringResource(if (downloadsOnly) R.string.account_keep else R.string.account_go_on_sending)) }
            } else {
                TextButton(onClick = { onAnswer(UnsentAnswer.SWITCH) }) { Text(stringResource(if (unsent.personUnknown) R.string.account_switch_anyway else R.string.account_unsent_switch)) }
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(UnsentAnswer.LATER) }) {
                Text(stringResource(if (unclear != null) R.string.account_not_now else if (unsent.personUnknown) R.string.account_later else R.string.cancel))
            }
            if (unclear != null) {
                TextButton(onClick = { onAnswer(UnsentAnswer.SWITCH) }) { Text(stringResource(if (downloadsOnly) R.string.account_delete else R.string.account_do_not_send)) }
            }
        },
    )
}

private fun labelOf(kind: UnsentKind): Int = when (kind) {
    UnsentKind.MESSAGES -> R.plurals.account_unsent_messages
    UnsentKind.SHOPPING -> R.plurals.account_unsent_shopping
    UnsentKind.NOTES -> R.plurals.account_unsent_notes
    UnsentKind.VAULT -> R.plurals.account_unsent_vault
    UnsentKind.TRANSFERS -> R.plurals.account_unsent_transfers
    UnsentKind.INPUTS -> R.plurals.account_unsent_inputs
    UnsentKind.DOWNLOADS -> R.plurals.account_unsent_downloads
}
