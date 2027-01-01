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
import com.gatecontrol.android.account.UnsentKind

/** „3 Nachrichten sind noch nicht gesendet. Beim Wechsel gehen sie verloren. Trotzdem wechseln?“ — before another sign-in takes the place of this one. */
@Composable
fun UnsentDialog(unsent: Unsent, onSwitch: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text(stringResource(if (unsent.waiting.all { it.first == UnsentKind.DOWNLOADS }) R.string.account_downloads_title else R.string.account_unsent_title), style = MaterialTheme.typography.headlineMedium) },
        text = {
            val waiting = unsent.waiting
            val messages = waiting.singleOrNull()?.takeIf { it.first == UnsentKind.MESSAGES }?.second
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (unsent.personUnknown) Text(stringResource(R.string.account_person_unknown)) else if (unsent.personUnclear) Text(stringResource(R.string.account_person_unclear))
                if (messages != null) {
                    Text(pluralStringResource(R.plurals.account_unsent_messages_only, messages, messages))
                } else {
                    Column { waiting.forEach { (kind, n) -> Text("• " + pluralStringResource(labelOf(kind), n, n)) } }
                    Text(stringResource(R.string.account_unsent_question))
                }
            }
        },
        confirmButton = { TextButton(onClick = onSwitch) { Text(stringResource(if (unsent.personUnknown || unsent.personUnclear) R.string.account_switch_anyway else R.string.account_unsent_switch)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(if (unsent.personUnknown) R.string.account_later else R.string.cancel)) } },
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
