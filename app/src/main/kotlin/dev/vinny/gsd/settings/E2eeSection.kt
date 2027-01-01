package dev.vinny.gsd.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.vinny.gsd.AppContainer
import dev.vinny.gsd.R
import dev.vinny.gsd.sync.E2eeState
import dev.vinny.gsd.theme.GsdShapes
import dev.vinny.gsd.theme.GsdType
import dev.vinny.gsd.theme.LocalGsdColors
import kotlinx.coroutines.launch

private enum class E2eeDialog {
    ENABLE,
    UNLOCK,
    RESUME_MIGRATION,
    CHANGE_PASSPHRASE,
    FORGOT_PASSPHRASE,
    ROTATE_DEK,
    RESET_VAULT,
    ACK_VAULT_CHANGED,
}

@Composable
internal fun E2eeSection(container: AppContainer) {
    val gsd = LocalGsdColors.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val controller = container.e2eeController
    val state by controller.state.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val progress by controller.progress.collectAsStateWithLifecycle()
    val error by controller.errorMessage.collectAsStateWithLifecycle()
    val generatedRecoveryKey by controller.generatedRecoveryKey.collectAsStateWithLifecycle()
    val exportedMcpJson by controller.exportedMcpJson.collectAsStateWithLifecycle()

    var activeDialog by remember { mutableStateOf<E2eeDialog?>(null) }

    LaunchedEffect(Unit) {
        if (state == null) {
            container.appScope.launch { controller.refresh(silentOnError = true) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clip(GsdShapes.card)
            .background(gsd.surface)
            .border(1.dp, if (state?.isSecurityAlarm == true) gsd.alert else gsd.hairline, GsdShapes.card)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            stringResource(R.string.e2ee_section_title),
            style = GsdType.cardTitle,
            color = gsd.ink,
        )

        when (val current = state) {
            null -> {
                Text(stringResource(R.string.e2ee_status_checking), style = GsdType.metadata, color = gsd.ink3)
            }
            is E2eeState.Plaintext -> {
                if (current.enrollEnabled) {
                    Text(
                        stringResource(
                            if (current.accountMode == "new_e2ee_default") {
                                R.string.e2ee_status_recommended
                            } else {
                                R.string.e2ee_status_off
                            },
                        ),
                        style = GsdType.metadata,
                        color = gsd.ink2,
                    )
                    ActionRow(R.string.e2ee_action_enable, enabled = !busy) { activeDialog = E2eeDialog.ENABLE }
                } else {
                    Text(stringResource(R.string.e2ee_status_unavailable), style = GsdType.metadata, color = gsd.ink3)
                }
            }
            is E2eeState.Active -> {
                Text(
                    stringResource(R.string.e2ee_status_active, current.vault.keyVersion),
                    style = GsdType.metadata,
                    color = gsd.ink2,
                )
                ActionRow(R.string.e2ee_action_change_passphrase, enabled = !busy) {
                    activeDialog = E2eeDialog.CHANGE_PASSPHRASE
                }
                if (controller.isDeviceOwnerRecoveryAvailable) {
                    ActionRow(R.string.e2ee_action_forgot_passphrase, enabled = !busy) {
                        activeDialog = E2eeDialog.FORGOT_PASSPHRASE
                    }
                }
                ActionRow(R.string.e2ee_action_regen_recovery, enabled = !busy) {
                    container.appScope.launch { controller.regenerateRecoveryKey() }
                }
                ActionRow(R.string.e2ee_action_export_mcp, enabled = !busy) {
                    container.appScope.launch { controller.exportMcpKeyJson() }
                }
                ActionRow(R.string.e2ee_action_rotate_dek, enabled = !busy) {
                    activeDialog = E2eeDialog.ROTATE_DEK
                }
                ActionRow(R.string.e2ee_action_reset_vault, tint = gsd.alert, enabled = !busy) {
                    activeDialog = E2eeDialog.RESET_VAULT
                }
            }
            is E2eeState.Locked -> {
                Text(stringResource(R.string.e2ee_status_locked), style = GsdType.metadata, color = gsd.ochreInk)
                ActionRow(R.string.e2ee_action_unlock, enabled = !busy) { activeDialog = E2eeDialog.UNLOCK }
                ActionRow(R.string.e2ee_action_reset_vault, tint = gsd.alert, enabled = !busy) {
                    activeDialog = E2eeDialog.RESET_VAULT
                }
            }
            is E2eeState.Migrating -> {
                Text(stringResource(R.string.e2ee_status_migrating), style = GsdType.metadata, color = gsd.ochreInk)
                ActionRow(R.string.e2ee_action_resume_migration, enabled = !busy) {
                    activeDialog = E2eeDialog.RESUME_MIGRATION
                }
                ActionRow(R.string.e2ee_action_abort_migration, tint = gsd.alert, enabled = !busy) {
                    container.appScope.launch { controller.abortMigration() }
                }
            }
            is E2eeState.Rotating -> {
                Text(stringResource(R.string.e2ee_status_rotating), style = GsdType.metadata, color = gsd.ochreInk)
                ActionRow(R.string.e2ee_action_abort_rotation, tint = gsd.alert, enabled = !busy) {
                    container.appScope.launch { controller.abortRotation() }
                }
            }
            is E2eeState.KeyVersionMismatch -> {
                Text(
                    stringResource(R.string.e2ee_status_key_rotated, current.vault.keyVersion),
                    style = GsdType.metadata,
                    color = gsd.ochreInk,
                )
                ActionRow(R.string.e2ee_action_unlock, enabled = !busy) { activeDialog = E2eeDialog.UNLOCK }
            }
            is E2eeState.VaultChanged -> {
                Text(stringResource(R.string.e2ee_alarm_vault_changed), style = GsdType.metadata, color = gsd.alert)
                ActionRow(R.string.e2ee_action_ack_vault_changed, enabled = !busy) {
                    activeDialog = E2eeDialog.ACK_VAULT_CHANGED
                }
            }
            is E2eeState.PinDowngrade -> {
                Text(stringResource(R.string.e2ee_alarm_downgrade), style = GsdType.metadata, color = gsd.alert)
            }
            is E2eeState.PinRollback -> {
                Text(stringResource(R.string.e2ee_alarm_rollback), style = GsdType.metadata, color = gsd.alert)
            }
            is E2eeState.UnsupportedKdf -> {
                Text(stringResource(R.string.e2ee_alarm_unsupported_kdf), style = GsdType.metadata, color = gsd.alert)
            }
        }

        progress?.let { p ->
            val fraction = if (p.total > 0) p.completed.toFloat() / p.total.toFloat() else 0f
            LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.e2ee_progress_count, p.completed, p.total),
                style = GsdType.metadata,
                color = gsd.ink3,
            )
        }

        error?.let { msg ->
            Text(msg, style = GsdType.metadata, color = gsd.alert)
        }
    }

    // Recovery Key presentation dialog (sensitive clipboard flag on API 33+)
    generatedRecoveryKey?.let { key ->
        AlertDialog(
            onDismissRequest = { controller.clearRecoveryKey() },
            title = { Text(stringResource(R.string.e2ee_recovery_title), style = GsdType.cardTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.e2ee_recovery_body), style = GsdType.body, color = gsd.ink2)
                    Text(
                        key,
                        style = GsdType.subhead.copy(fontFamily = FontFamily.Monospace),
                        color = gsd.ink,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(GsdShapes.small)
                            .background(gsd.sunken)
                            .padding(10.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    copySensitive(context, "GSD Recovery Key", key)
                    container.settingsMessages.send(resources.getString(R.string.e2ee_copied_recovery))
                }) { Text(stringResource(R.string.e2ee_copy)) }
            },
            dismissButton = {
                TextButton(onClick = { controller.clearRecoveryKey() }) {
                    Text(stringResource(R.string.e2ee_recovery_saved))
                }
            },
        )
    }

    exportedMcpJson?.let { json ->
        AlertDialog(
            onDismissRequest = { controller.clearExportedMcpJson() },
            title = { Text(stringResource(R.string.e2ee_mcp_title), style = GsdType.cardTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.e2ee_mcp_body), style = GsdType.body, color = gsd.ink2)
                    Text(
                        json,
                        style = GsdType.metadata.copy(fontFamily = FontFamily.Monospace),
                        color = gsd.ink,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(GsdShapes.small)
                            .background(gsd.sunken)
                            .padding(10.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    copySensitive(context, "GSD MCP Key JSON", json)
                    container.settingsMessages.send(resources.getString(R.string.e2ee_copied_mcp))
                    controller.clearExportedMcpJson()
                }) { Text(stringResource(R.string.e2ee_copy)) }
            },
            dismissButton = {
                TextButton(onClick = { controller.clearExportedMcpJson() }) {
                    Text(stringResource(R.string.dialog_done))
                }
            },
        )
    }

    when (activeDialog) {
        E2eeDialog.ENABLE -> PassphraseConfirmDialog(
            title = stringResource(R.string.e2ee_enable_title),
            body = stringResource(R.string.e2ee_enable_body),
            confirmLabel = stringResource(R.string.e2ee_action_enable),
            onDismiss = { activeDialog = null },
            onConfirm = { pass ->
                activeDialog = null
                container.appScope.launch { controller.enableAndMigrate(pass) }
            },
        )
        E2eeDialog.UNLOCK -> CredentialUnlockDialog(
            title = stringResource(R.string.e2ee_unlock_title),
            body = stringResource(R.string.e2ee_unlock_body),
            confirmLabel = stringResource(R.string.e2ee_action_unlock),
            onDismiss = { activeDialog = null },
            onConfirm = { pass, rec ->
                activeDialog = null
                container.appScope.launch { controller.unlock(passphrase = pass, recoveryKey = rec) }
            },
        )
        E2eeDialog.RESUME_MIGRATION -> CredentialUnlockDialog(
            title = stringResource(R.string.e2ee_action_resume_migration),
            body = stringResource(R.string.e2ee_resume_body),
            confirmLabel = stringResource(R.string.e2ee_action_resume_migration),
            allowEmpty = true,
            onDismiss = { activeDialog = null },
            onConfirm = { pass, rec ->
                activeDialog = null
                container.appScope.launch { controller.resumeMigration(passphrase = pass, recoveryKey = rec) }
            },
        )
        E2eeDialog.CHANGE_PASSPHRASE -> ChangePassphraseDialog(
            onDismiss = { activeDialog = null },
            onConfirm = { current, next ->
                activeDialog = null
                container.appScope.launch {
                    if (controller.changePassphrase(current, next)) {
                        container.settingsMessages.send(resources.getString(R.string.e2ee_passphrase_updated))
                    }
                }
            },
        )
        E2eeDialog.FORGOT_PASSPHRASE -> PassphraseConfirmDialog(
            title = stringResource(R.string.e2ee_forgot_title),
            body = stringResource(R.string.e2ee_forgot_body),
            confirmLabel = stringResource(R.string.e2ee_forgot_confirm),
            onDismiss = { activeDialog = null },
            onConfirm = { next ->
                activeDialog = null
                val promptTitle = resources.getString(R.string.e2ee_biometric_title)
                val promptSub = resources.getString(R.string.e2ee_biometric_subtitle)
                container.appScope.launch {
                    if (controller.resetPassphraseWithDeviceAuth(next, promptTitle, promptSub)) {
                        container.settingsMessages.send(resources.getString(R.string.e2ee_passphrase_updated))
                    }
                }
            },
        )
        E2eeDialog.ROTATE_DEK -> RotateDekDialog(
            onDismiss = { activeDialog = null },
            onConfirm = { next, revokeOthers ->
                activeDialog = null
                container.appScope.launch { controller.rotateDek(next, revokeOthers) }
            },
        )
        E2eeDialog.RESET_VAULT -> PassphraseConfirmDialog(
            title = stringResource(R.string.e2ee_reset_title),
            body = stringResource(R.string.e2ee_reset_body),
            confirmLabel = stringResource(R.string.e2ee_action_reset_vault),
            destructive = true,
            onDismiss = { activeDialog = null },
            onConfirm = { next ->
                activeDialog = null
                container.appScope.launch { controller.resetVault(next) }
            },
        )
        E2eeDialog.ACK_VAULT_CHANGED -> CredentialUnlockDialog(
            title = stringResource(R.string.e2ee_action_ack_vault_changed),
            body = stringResource(R.string.e2ee_ack_vault_changed_body),
            confirmLabel = stringResource(R.string.e2ee_action_unlock),
            onDismiss = { activeDialog = null },
            onConfirm = { pass, rec ->
                activeDialog = null
                container.appScope.launch { controller.acknowledgeVaultChanged(passphrase = pass, recoveryKey = rec) }
            },
        )
        null -> Unit
    }
}

