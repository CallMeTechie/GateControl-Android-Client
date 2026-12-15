package com.gatecontrol.android.ui.drive

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.gatecontrol.android.R

/**
 * The question before a delete in a vault (Drive 1.37, `vaultPurge`): there is no trash — [name] goes at once and for
 * good, with its versions (a folder with everything in it); [local]: a file or folder kept only on this phone (no copy
 * on the server). "Endgültig löschen" in red; nothing offers an undo afterwards.
 */
@Composable
internal fun VaultPurgeDialog(name: String, isDir: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit, local: Boolean = false) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.drive_vault_purge_title, name)) },
        text = {
            Text(
                stringResource(
                    when {
                        local -> R.string.drive_vault_purge_text_local
                        isDir -> R.string.drive_vault_purge_text_folder
                        else -> R.string.drive_vault_purge_text_file
                    },
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("vault-purge-go")) {
                Text(stringResource(R.string.drive_vault_purge_go), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.drive_cancel)) } },
    )
}
