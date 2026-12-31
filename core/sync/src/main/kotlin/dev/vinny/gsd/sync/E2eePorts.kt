package dev.vinny.gsd.sync

/** Local storage port for the unlocked DEK (AndroidKeyStore-wrapped DataStore in `:app`, in-memory in JVM tests). */
interface E2eeKeyStore {
    suspend fun load(ownerId: String): StoredE2eeKey?
    suspend fun save(key: StoredE2eeKey)
    suspend fun clear()
}

/** Local storage port for the monotonic TOFU vault pin (survives sign-out; cleared on Erase All Data). */
interface E2eePinStore {
    suspend fun load(ownerId: String): E2eePin?
    suspend fun save(pin: E2eePin)
    suspend fun clear()
}

/** Platform device-owner verification port (biometric / device credential) for unlocked-device passphrase recovery. */
sealed interface DeviceOwnerAuthResult {
    data object Authorized : DeviceOwnerAuthResult
    data object Cancelled : DeviceOwnerAuthResult
    data class Unavailable(val reason: String) : DeviceOwnerAuthResult
}

interface DeviceOwnerAuth {
    fun isAvailable(): Boolean
    suspend fun authorize(title: String, subtitle: String): DeviceOwnerAuthResult
}

/**
 * The 10 canonical client E2EE states (plan §4).
 */
sealed interface E2eeState {
    val pausesSync: Boolean
    val isSecurityAlarm: Boolean get() = false

    data class Plaintext(
        val enrollEnabled: Boolean,
        val accountMode: String,
    ) : E2eeState {
        override val pausesSync: Boolean = false
    }

    data class Active(val vault: VaultRecord) : E2eeState {
        override val pausesSync: Boolean = false
    }

    data class Locked(val vault: VaultRecord) : E2eeState {
        override val pausesSync: Boolean = true
    }

    data class Migrating(val vault: VaultRecord) : E2eeState {
        override val pausesSync: Boolean = true
    }

    data class Rotating(val vault: VaultRecord) : E2eeState {
        override val pausesSync: Boolean = true
    }

    data class KeyVersionMismatch(val vault: VaultRecord, val localKeyVersion: Int) : E2eeState {
        override val pausesSync: Boolean = true
    }

    data class VaultChanged(val vault: VaultRecord, val expectedVaultUuid: String) : E2eeState {
        override val pausesSync: Boolean = true
        override val isSecurityAlarm: Boolean = true
    }

    data class PinDowngrade(val expectedVaultUuid: String) : E2eeState {
        override val pausesSync: Boolean = true
        override val isSecurityAlarm: Boolean = true
    }

    data class PinRollback(val vault: VaultRecord, val pin: E2eePin) : E2eeState {
        override val pausesSync: Boolean = true
        override val isSecurityAlarm: Boolean = true
    }

    data class UnsupportedKdf(val vault: VaultRecord, val reason: String) : E2eeState {
        override val pausesSync: Boolean = true
        override val isSecurityAlarm: Boolean = true
    }
}

object E2eeStateEvaluator {
    fun evaluate(
        ownerId: String,
        status: VaultStatusResponse,
        pin: E2eePin?,
        storedKey: StoredE2eeKey?,
    ): E2eeState {
        val vault = status.vault
        if (!status.hasVault || vault == null) {
            if (pin != null && pin.ownerId == ownerId) {
                return E2eeState.PinDowngrade(expectedVaultUuid = pin.vaultUuid)
            }
            return E2eeState.Plaintext(
                enrollEnabled = status.enrollEnabled,
                accountMode = status.accountMode,
            )
        }

        if (pin != null && pin.ownerId == ownerId) {
            if (pin.vaultUuid != vault.vaultUuid) {
                return E2eeState.VaultChanged(vault = vault, expectedVaultUuid = pin.vaultUuid)
            }
            if (vault.vaultVersion < pin.vaultVersion || vault.keyVersion < pin.keyVersion) {
                return E2eeState.PinRollback(vault = vault, pin = pin)
            }
        }

        try {
            E2eeCrypto.validateKdfParams(vault.kdf, vault.kdfParams.iterations)
        } catch (err: E2eeUnsupportedKdfException) {
            return E2eeState.UnsupportedKdf(vault = vault, reason = err.message ?: "Unsupported KDF")
        }

        if (vault.state == "migrating") {
            return E2eeState.Migrating(vault = vault)
        }
        if (vault.state == "rotating") {
            return E2eeState.Rotating(vault = vault)
        }
        if (vault.state != "active") {
            return E2eeState.Locked(vault = vault)
        }

        if (storedKey == null || storedKey.ownerId != ownerId || storedKey.vaultUuid != vault.vaultUuid) {
            return E2eeState.Locked(vault = vault)
        }
        if (storedKey.keyVersion != vault.keyVersion) {
            return E2eeState.KeyVersionMismatch(vault = vault, localKeyVersion = storedKey.keyVersion)
        }
        if (!verifyStoredKey(ownerId, vault, storedKey)) {
            return E2eeState.Locked(vault = vault)
        }
        return E2eeState.Active(vault = vault)
    }

