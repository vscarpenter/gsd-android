package dev.vinny.gsd.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class StubDeviceOwnerAuth(
    var available: Boolean = true,
    var result: DeviceOwnerAuthResult = DeviceOwnerAuthResult.Authorized,
) : DeviceOwnerAuth {
    var calls = 0
    override fun isAvailable(): Boolean = available
    override suspend fun authorize(title: String, subtitle: String): DeviceOwnerAuthResult {
        calls++
        return result
    }
}

private class MinimalE2eeRemote : E2eeRemote {
    var status = VaultStatusResponse(hasVault = false, enrollEnabled = true, accountMode = "legacy_opt_in", vault = null)
    var patchCalls = 0
    var createVaultState = "active"
    var failMigrationUpload = false

    override suspend fun fetchVaultStatus(): VaultStatusResponse = status
    override suspend fun createVault(req: VaultCreateRequest): VaultRecord {
        val v = VaultRecord(
            id = "v1", user = "u1", vaultUuid = req.vaultUuid, state = createVaultState,
            vaultVersion = 1, keyVersion = 1, passphraseVersion = 1, recoveryVersion = 1,
            kdf = req.kdf, kdfParams = req.kdfParams, kdfSalt = req.kdfSalt,
            recoverySalt = req.recoverySalt, vaultAuthSalt = req.vaultAuthSalt,
            wrappedDekPassphrase = req.wrappedDekPassphrase,
            wrappedDekRecovery = req.wrappedDekRecovery,
            vaultAuthHash = req.vaultAuthHash,
        )
        status = status.copy(hasVault = true, vault = v)
        return v
    }
    override suspend fun patchVault(req: VaultPatchRequest): VaultRecord {
        patchCalls++
        val cur = checkNotNull(status.vault)
        val next = cur.copy(
            vaultVersion = cur.vaultVersion + 1,
            passphraseVersion = if (req.wrappedDekPassphrase != null) cur.passphraseVersion + 1 else cur.passphraseVersion,
            kdfSalt = req.kdfSalt ?: cur.kdfSalt,
            wrappedDekPassphrase = req.wrappedDekPassphrase ?: cur.wrappedDekPassphrase,
            vaultAuthHash = req.nextAuthHash,
        )
        status = status.copy(vault = next)
        return next
    }
    override suspend fun resetVault(req: VaultResetRequest): VaultRecord {
        val v = VaultRecord(
            id = "v_reset", user = "u1", vaultUuid = req.vault.vaultUuid, state = "active",
            vaultVersion = 1, keyVersion = 1, passphraseVersion = 1, recoveryVersion = 1,
            kdf = req.vault.kdf, kdfParams = req.vault.kdfParams, kdfSalt = req.vault.kdfSalt,
            recoverySalt = req.vault.recoverySalt, vaultAuthSalt = req.vault.vaultAuthSalt,
            wrappedDekPassphrase = req.vault.wrappedDekPassphrase,
            wrappedDekRecovery = req.vault.wrappedDekRecovery,
            vaultAuthHash = req.vault.vaultAuthHash,
        )
        status = status.copy(hasVault = true, vault = v)
        return v
    }
    override suspend fun fetchMigrationSource(page: Int, perPage: Int): MigrationSourcePage {
        return MigrationSourcePage(
            page = 1,
            perPage = perPage,
            totalItems = 1,
            totalPages = 1,
            items = listOf(
                WireTask(
                    id = "pb_1",
                    taskId = "t1",
                    owner = "u1",
                    title = "Existing task",
                    clientUpdatedAt = "2026-12-31 12:00:00.000Z",
                    deviceId = "dev-1",
                ),
            ),
        )
    }
    override suspend fun uploadMigrationBatch(req: MigrateBatchRequest) {
        if (failMigrationUpload) throw java.io.IOException("transient network failure")
    }
    override suspend fun finalizeMigration(): FinalizeMigrationResponse = error("unused")
    override suspend fun abortMigration() = error("unused")
    override suspend fun startRotation(req: RotationStartRequest): RotationStartResponse = error("unused")
    override suspend fun fetchRotationSource(perPage: Int): RotationSourceResponse = error("unused")
    override suspend fun uploadRotationBatch(req: RotationBatchRequest) = error("unused")
    override suspend fun finalizeRotation(req: RotationFinalizeRequest): VaultRecord = error("unused")
    override suspend fun abortRotation(req: RotationAbortRequest): VaultRecord = error("unused")
    override suspend fun revokeOtherSessions(): SessionRevokeOthersResponse = error("unused")
    override suspend fun listEncryptedTasks(page: Int, updatedCursor: String): EncryptedTaskListPage = error("unused")
    override suspend fun createEncryptedTask(body: EncryptedTaskWriteBody): EncryptedTaskRecord = error("unused")
    override suspend fun updateEncryptedTaskGuarded(recordId: String, expectedVersion: String, body: EncryptedTaskWriteBody) = error("unused")
    override suspend fun deleteEncryptedTaskGuarded(recordId: String, expectedVersion: String) = error("unused")
    override suspend fun eraseAllEncryptedTasks() = error("unused")
}

