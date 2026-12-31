package dev.vinny.gsd.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class VaultKdfParams(
    val iterations: Int,
)

@Serializable
data class VaultRecord(
    val id: String = "",
    val user: String = "",
    @SerialName("vault_uuid") val vaultUuid: String,
    val state: String,
    @SerialName("vault_version") val vaultVersion: Int,
    @SerialName("key_version") val keyVersion: Int,
    @SerialName("passphrase_version") val passphraseVersion: Int,
    @SerialName("recovery_version") val recoveryVersion: Int,
    val kdf: String,
    @SerialName("kdf_params") val kdfParams: VaultKdfParams,
    @SerialName("kdf_salt") val kdfSalt: String,
    @SerialName("recovery_salt") val recoverySalt: String,
    @SerialName("vault_auth_salt") val vaultAuthSalt: String,
    @SerialName("wrapped_dek_passphrase") val wrappedDekPassphrase: String,
    @SerialName("wrapped_dek_recovery") val wrappedDekRecovery: String,
    @SerialName("vault_auth_hash") val vaultAuthHash: String,
    @SerialName("pending_key_version") val pendingKeyVersion: Int? = null,
    @SerialName("pending_passphrase_version") val pendingPassphraseVersion: Int? = null,
    @SerialName("pending_recovery_version") val pendingRecoveryVersion: Int? = null,
    @SerialName("pending_kdf") val pendingKdf: String? = null,
    @SerialName("pending_kdf_params") val pendingKdfParams: VaultKdfParams? = null,
    @SerialName("pending_kdf_salt") val pendingKdfSalt: String? = null,
    @SerialName("pending_recovery_salt") val pendingRecoverySalt: String? = null,
    @SerialName("pending_vault_auth_salt") val pendingVaultAuthSalt: String? = null,
    @SerialName("pending_wrapped_dek_passphrase") val pendingWrappedDekPassphrase: String? = null,
    @SerialName("pending_wrapped_dek_recovery") val pendingWrappedDekRecovery: String? = null,
    @SerialName("pending_vault_auth_hash") val pendingVaultAuthHash: String? = null,
)

@Serializable
data class VaultStatusResponse(
    val hasVault: Boolean = false,
    val enrollEnabled: Boolean = false,
    val accountMode: String = "legacy_opt_in",
    val vault: VaultRecord? = null,
)

@Serializable
data class VaultMutationResponse(
    val vault: VaultRecord,
)

@Serializable
data class VaultCreateRequest(
    @SerialName("vault_uuid") val vaultUuid: String,
    val kdf: String,
    @SerialName("kdf_params") val kdfParams: VaultKdfParams,
    @SerialName("kdf_salt") val kdfSalt: String,
    @SerialName("recovery_salt") val recoverySalt: String,
    @SerialName("vault_auth_salt") val vaultAuthSalt: String,
    @SerialName("wrapped_dek_passphrase") val wrappedDekPassphrase: String,
    @SerialName("wrapped_dek_recovery") val wrappedDekRecovery: String,
    @SerialName("vault_auth_hash") val vaultAuthHash: String,
    @SerialName("device_id") val deviceId: String,
)

@Serializable
data class VaultPatchRequest(
    @SerialName("expected_vault_version") val expectedVaultVersion: Int,
    @SerialName("auth_proof") val authProof: String,
    @SerialName("next_auth_hash") val nextAuthHash: String,
    val kdf: String? = null,
    @SerialName("kdf_params") val kdfParams: VaultKdfParams? = null,
    @SerialName("kdf_salt") val kdfSalt: String? = null,
    @SerialName("wrapped_dek_passphrase") val wrappedDekPassphrase: String? = null,
    @SerialName("recovery_salt") val recoverySalt: String? = null,
    @SerialName("wrapped_dek_recovery") val wrappedDekRecovery: String? = null,
)

@Serializable
data class VaultResetPayload(
    @SerialName("vault_uuid") val vaultUuid: String,
    val kdf: String,
    @SerialName("kdf_params") val kdfParams: VaultKdfParams,
    @SerialName("kdf_salt") val kdfSalt: String,
    @SerialName("recovery_salt") val recoverySalt: String,
    @SerialName("vault_auth_salt") val vaultAuthSalt: String,
    @SerialName("wrapped_dek_passphrase") val wrappedDekPassphrase: String,
    @SerialName("wrapped_dek_recovery") val wrappedDekRecovery: String,
    @SerialName("vault_auth_hash") val vaultAuthHash: String,
)

@Serializable
data class VaultResetRequest(
    val confirm: String,
    val vault: VaultResetPayload,
)

data class MigrationSourcePage(
    val page: Int,
    val perPage: Int,
    val totalItems: Int,
    val totalPages: Int,
    val items: List<WireTask>,
)