    fun verifyStoredKey(ownerId: String, vault: VaultRecord, storedKey: StoredE2eeKey): Boolean {
        if (storedKey.ownerId != ownerId || storedKey.vaultUuid != vault.vaultUuid || storedKey.keyVersion != vault.keyVersion) {
            return false
        }
        return try {
            val dek = storedKey.dekBytes()
            val authSalt = E2eeCrypto.decodeBase64Url(vault.vaultAuthSalt)
            val proof = E2eeCrypto.deriveVaultAuthProof(
                dek = dek,
                vaultAuthSalt = authSalt,
                userId = ownerId,
                vaultUuid = vault.vaultUuid,
                keyVersion = vault.keyVersion,
                vaultVersion = vault.vaultVersion,
            )
            E2eeCrypto.constantTimeEqual(
                proof.hashHex.toByteArray(Charsets.UTF_8),
                vault.vaultAuthHash.toByteArray(Charsets.UTF_8),
            )
        } catch (_: Exception) {
            false
        }
    }
}

/** Remote E2EE vault & encrypted-task surface (implemented by [PocketBaseApi], faked in tests). */
interface E2eeRemote {
    suspend fun fetchVaultStatus(): VaultStatusResponse
    suspend fun createVault(req: VaultCreateRequest): VaultRecord
    suspend fun patchVault(req: VaultPatchRequest): VaultRecord
    suspend fun resetVault(req: VaultResetRequest): VaultRecord

    suspend fun fetchMigrationSource(page: Int, perPage: Int = 50): MigrationSourcePage
    suspend fun uploadMigrationBatch(req: MigrateBatchRequest)
    suspend fun finalizeMigration(): FinalizeMigrationResponse
    suspend fun abortMigration()

    suspend fun startRotation(req: RotationStartRequest): RotationStartResponse
    suspend fun fetchRotationSource(perPage: Int = 50): RotationSourceResponse
    suspend fun uploadRotationBatch(req: RotationBatchRequest)
    suspend fun finalizeRotation(req: RotationFinalizeRequest): VaultRecord
    suspend fun abortRotation(req: RotationAbortRequest): VaultRecord
    suspend fun revokeOtherSessions(): SessionRevokeOthersResponse

    suspend fun listEncryptedTasks(page: Int, updatedCursor: String): EncryptedTaskListPage
    suspend fun createEncryptedTask(body: EncryptedTaskWriteBody): EncryptedTaskRecord
    suspend fun updateEncryptedTaskGuarded(recordId: String, expectedVersion: String, body: EncryptedTaskWriteBody)
    suspend fun deleteEncryptedTaskGuarded(recordId: String, expectedVersion: String)
    suspend fun eraseAllEncryptedTasks()
}

/** In-memory stores for pure-JVM unit tests. */
class InMemoryE2eeKeyStore : E2eeKeyStore {
    private var stored: StoredE2eeKey? = null
    override suspend fun load(ownerId: String): StoredE2eeKey? = stored?.takeIf { it.ownerId == ownerId }
    override suspend fun save(key: StoredE2eeKey) { stored = key }
    override suspend fun clear() { stored = null }
}

class InMemoryE2eePinStore : E2eePinStore {
    private var stored: E2eePin? = null
    override suspend fun load(ownerId: String): E2eePin? = stored?.takeIf { it.ownerId == ownerId }
    override suspend fun save(pin: E2eePin) { stored = pin }
    override suspend fun clear() { stored = null }
}

/** Bundles the E2EE dependencies optional-injected into [SyncEngine] and [RemoteEraser]. */
class SyncE2eeContext(
    val remote: E2eeRemote,
    val keyStore: E2eeKeyStore,
    val pinStore: E2eePinStore,
    val onStateEvaluated: (suspend (E2eeState) -> Unit)? = null,
)