class E2eeControllerTest {
    @Test
    fun unlockedDevicePassphraseResetRespectsDeviceOwnerAuthGate() = runTest {
        val remote = MinimalE2eeRemote()
        val keyStore = InMemoryE2eeKeyStore()
        val pinStore = InMemoryE2eePinStore()
        val auth = StubDeviceOwnerAuth()
        val stateFlow = MutableStateFlow<E2eeState?>(null)
        var unlockedSyncs = 0

        val manager = E2eeVaultManager(remote, keyStore, pinStore, { "dev-1" }, { "u1" })
        val controller = E2eeController(manager, auth, stateFlow) { unlockedSyncs++ }

        assertTrue(controller.enableAndMigrate("initial-passphrase-1234"))
        assertIs<E2eeState.Active>(controller.state.value)
        assertNotNull(controller.generatedRecoveryKey.value)
        assertEquals(1, unlockedSyncs)

        // Cancelled biometric prompt MUST NOT patch vault
        auth.result = DeviceOwnerAuthResult.Cancelled
        assertFalse(controller.resetPassphraseWithDeviceAuth("new-passphrase-5678", "Verify", "Confirm"))
        assertEquals(0, remote.patchCalls)
        assertNull(controller.errorMessage.value)

        // Unavailable device screen lock MUST fail closed with user message
        auth.result = DeviceOwnerAuthResult.Unavailable("No screen lock")
        assertFalse(controller.resetPassphraseWithDeviceAuth("new-passphrase-5678", "Verify", "Confirm"))
        assertEquals(0, remote.patchCalls)
        assertEquals("No screen lock", controller.errorMessage.value)

        // Authorized biometric/PIN prompt succeeds and bumps passphraseVersion
        auth.result = DeviceOwnerAuthResult.Authorized
        assertTrue(controller.resetPassphraseWithDeviceAuth("new-passphrase-5678", "Verify", "Confirm"))
        assertEquals(1, remote.patchCalls)
        val active = assertIs<E2eeState.Active>(controller.state.value)
        assertEquals(2, active.vault.passphraseVersion)
    }

    @Test
    fun interruptedEnrollmentStillSurfacesRecoveryKeyAndTransitionsToMigrating() = runTest {
        val remote = MinimalE2eeRemote().apply {
            createVaultState = "migrating"
            failMigrationUpload = true
        }
        val keyStore = InMemoryE2eeKeyStore()
        val pinStore = InMemoryE2eePinStore()
        val auth = StubDeviceOwnerAuth()
        val stateFlow = MutableStateFlow<E2eeState?>(null)

        val manager = E2eeVaultManager(remote, keyStore, pinStore, { "dev-1" }, { "u1" })
        val controller = E2eeController(manager, auth, stateFlow) {}

        assertFalse(controller.enableAndMigrate("initial-passphrase-1234"))
        assertNotNull(controller.errorMessage.value)
        val recovery = controller.generatedRecoveryKey.value
        assertNotNull(recovery, "Recovery Key must be preserved even if migration upload fails after vault creation")
        assertTrue(recovery.startsWith("GSD1-"))
        assertIs<E2eeState.Migrating>(controller.state.value)
    }

    @Test
    fun resetVaultPreparesLocalTasksBeforeActivatingNewVaultKey() = runTest {
        val remote = MinimalE2eeRemote()
        val keyStore = InMemoryE2eeKeyStore()
        val pinStore = InMemoryE2eePinStore()
        val auth = StubDeviceOwnerAuth()
        val stateFlow = MutableStateFlow<E2eeState?>(null)
        var oldVaultUuid: String? = null
        var keyUuidWhenPrepRan: String? = null
        var prepCalls = 0
        var unlockedSyncs = 0

        val manager = E2eeVaultManager(
            remote = remote,
            keyStore = keyStore,
            pinStore = pinStore,
            deviceIdProvider = { "dev-1" },
            ownerIdProvider = { "u1" },
            onPrepareLocalForNewVault = {
                prepCalls++
                keyUuidWhenPrepRan = keyStore.load("u1")?.vaultUuid
            },
        )
        val controller = E2eeController(manager, auth, stateFlow) { unlockedSyncs++ }

        assertTrue(controller.enableAndMigrate("initial-passphrase-1234"))
        oldVaultUuid = checkNotNull(keyStore.load("u1")).vaultUuid
        controller.clearRecoveryKey()

        assertTrue(controller.resetVault("brand-new-reset-passphrase"))
        assertEquals(1, prepCalls)
        assertEquals(oldVaultUuid, keyUuidWhenPrepRan, "Local prep must run before new vault key is persisted")
        val newVaultUuid = checkNotNull(keyStore.load("u1")).vaultUuid
        assertTrue(newVaultUuid != oldVaultUuid)
        assertNotNull(controller.generatedRecoveryKey.value)
        assertEquals(2, unlockedSyncs)
    }
}