@Serializable
data class MigrateBatchItem(
    @SerialName("task_id") val taskId: String,
    @SerialName("client_updated_at") val clientUpdatedAt: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("enc_version") val encVersion: Int,
    @SerialName("key_version") val keyVersion: Int,
    val ciphertext: String,
)

@Serializable
data class MigrateBatchRequest(
    @SerialName("device_id") val deviceId: String,
    val items: List<MigrateBatchItem>,
)

@Serializable
data class FinalizeMigrationResponse(
    val migratedCount: Int = 0,
    val vault: VaultRecord? = null,
)

@Serializable
data class RotationStartRequest(
    @SerialName("expected_vault_version") val expectedVaultVersion: Int,
    @SerialName("auth_proof") val authProof: String,
    @SerialName("next_auth_hash") val nextAuthHash: String,
    @SerialName("pending_key_version") val pendingKeyVersion: Int,
    @SerialName("pending_passphrase_version") val pendingPassphraseVersion: Int,
    @SerialName("pending_recovery_version") val pendingRecoveryVersion: Int,
    @SerialName("pending_kdf") val pendingKdf: String,
    @SerialName("pending_kdf_params") val pendingKdfParams: VaultKdfParams,
    @SerialName("pending_kdf_salt") val pendingKdfSalt: String,
    @SerialName("pending_recovery_salt") val pendingRecoverySalt: String,
    @SerialName("pending_vault_auth_salt") val pendingVaultAuthSalt: String,
    @SerialName("pending_wrapped_dek_passphrase") val pendingWrappedDekPassphrase: String,
    @SerialName("pending_wrapped_dek_recovery") val pendingWrappedDekRecovery: String,
    @SerialName("pending_vault_auth_hash") val pendingVaultAuthHash: String,
    @SerialName("device_id") val deviceId: String,
)

@Serializable
data class RotationStartResponse(
    val state: String,
    val remaining: Int = 0,
    val vault: VaultRecord,
)

@Serializable
data class RotationSourceResponse(
    val remaining: Int = 0,
    val items: List<EncryptedTaskRecord> = emptyList(),
)

@Serializable
data class RotationBatchItem(
    @SerialName("task_id") val taskId: String,
    @SerialName("expected_version") val expectedVersion: String,
    @SerialName("key_version") val keyVersion: Int,
    val ciphertext: String,
)

@Serializable
data class RotationBatchRequest(
    @SerialName("device_id") val deviceId: String,
    val items: List<RotationBatchItem>,
)

@Serializable
data class RotationFinalizeRequest(
    @SerialName("expected_vault_version") val expectedVaultVersion: Int,
    @SerialName("pending_auth_proof") val pendingAuthProof: String,
    @SerialName("next_new_auth_hash") val nextNewAuthHash: String,
)

@Serializable
data class RotationAbortRequest(
    @SerialName("expected_vault_version") val expectedVaultVersion: Int,
    @SerialName("auth_proof") val authProof: String,
    @SerialName("next_auth_hash") val nextAuthHash: String,
)

@Serializable
data class SessionRevokeOthersResponse(
    val token: String,
)

@Serializable
data class EncryptedTaskRecord(
    val id: String = "",
    val owner: String = "",
    @SerialName("task_id") val taskId: String,
    @SerialName("client_updated_at") val clientUpdatedAt: String = "",
    @SerialName("device_id") val deviceId: String = "",
    @SerialName("enc_version") val encVersion: Int = E2eeConstants.ENVELOPE_VERSION,
    @SerialName("key_version") val keyVersion: Int = 1,
    val ciphertext: String = "",
    val created: String = "",
    val updated: String = "",
)

@Serializable
data class EncryptedTaskWriteBody(
    val owner: String,
    @SerialName("task_id") val taskId: String,
    @SerialName("client_updated_at") val clientUpdatedAt: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("enc_version") val encVersion: Int = E2eeConstants.ENVELOPE_VERSION,
    @SerialName("key_version") val keyVersion: Int,
    val ciphertext: String,
)

data class EncryptedTaskListPage(
    val page: Int,
    val totalPages: Int,
    val totalItems: Int = items.size,
    val items: List<EncryptedTaskRecord>,
    val updatedStamps: List<String>,
)

@Serializable
data class StoredE2eeKey(
    val ownerId: String,
    val vaultUuid: String,
    val keyVersion: Int,
    val dekBase64Url: String,
) {
    fun dekBytes(): ByteArray = E2eeCrypto.decodeBase64Url(dekBase64Url)
}

@Serializable
data class E2eePin(
    val ownerId: String,
    val vaultUuid: String,
    val vaultVersion: Int,
    val keyVersion: Int,
)

data class E2eeProgress(
    val completed: Int,
    val total: Int,
)
