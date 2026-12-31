package dev.vinny.gsd.sync

import dev.vinny.gsd.store.SyncOp
import java.time.Clock
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class E2eeVaultOperationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Clears the stale encrypted pull cursor, requeues any failed writes, and enqueues every active
 * local task not already protected by a non-delete queue row so [SyncEngine.reconcileDeletions]
 * uploads local tasks to a newly reset vault instead of deleting them locally.
 */
suspend fun prepareLocalForNewVault(local: SyncLocalStore, nowMs: Long) {
    local.clearEncryptedCursor()
    local.requeueFailed()
    val protectedIds = local.pendingQueue()
        .filter { it.operation != SyncOp.DELETE }
        .map { it.taskId }
        .toSet()
    local.activeTasks()
        .filter { it.id !in protectedIds }
        .forEach { local.enqueueUpdate(it, nowMs) }
}

/**
 * Full client-side `GSD-E2EE-v1` vault lifecycle manager (pure JVM, zero Android imports):
 * enable + migrate, resume/abort migration, unlock, change passphrase, unlocked-device passphrase reset,
 * regenerate recovery key, export MCP key JSON, full DEK rotation (`key_version` N → N+1 via
 * `rotation_staging` + lossless abort), and atomic vault reset.
 */
class E2eeVaultManager(
    private val remote: E2eeRemote,
    private val keyStore: E2eeKeyStore,
    private val pinStore: E2eePinStore,
    private val deviceIdProvider: suspend () -> String,
    private val ownerIdProvider: suspend () -> String?,
    private val clock: Clock = Clock.systemUTC(),
    private val onNewSessionToken: (suspend (String) -> Unit)? = null,
    private val onPrepareLocalForNewVault: (suspend () -> Unit)? = null,
) {
    private val exportJson = Json { prettyPrint = true; encodeDefaults = true }

    @Serializable
    private data class McpKeyExport(
        val format: String,
        val ownerId: String,
        val vaultUuid: String,
        val keyVersion: Int,
        val dekBase64Url: String,
    )

    suspend fun refreshStatus(): E2eeState {
        val ownerId = requireOwner()
        val status = remote.fetchVaultStatus()
        val pin = pinStore.load(ownerId)
        val storedKey = keyStore.load(ownerId)
        val state = E2eeStateEvaluator.evaluate(ownerId, status, pin, storedKey)
        if (state is E2eeState.Active) {
            updatePinIfNewer(ownerId, state.vault)
        }
        return state
    }

    suspend fun enableAndMigrate(
        passphrase: String,
        recoveryKeyRaw: ByteArray? = null,
        onRecoveryKeyReady: ((String) -> Unit)? = null,
        onProgress: (suspend (E2eeProgress) -> Unit)? = null,
    ): Pair<VaultRecord, String> {
        requirePassphraseLength(passphrase)
        val ownerId = requireOwner()
        val deviceId = deviceIdProvider()

        val dek = E2eeCrypto.randomBytes(E2eeConstants.DEK_BYTES)
        val recRaw = recoveryKeyRaw ?: E2eeCrypto.randomBytes(E2eeConstants.RECOVERY_KEY_BYTES)
        val formattedRecovery = E2eeCrypto.formatRecoveryKey(recRaw)
        val vaultUuid = UUID.randomUUID().toString().lowercase()
        val kdfSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val recSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val authSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val kdfSaltB64 = E2eeCrypto.encodeBase64Url(kdfSalt)
        val recSaltB64 = E2eeCrypto.encodeBase64Url(recSalt)
        val authSaltB64 = E2eeCrypto.encodeBase64Url(authSalt)

        val passKek = E2eeCrypto.derivePassphraseKekAsync(
            passphrase = passphrase,
            salt = kdfSalt,
            iterations = E2eeConstants.PBKDF2_DEFAULT_ITERATIONS,
        )
        val recKek = E2eeCrypto.deriveRecoveryKek(recRaw, recSalt, ownerId, vaultUuid)
        val passAad = E2eeCrypto.buildPassphraseWrapAad(
            userId = ownerId,
            vaultUuid = vaultUuid,
            keyVersion = 1,
            passphraseVersion = 1,
            kdf = E2eeConstants.KDF_NAME,
            iterations = E2eeConstants.PBKDF2_DEFAULT_ITERATIONS,
            kdfSalt = kdfSaltB64,
        )
        val recAad = E2eeCrypto.buildRecoveryWrapAad(
            userId = ownerId,
            vaultUuid = vaultUuid,
            keyVersion = 1,
            recoveryVersion = 1,
            recoverySalt = recSaltB64,
        )
        val authProof = E2eeCrypto.deriveVaultAuthProof(
            dek = dek,
            vaultAuthSalt = authSalt,
            userId = ownerId,
            vaultUuid = vaultUuid,
            keyVersion = 1,
            vaultVersion = 1,
        )
        var vault = remote.createVault(
            VaultCreateRequest(
                vaultUuid = vaultUuid,
                kdf = E2eeConstants.KDF_NAME,
                kdfParams = VaultKdfParams(E2eeConstants.PBKDF2_DEFAULT_ITERATIONS),
                kdfSalt = kdfSaltB64,
                recoverySalt = recSaltB64,
                vaultAuthSalt = authSaltB64,
                wrappedDekPassphrase = E2eeCrypto.wrapDek(dek, passKek, passAad),
                wrappedDekRecovery = E2eeCrypto.wrapDek(dek, recKek, recAad),
                vaultAuthHash = authProof.hashHex,
                deviceId = deviceId,
            ),
        )
        // Surface the recovery key immediately once the vault exists on the server so an
        // interrupted migration cannot leave the account encrypted with an unseen recovery key.
        onRecoveryKeyReady?.invoke(formattedRecovery)
        persistUnlockedKey(ownerId, vault, dek)

        if (vault.state == "migrating") {
            vault = drainAndFinalizeMigration(ownerId, deviceId, vault, dek, onProgress)
            persistUnlockedKey(ownerId, vault, dek)
        }
        return vault to formattedRecovery
    }

    suspend fun resumeMigration(
        passphrase: String? = null,
        recoveryKey: String? = null,
        onProgress: (suspend (E2eeProgress) -> Unit)? = null,
    ): VaultRecord {
        val ownerId = requireOwner()
        val deviceId = deviceIdProvider()
        val status = remote.fetchVaultStatus()
        val vault = status.vault?.takeIf { it.state == "migrating" }
            ?: throw E2eeVaultOperationException("No migration in progress.")
        val existing = keyStore.load(ownerId)
        val dek = if (existing != null && E2eeStateEvaluator.verifyStoredKey(ownerId, vault, existing)) {
            existing.dekBytes()
        } else {
            unwrapDekWithCredential(ownerId, vault, passphrase, recoveryKey).also {
                persistUnlockedKey(ownerId, vault, it)
            }
        }
        val finalized = drainAndFinalizeMigration(ownerId, deviceId, vault, dek, onProgress)
        persistUnlockedKey(ownerId, finalized, dek)
        return finalized
    }

    suspend fun abortMigration() {
        requireOwner()
        remote.abortMigration()
        keyStore.clear()
        pinStore.clear()
    }

    suspend fun unlock(passphrase: String? = null, recoveryKey: String? = null): VaultRecord {
        val ownerId = requireOwner()
        val status = remote.fetchVaultStatus()
        val vault = status.vault ?: throw E2eeVaultOperationException("No encryption vault found for this account.")
        val pin = pinStore.load(ownerId)
        if (pin != null && pin.ownerId == ownerId) {
            if (pin.vaultUuid != vault.vaultUuid) {
                throw E2eeVaultOperationException("Vault was reset on another device. Confirm the reset first.")
            }
            if (vault.vaultVersion < pin.vaultVersion || vault.keyVersion < pin.keyVersion) {
                throw E2eeVaultOperationException("Server vault version rolled back.")
            }
        }
        val dek = unwrapDekWithCredential(ownerId, vault, passphrase, recoveryKey)
        persistUnlockedKey(ownerId, vault, dek)
        return vault
    }

    suspend fun changePassphrase(currentPassphrase: String, newPassphrase: String): VaultRecord {
        requirePassphraseLength(newPassphrase)
        val ownerId = requireOwner()
        val vault = requireActiveVault()
        val dek = unwrapDekWithCredential(ownerId, vault, currentPassphrase, null)
        return rewrapPassphrase(ownerId, vault, dek, newPassphrase)
    }

    /**
     * Unlocked-device passphrase recovery — callers MUST gate this behind [DeviceOwnerAuth.authorize]
     * returning [DeviceOwnerAuthResult.Authorized] first.
     */
    suspend fun resetPassphraseFromUnlockedDevice(newPassphrase: String): VaultRecord {
        requirePassphraseLength(newPassphrase)
        val ownerId = requireOwner()
        val vault = requireActiveVault()
        val dek = requireVerifiedLocalDek(ownerId, vault)
        return rewrapPassphrase(ownerId, vault, dek, newPassphrase)
    }

    suspend fun regenerateRecoveryKey(): Pair<VaultRecord, String> {
        val ownerId = requireOwner()
        val vault = requireActiveVault()
        val dek = requireVerifiedLocalDek(ownerId, vault)
        val authSalt = E2eeCrypto.decodeBase64Url(vault.vaultAuthSalt)
        val curProof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion)
        val nextProof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion + 1)
        val (recRaw, formatted) = E2eeCrypto.generateRecoveryKey()
        val newRecSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val newRecSaltB64 = E2eeCrypto.encodeBase64Url(newRecSalt)
        val recKek = E2eeCrypto.deriveRecoveryKek(recRaw, newRecSalt, ownerId, vault.vaultUuid)
        val recAad = E2eeCrypto.buildRecoveryWrapAad(
            ownerId, vault.vaultUuid, vault.keyVersion, vault.recoveryVersion + 1, newRecSaltB64,
        )
        val updated = remote.patchVault(
            VaultPatchRequest(
                expectedVaultVersion = vault.vaultVersion,
                authProof = curProof.proofBase64Url,
                nextAuthHash = nextProof.hashHex,
                recoverySalt = newRecSaltB64,
                wrappedDekRecovery = E2eeCrypto.wrapDek(dek, recKek, recAad),
            ),
        )
        persistUnlockedKey(ownerId, updated, dek)
        return updated to formatted
    }

    suspend fun exportMcpKeyJson(): String {
        val ownerId = requireOwner()
        val vault = requireActiveVault()
        val stored = keyStore.load(ownerId)?.takeIf { E2eeStateEvaluator.verifyStoredKey(ownerId, vault, it) }
            ?: throw E2eeVaultOperationException("Unlock your encryption vault first.")
        return exportJson.encodeToString(
            McpKeyExport.serializer(),
            McpKeyExport(
                format = "gsd-e2ee-mcp-key-v1",
                ownerId = ownerId,
                vaultUuid = vault.vaultUuid,
                keyVersion = vault.keyVersion,
                dekBase64Url = stored.dekBase64Url,
            ),
        )
    }

    suspend fun rotateDek(
        newPassphrase: String,
        revokeOtherSessions: Boolean = false,
        onRecoveryKeyReady: ((String) -> Unit)? = null,
        onProgress: (suspend (E2eeProgress) -> Unit)? = null,
    ): Pair<VaultRecord, String> {
        requirePassphraseLength(newPassphrase)
        val ownerId = requireOwner()
        val deviceId = deviceIdProvider()
        val vault = requireActiveVault()
        val oldDek = requireVerifiedLocalDek(ownerId, vault)

        val newDek = E2eeCrypto.randomBytes(E2eeConstants.DEK_BYTES)
        val (newRecRaw, formattedRecovery) = E2eeCrypto.generateRecoveryKey()
        val pendingKeyVer = vault.keyVersion + 1
        val pendingPassVer = vault.passphraseVersion + 1
        val pendingRecVer = vault.recoveryVersion + 1

        val newKdfSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val newRecSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val newAuthSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val newKdfSaltB64 = E2eeCrypto.encodeBase64Url(newKdfSalt)
        val newRecSaltB64 = E2eeCrypto.encodeBase64Url(newRecSalt)
        val newAuthSaltB64 = E2eeCrypto.encodeBase64Url(newAuthSalt)

        val oldAuthSalt = E2eeCrypto.decodeBase64Url(vault.vaultAuthSalt)
        val oldCurProof = E2eeCrypto.deriveVaultAuthProof(oldDek, oldAuthSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion)
        val oldNextProof = E2eeCrypto.deriveVaultAuthProof(oldDek, oldAuthSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion + 1)
        val pendingProof = E2eeCrypto.deriveVaultAuthProof(newDek, newAuthSalt, ownerId, vault.vaultUuid, pendingKeyVer, vault.vaultVersion + 1)
        val postFinalizeProof = E2eeCrypto.deriveVaultAuthProof(newDek, newAuthSalt, ownerId, vault.vaultUuid, pendingKeyVer, vault.vaultVersion + 2)

        val passKek = E2eeCrypto.derivePassphraseKekAsync(newPassphrase, newKdfSalt, E2eeConstants.PBKDF2_DEFAULT_ITERATIONS)
        val recKek = E2eeCrypto.deriveRecoveryKek(newRecRaw, newRecSalt, ownerId, vault.vaultUuid)
        val passAad = E2eeCrypto.buildPassphraseWrapAad(
            ownerId, vault.vaultUuid, pendingKeyVer, pendingPassVer,
            E2eeConstants.KDF_NAME, E2eeConstants.PBKDF2_DEFAULT_ITERATIONS, newKdfSaltB64,
        )
        val recAad = E2eeCrypto.buildRecoveryWrapAad(
            ownerId, vault.vaultUuid, pendingKeyVer, pendingRecVer, newRecSaltB64,
        )

        val started = remote.startRotation(
            RotationStartRequest(
                expectedVaultVersion = vault.vaultVersion,
                authProof = oldCurProof.proofBase64Url,
                nextAuthHash = oldNextProof.hashHex,
                pendingKeyVersion = pendingKeyVer,
                pendingPassphraseVersion = pendingPassVer,
                pendingRecoveryVersion = pendingRecVer,
                pendingKdf = E2eeConstants.KDF_NAME,
                pendingKdfParams = VaultKdfParams(E2eeConstants.PBKDF2_DEFAULT_ITERATIONS),
                pendingKdfSalt = newKdfSaltB64,
                pendingRecoverySalt = newRecSaltB64,
                pendingVaultAuthSalt = newAuthSaltB64,
                pendingWrappedDekPassphrase = E2eeCrypto.wrapDek(newDek, passKek, passAad),
                pendingWrappedDekRecovery = E2eeCrypto.wrapDek(newDek, recKek, recAad),
                pendingVaultAuthHash = pendingProof.hashHex,
                deviceId = deviceId,
            ),
        )
        var finalVault = started.vault

        if (started.state == "rotating") {
            val total = started.remaining
            var completed = 0
            while (true) {
                val page = remote.fetchRotationSource(perPage = 50)
                if (page.items.isEmpty()) break
                val batch = page.items.map { row ->
                    val metaOld = TaskAadMeta(ownerId, row.taskId, row.clientUpdatedAt, row.encVersion, row.keyVersion)
                    val plainJson = E2eeCrypto.decryptTaskPayload(oldDek, metaOld, row.ciphertext)
                    val metaNew = TaskAadMeta(ownerId, row.taskId, row.clientUpdatedAt, E2eeConstants.ENVELOPE_VERSION, pendingKeyVer)
                    val newCt = E2eeCrypto.encryptTaskPayload(newDek, metaNew, plainJson)
                    RotationBatchItem(
                        taskId = row.taskId,
                        expectedVersion = row.clientUpdatedAt,
                        keyVersion = pendingKeyVer,
                        ciphertext = newCt,
                    )
                }
                remote.uploadRotationBatch(RotationBatchRequest(deviceId = deviceId, items = batch))
                completed += batch.size
                onProgress?.invoke(E2eeProgress(completed, maxOf(total, completed)))
            }
            finalVault = remote.finalizeRotation(
                RotationFinalizeRequest(
                    expectedVaultVersion = started.vault.vaultVersion,
                    pendingAuthProof = pendingProof.proofBase64Url,
                    nextNewAuthHash = postFinalizeProof.hashHex,
                ),
            )
        }

        onRecoveryKeyReady?.invoke(formattedRecovery)
        persistUnlockedKey(ownerId, finalVault, newDek)
        if (revokeOtherSessions) {
            val refreshed = remote.revokeOtherSessions()
            onNewSessionToken?.invoke(refreshed.token)
        }
        return finalVault to formattedRecovery
    }

    suspend fun abortRotation(): VaultRecord {
        val ownerId = requireOwner()
        val status = remote.fetchVaultStatus()
        val vault = status.vault?.takeIf { it.state == "rotating" }
            ?: throw E2eeVaultOperationException("No key rotation in progress.")
        val dek = requireVerifiedLocalDek(ownerId, vault)
        val authSalt = E2eeCrypto.decodeBase64Url(vault.vaultAuthSalt)
        val curProof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion)
        val nextProof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion + 1)
        val aborted = remote.abortRotation(
            RotationAbortRequest(
                expectedVaultVersion = vault.vaultVersion,
                authProof = curProof.proofBase64Url,
                nextAuthHash = nextProof.hashHex,
            ),
        )
        persistUnlockedKey(ownerId, aborted, dek)
        return aborted
    }

    suspend fun resetVault(
        newPassphrase: String,
        onRecoveryKeyReady: ((String) -> Unit)? = null,
    ): Pair<VaultRecord, String> {
        requirePassphraseLength(newPassphrase)
        val ownerId = requireOwner()

        val dek = E2eeCrypto.randomBytes(E2eeConstants.DEK_BYTES)
        val (recRaw, formattedRecovery) = E2eeCrypto.generateRecoveryKey()
        val vaultUuid = UUID.randomUUID().toString().lowercase()
        val kdfSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val recSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val authSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val kdfSaltB64 = E2eeCrypto.encodeBase64Url(kdfSalt)
        val recSaltB64 = E2eeCrypto.encodeBase64Url(recSalt)
        val authSaltB64 = E2eeCrypto.encodeBase64Url(authSalt)

        val passKek = E2eeCrypto.derivePassphraseKekAsync(newPassphrase, kdfSalt, E2eeConstants.PBKDF2_DEFAULT_ITERATIONS)
        val recKek = E2eeCrypto.deriveRecoveryKek(recRaw, recSalt, ownerId, vaultUuid)
        val passAad = E2eeCrypto.buildPassphraseWrapAad(
            ownerId, vaultUuid, 1, 1, E2eeConstants.KDF_NAME, E2eeConstants.PBKDF2_DEFAULT_ITERATIONS, kdfSaltB64,
        )
        val recAad = E2eeCrypto.buildRecoveryWrapAad(ownerId, vaultUuid, 1, 1, recSaltB64)
        val authProof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vaultUuid, 1, 1)

        val freshVault = remote.resetVault(
            VaultResetRequest(
                confirm = "RESET_VAULT",
                vault = VaultResetPayload(
                    vaultUuid = vaultUuid,
                    kdf = E2eeConstants.KDF_NAME,
                    kdfParams = VaultKdfParams(E2eeConstants.PBKDF2_DEFAULT_ITERATIONS),
                    kdfSalt = kdfSaltB64,
                    recoverySalt = recSaltB64,
                    vaultAuthSalt = authSaltB64,
                    wrappedDekPassphrase = E2eeCrypto.wrapDek(dek, passKek, passAad),
                    wrappedDekRecovery = E2eeCrypto.wrapDek(dek, recKek, recAad),
                    vaultAuthHash = authProof.hashHex,
                ),
            ),
        )
        onRecoveryKeyReady?.invoke(formattedRecovery)
        // Prepare local tasks/cursor BEFORE activating the new vault key so no concurrent sync
        // can run reconcileDeletions() against the emptied server collection while tasks are unqueued.
        onPrepareLocalForNewVault?.invoke()
        persistUnlockedKey(ownerId, freshVault, dek)
        return freshVault to formattedRecovery
    }

    suspend fun acknowledgeVaultChanged(passphrase: String? = null, recoveryKey: String? = null): VaultRecord {
        val ownerId = requireOwner()
        val status = remote.fetchVaultStatus()
        val vault = status.vault ?: throw E2eeVaultOperationException("No encryption vault found on server.")
        val dek = unwrapDekWithCredential(ownerId, vault, passphrase, recoveryKey)
        onPrepareLocalForNewVault?.invoke()
        persistUnlockedKey(ownerId, vault, dek)
        return vault
    }

    /** Sign-out clears the unlocked DEK while keeping the TOFU pin. */
    suspend fun signOutCleanup() {
        keyStore.clear()
    }

    /** Erase All Data clears BOTH the unlocked DEK and the TOFU pin. */
    suspend fun eraseLocalCleanup() {
        keyStore.clear()
        pinStore.clear()
    }

    private suspend fun requireOwner(): String =
        ownerIdProvider() ?: throw E2eeVaultOperationException("Sign in to manage end-to-end encryption.")

    private fun requirePassphraseLength(passphrase: String) {
        if (passphrase.length < 12) {
            throw E2eeVaultOperationException("Encryption passphrase must be at least 12 characters.")
        }
    }

    private suspend fun requireActiveVault(): VaultRecord {
        val status = remote.fetchVaultStatus()
        return status.vault?.takeIf { it.state == "active" }
            ?: throw E2eeVaultOperationException("Your encryption vault must be active and unlocked.")
    }

    private suspend fun requireVerifiedLocalDek(ownerId: String, vault: VaultRecord): ByteArray {
        val stored = keyStore.load(ownerId)?.takeIf { E2eeStateEvaluator.verifyStoredKey(ownerId, vault, it) }
            ?: throw E2eeVaultOperationException("Unlock your encryption vault first.")
        return stored.dekBytes()
    }

    private suspend fun persistUnlockedKey(ownerId: String, vault: VaultRecord, dek: ByteArray) {
        keyStore.save(
            StoredE2eeKey(
                ownerId = ownerId,
                vaultUuid = vault.vaultUuid,
                keyVersion = vault.keyVersion,
                dekBase64Url = E2eeCrypto.encodeBase64Url(dek),
            ),
        )
        pinStore.save(
            E2eePin(
                ownerId = ownerId,
                vaultUuid = vault.vaultUuid,
                vaultVersion = vault.vaultVersion,
                keyVersion = vault.keyVersion,
            ),
        )
    }

    private suspend fun updatePinIfNewer(ownerId: String, vault: VaultRecord) {
        val existing = pinStore.load(ownerId)
        if (existing == null || existing.vaultVersion != vault.vaultVersion || existing.keyVersion != vault.keyVersion) {
            pinStore.save(
                E2eePin(
                    ownerId = ownerId,
                    vaultUuid = vault.vaultUuid,
                    vaultVersion = vault.vaultVersion,
                    keyVersion = vault.keyVersion,
                ),
            )
        }
    }

    private suspend fun unwrapDekWithCredential(
        ownerId: String,
        vault: VaultRecord,
        passphrase: String?,
        recoveryKey: String?,
    ): ByteArray {
        E2eeCrypto.validateKdfParams(vault.kdf, vault.kdfParams.iterations)
        val dek = when {
            !passphrase.isNullOrEmpty() -> {
                val salt = E2eeCrypto.decodeBase64Url(vault.kdfSalt)
                val kek = E2eeCrypto.derivePassphraseKekAsync(passphrase, salt, vault.kdfParams.iterations)
                val aad = E2eeCrypto.buildPassphraseWrapAad(
                    ownerId, vault.vaultUuid, vault.keyVersion, vault.passphraseVersion,
                    vault.kdf, vault.kdfParams.iterations, vault.kdfSalt,
                )
                E2eeCrypto.unwrapDek(vault.wrappedDekPassphrase, kek, aad)
            }
            !recoveryKey.isNullOrEmpty() -> {
                val rawRec = E2eeCrypto.parseRecoveryKey(recoveryKey)
                val recSalt = E2eeCrypto.decodeBase64Url(vault.recoverySalt)
                val kek = E2eeCrypto.deriveRecoveryKek(rawRec, recSalt, ownerId, vault.vaultUuid)
                val aad = E2eeCrypto.buildRecoveryWrapAad(
                    ownerId, vault.vaultUuid, vault.keyVersion, vault.recoveryVersion, vault.recoverySalt,
                )
                E2eeCrypto.unwrapDek(vault.wrappedDekRecovery, kek, aad)
            }
            else -> throw E2eeDecryptFailedException("Enter your encryption passphrase or Recovery Key.")
        }
        val authSalt = E2eeCrypto.decodeBase64Url(vault.vaultAuthSalt)
        val proof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion)
        if (!E2eeCrypto.constantTimeEqual(proof.hashHex.toByteArray(Charsets.UTF_8), vault.vaultAuthHash.toByteArray(Charsets.UTF_8))) {
            throw E2eeKeyMismatchException()
        }
        return dek
    }

    private suspend fun rewrapPassphrase(
        ownerId: String,
        vault: VaultRecord,
        dek: ByteArray,
        newPassphrase: String,
    ): VaultRecord {
        val authSalt = E2eeCrypto.decodeBase64Url(vault.vaultAuthSalt)
        val curProof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion)
        val nextProof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, ownerId, vault.vaultUuid, vault.keyVersion, vault.vaultVersion + 1)
        val newSalt = E2eeCrypto.randomBytes(E2eeConstants.SALT_BYTES)
        val newSaltB64 = E2eeCrypto.encodeBase64Url(newSalt)
        val newKek = E2eeCrypto.derivePassphraseKekAsync(newPassphrase, newSalt, E2eeConstants.PBKDF2_DEFAULT_ITERATIONS)
        val aad = E2eeCrypto.buildPassphraseWrapAad(
            ownerId, vault.vaultUuid, vault.keyVersion, vault.passphraseVersion + 1,
            E2eeConstants.KDF_NAME, E2eeConstants.PBKDF2_DEFAULT_ITERATIONS, newSaltB64,
        )
        val updated = remote.patchVault(
            VaultPatchRequest(
                expectedVaultVersion = vault.vaultVersion,
                authProof = curProof.proofBase64Url,
                nextAuthHash = nextProof.hashHex,
                kdf = E2eeConstants.KDF_NAME,
                kdfParams = VaultKdfParams(E2eeConstants.PBKDF2_DEFAULT_ITERATIONS),
                kdfSalt = newSaltB64,
                wrappedDekPassphrase = E2eeCrypto.wrapDek(dek, newKek, aad),
            ),
        )
        persistUnlockedKey(ownerId, updated, dek)
        return updated
    }

    private suspend fun drainAndFinalizeMigration(
        ownerId: String,
        deviceId: String,
        vault: VaultRecord,
        dek: ByteArray,
        onProgress: (suspend (E2eeProgress) -> Unit)?,
    ): VaultRecord {
        var page = 1
        var total = 0
        var completed = 0
        while (true) {
            val src = remote.fetchMigrationSource(page = page, perPage = 50)
            total = src.totalItems
            if (src.items.isNotEmpty()) {
                val batch = src.items.map { rec ->
                    val normalized = rec.copy(
                        owner = rec.owner.ifEmpty { ownerId },
                        clientUpdatedAt = rec.clientUpdatedAt.ifEmpty {
                            rec.updated.ifEmpty { PbDates.formatWire(clock.instant()) }
                        },
                        deviceId = rec.deviceId.ifEmpty { deviceId },
                    )
                    val enc = E2eeWireMapper.encrypt(normalized, dek, vault.keyVersion)
                    MigrateBatchItem(
                        taskId = enc.taskId,
                        clientUpdatedAt = enc.clientUpdatedAt,
                        deviceId = enc.deviceId,
                        encVersion = enc.encVersion,
                        keyVersion = enc.keyVersion,
                        ciphertext = enc.ciphertext,
                    )
                }
                remote.uploadMigrationBatch(MigrateBatchRequest(deviceId = deviceId, items = batch))
                completed += batch.size
                onProgress?.invoke(E2eeProgress(completed, maxOf(total, completed)))
            }
            if (page >= src.totalPages || src.items.isEmpty()) break
            page++
        }
        val fin = remote.finalizeMigration()
        if (fin.vault != null) return fin.vault
        return remote.fetchVaultStatus().vault
            ?: throw E2eeVaultOperationException("Migration finalized but vault could not be reloaded.")
    }
}
