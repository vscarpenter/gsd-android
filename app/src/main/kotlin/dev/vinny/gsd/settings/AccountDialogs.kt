package dev.vinny.gsd.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.vinny.gsd.R
import dev.vinny.gsd.theme.GsdType
import dev.vinny.gsd.theme.LocalGsdColors

/**
 * Asks before a sign-out that leaves changes unsynced (spec §8.17.3). Edits and deletes differ on purpose: the
 * next sign-in uploads the edits and drops the deletes queued before it, so a deleted task comes back when the
 * account still lists it (§8.21).
 */
@Composable
internal fun SignOutDialog(unsynced: Int, onSyncNow: () -> Unit, onSignOut: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(unsyncedTitle(unsynced), style = GsdType.cardTitle) },
        text = { Text(stringResource(R.string.sign_out_unsynced_body), style = GsdType.body) },
        // Cancel joins the stack: as the dismiss button it sat beside the first of the other two
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onSyncNow) { Text(stringResource(R.string.account_sync_now)) }
                TextButton(onClick = onSignOut) {
                    Text(stringResource(R.string.sign_out_anyway), color = LocalGsdColors.current.alert)
                }
                CancelButton(onDismiss)
            }
        },
    )
}

/** Always asks, because it ends sessions the user can't see from here (spec §8.17.3). */
@Composable
internal fun SignOutEverywhereDialog(unsynced: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sign_out_everywhere_title), style = GsdType.cardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.sign_out_everywhere_body), style = GsdType.body)
                if (unsynced > 0) {
                    val body = stringResource(R.string.sign_out_unsynced_body)
                    Text("${unsyncedTitle(unsynced)}. $body", style = GsdType.body)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.sign_out_everywhere_confirm), color = LocalGsdColors.current.alert)
            }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

/** A different account signed in while this device holds tasks (spec §8.21). */
@Composable
internal fun AccountSwitchDialog(
    unsynced: Int,
    onKeep: () -> Unit,
    onStartFresh: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.switch_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.switch_body))
                if (unsynced > 0) Text(pluralStringResource(R.plurals.switch_unsynced, unsynced, unsynced))
            }
        },
        confirmButton = {
            Column {
                TextButton(onClick = onKeep) { Text(stringResource(R.string.switch_keep)) }
                TextButton(onClick = onStartFresh) { Text(stringResource(R.string.switch_fresh)) }
            }
        },
        dismissButton = { CancelButton(onCancel) },
    )
}

@Composable
private fun unsyncedTitle(count: Int): String = pluralStringResource(R.plurals.sign_out_unsynced, count, count)

@Composable
private fun CancelButton(onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(stringResource(R.string.dialog_cancel)) }
}