@Composable
private fun PassphraseConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    destructive: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val gsd = LocalGsdColors.current
    var pass by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val valid = pass.length >= 12 && pass == confirm
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = GsdType.cardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(body, style = GsdType.body, color = gsd.ink2)
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text(stringResource(R.string.e2ee_passphrase_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it },
                    label = { Text(stringResource(R.string.e2ee_confirm_passphrase_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(pass) }, enabled = valid) {
                Text(confirmLabel, color = if (destructive && valid) gsd.alert else gsd.tint)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
        },
    )
}

@Composable
private fun ChangePassphraseDialog(
    onDismiss: () -> Unit,
    onConfirm: (current: String, next: String) -> Unit,
) {
    val gsd = LocalGsdColors.current
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val valid = current.isNotEmpty() && next.length >= 12 && next == confirm
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.e2ee_action_change_passphrase), style = GsdType.cardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = current,
                    onValueChange = { current = it },
                    label = { Text(stringResource(R.string.e2ee_current_passphrase_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = next,
                    onValueChange = { next = it },
                    label = { Text(stringResource(R.string.e2ee_new_passphrase_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it },
                    label = { Text(stringResource(R.string.e2ee_confirm_passphrase_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(current, next) }, enabled = valid) {
                Text(stringResource(R.string.editor_save), color = gsd.tint)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
        },
    )
}

@Composable
private fun RotateDekDialog(
    onDismiss: () -> Unit,
    onConfirm: (nextPassphrase: String, revokeOthers: Boolean) -> Unit,
) {
    val gsd = LocalGsdColors.current
    var next by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var revokeOthers by remember { mutableStateOf(true) }
    val valid = next.length >= 12 && next == confirm
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.e2ee_rotate_title), style = GsdType.cardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.e2ee_rotate_body), style = GsdType.body, color = gsd.ink2)
                OutlinedTextField(
                    value = next,
                    onValueChange = { next = it },
                    label = { Text(stringResource(R.string.e2ee_new_passphrase_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it },
                    label = { Text(stringResource(R.string.e2ee_confirm_passphrase_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = revokeOthers, onCheckedChange = { revokeOthers = it })
                    Text(stringResource(R.string.e2ee_rotate_revoke_others), style = GsdType.metadata, color = gsd.ink2)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(next, revokeOthers) }, enabled = valid) {
                Text(stringResource(R.string.e2ee_action_rotate_dek))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
        },
    )
}

@Composable
private fun CredentialUnlockDialog(
    title: String,
    body: String,
    confirmLabel: String,
    allowEmpty: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (passphrase: String?, recoveryKey: String?) -> Unit,
) {
    val gsd = LocalGsdColors.current
    var useRecovery by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    val valid = allowEmpty || if (useRecovery) input.isNotBlank() else input.isNotEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = GsdType.cardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(body, style = GsdType.body, color = gsd.ink2)
                TextButton(onClick = { useRecovery = !useRecovery; input = "" }) {
                    Text(
                        stringResource(
                            if (useRecovery) R.string.e2ee_use_passphrase else R.string.e2ee_use_recovery_key,
                        ),
                    )
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = {
                        Text(
                            stringResource(
                                if (useRecovery) R.string.e2ee_recovery_hint else R.string.e2ee_passphrase_hint,
                            ),
                        )
                    },
                    singleLine = !useRecovery,
                    visualTransformation = if (useRecovery) {
                        androidx.compose.ui.text.input.VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (useRecovery) {
                        onConfirm(null, input.trim().takeIf { it.isNotEmpty() })
                    } else {
                        onConfirm(input.takeIf { it.isNotEmpty() }, null)
                    }
                },
                enabled = valid,
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
        },
    )
}

private fun copySensitive(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    clipboard.setPrimaryClip(clip)
}
