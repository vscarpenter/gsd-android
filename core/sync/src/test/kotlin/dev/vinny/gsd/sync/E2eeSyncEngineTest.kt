package dev.vinny.gsd.sync

import dev.vinny.gsd.model.Quadrant
import dev.vinny.gsd.model.Task
import dev.vinny.gsd.model.TaskJson
import dev.vinny.gsd.store.SyncOp
import dev.vinny.gsd.store.SyncQueueEntity
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeE2eeLocal : FakeLocal() {
    var savedEncryptedCursor: String? = null
    override suspend fun encryptedCursor(): String? = savedEncryptedCursor
    override suspend fun saveEncryptedCursor(cursor: String) { savedEncryptedCursor = cursor }
    override suspend fun clearEncryptedCursor() { savedEncryptedCursor = null }
    override suspend fun clearCursor() {
        super.clearCursor()
        savedEncryptedCursor = null
    }
}

private class FakeE2eeServer : E2eeRemote {
    var status = VaultStatusResponse(hasVault = false, enrollEnabled = true, accountMode = "legacy_opt_in", vault = null)
    val encrypted = linkedMapOf<String, EncryptedTaskRecord>() // recordId -> record
    val plaintext = linkedMapOf<String, WireTask>() // taskId -> wire
    val rotationStaging = linkedMapOf<String, RotationBatchItem>() // taskId -> staged item
    var nextId = 1
    var erasedAtomicCount = 0
    var injectUnauthorized401 = false
    var injectVaultConflict409 = false
    var revokedOtherSessionsCount = 0

    override suspend fun fetchVaultStatus(): VaultStatusResponse {
        if (injectUnauthorized401) throw PocketBaseApi.Unauthorized(401)
        return status
    }

    override suspend fun createVault(req: VaultCreateRequest): VaultRecord {
        val state = if (plaintext.isEmpty()) "active" else "migrating"
        val vault = VaultRecord(
            id = "v_1",
            user = "u1",
            vaultUuid = req.vaultUuid,
            state = state,
            vaultVersion = 1,
            keyVersion = 1,
            passphraseVersion = 1,
            recoveryVersion = 1,
            kdf = req.kdf,
            kdfParams = req.kdfParams,
            kdfSalt = req.kdfSalt,
            recoverySalt = req.recoverySalt,
            vaultAuthSalt = req.vaultAuthSalt,
            wrappedDekPassphrase = req.wrappedDekPassphrase,
            wrappedDekRecovery = req.wrappedDekRecovery,
            vaultAuthHash = req.vaultAuthHash,
        )
        status = status.copy(hasVault = true, vault = vault)
        return vault
    }

    override suspend fun patchVault(req: VaultPatchRequest): VaultRecord {
        val cur = checkNotNull(status.vault)
        assertEquals(cur.vaultVersion, req.expectedVaultVersion)
        assertEquals(cur.vaultAuthHash, E2eeCrypto.sha256Hex(req.authProof.toByteArray(Charsets.UTF_8)))
        val updated = cur.copy(
            vaultVersion = cur.vaultVersion + 1,
            passphraseVersion = if (req.wrappedDekPassphrase != null) cur.passphraseVersion + 1 else cur.passphraseVersion,
            recoveryVersion = if (req.wrappedDekRecovery != null) cur.recoveryVersion + 1 else cur.recoveryVersion,
            kdf = req.kdf ?: cur.kdf,
            kdfParams = req.kdfParams ?: cur.kdfParams,
            kdfSalt = req.kdfSalt ?: cur.kdfSalt,
            wrappedDekPassphrase = req.wrappedDekPassphrase ?: cur.wrappedDekPassphrase,
            recoverySalt = req.recoverySalt ?: cur.recoverySalt,
            wrappedDekRecovery = req.wrappedDekRecovery ?: cur.wrappedDekRecovery,
            vaultAuthHash = req.nextAuthHash,
        )
        status = status.copy(vault = updated)
        return updated
    }

    override suspend fun resetVault(req: VaultResetRequest): VaultRecord {
        assertEquals("RESET_VAULT", req.confirm)
        encrypted.clear()
        rotationStaging.clear()
        val fresh = VaultRecord(
            id = "v_reset",
            user = "u1",
            vaultUuid = req.vault.vaultUuid,
            state = "active",
            vaultVersion = 1,
            keyVersion = 1,
            passphraseVersion = 1,
            recoveryVersion = 1,
            kdf = req.vault.kdf,
            kdfParams = req.vault.kdfParams,
            kdfSalt = req.vault.kdfSalt,
            recoverySalt = req.vault.recoverySalt,
            vaultAuthSalt = req.vault.vaultAuthSalt,
            wrappedDekPassphrase = req.vault.wrappedDekPassphrase,
            wrappedDekRecovery = req.vault.wrappedDekRecovery,
            vaultAuthHash = req.vault.vaultAuthHash,
        )
        status = status.copy(hasVault = true, vault = fresh)
        return fresh
    }

    override suspend fun fetchMigrationSource(page: Int, perPage: Int): MigrationSourcePage {
        val list = plaintext.values.toList()
        return MigrationSourcePage(page = 1, perPage = perPage, totalItems = list.size, totalPages = 1, items = list)
    }

    override suspend fun uploadMigrationBatch(req: MigrateBatchRequest) {
        for (item in req.items) {
            val id = "enc_${nextId++}"
            encrypted[id] = EncryptedTaskRecord(
                id = id,
                owner = "u1",
                taskId = item.taskId,
                clientUpdatedAt = item.clientUpdatedAt,
                deviceId = item.deviceId,
                encVersion = item.encVersion,
                keyVersion = item.keyVersion,
                ciphertext = item.ciphertext,
                created = "2026-12-31 10:00:00.000Z",
                updated = "2026-12-31 10:00:00.000Z",
            )
        }
    }

    override suspend fun finalizeMigration(): FinalizeMigrationResponse {
        val count = plaintext.size
        plaintext.clear()
        val updated = checkNotNull(status.vault).copy(state = "active")
        status = status.copy(vault = updated)
        return FinalizeMigrationResponse(migratedCount = count, vault = updated)
    }

    override suspend fun abortMigration() {
        encrypted.clear()
        status = status.copy(hasVault = false, vault = null)
    }

    override suspend fun startRotation(req: RotationStartRequest): RotationStartResponse {
        val cur = checkNotNull(status.vault)
        assertEquals(cur.vaultVersion, req.expectedVaultVersion)
        assertEquals(cur.vaultAuthHash, E2eeCrypto.sha256Hex(req.authProof.toByteArray(Charsets.UTF_8)))
        rotationStaging.clear()
        if (encrypted.isEmpty()) {
            val swapped = cur.copy(
                state = "active",
                vaultVersion = cur.vaultVersion + 1,
                keyVersion = req.pendingKeyVersion,
                passphraseVersion = req.pendingPassphraseVersion,
                recoveryVersion = req.pendingRecoveryVersion,
                kdf = req.pendingKdf,
                kdfParams = req.pendingKdfParams,
                kdfSalt = req.pendingKdfSalt,
                recoverySalt = req.pendingRecoverySalt,
                vaultAuthSalt = req.pendingVaultAuthSalt,
                wrappedDekPassphrase = req.pendingWrappedDekPassphrase,
                wrappedDekRecovery = req.pendingWrappedDekRecovery,
                vaultAuthHash = req.pendingVaultAuthHash,
            )
            status = status.copy(vault = swapped)
            return RotationStartResponse(state = "active", remaining = 0, vault = swapped)
        }
        val rotating = cur.copy(
            state = "rotating",
            vaultVersion = cur.vaultVersion + 1,
            vaultAuthHash = req.nextAuthHash,
            pendingKeyVersion = req.pendingKeyVersion,
            pendingPassphraseVersion = req.pendingPassphraseVersion,
            pendingRecoveryVersion = req.pendingRecoveryVersion,
            pendingKdf = req.pendingKdf,
            pendingKdfParams = req.pendingKdfParams,
            pendingKdfSalt = req.pendingKdfSalt,
            pendingRecoverySalt = req.pendingRecoverySalt,
            pendingVaultAuthSalt = req.pendingVaultAuthSalt,
            pendingWrappedDekPassphrase = req.pendingWrappedDekPassphrase,
            pendingWrappedDekRecovery = req.pendingWrappedDekRecovery,
            pendingVaultAuthHash = req.pendingVaultAuthHash,
        )
        status = status.copy(vault = rotating)
        return RotationStartResponse(state = "rotating", remaining = encrypted.size, vault = rotating)
    }

    override suspend fun fetchRotationSource(perPage: Int): RotationSourceResponse {
        val remaining = encrypted.values.filter { it.taskId !in rotationStaging }
        return RotationSourceResponse(remaining = remaining.size, items = remaining.take(perPage))
    }

    override suspend fun uploadRotationBatch(req: RotationBatchRequest) {
        for (item in req.items) {
            rotationStaging[item.taskId] = item
        }
    }

    override suspend fun finalizeRotation(req: RotationFinalizeRequest): VaultRecord {
        val cur = checkNotNull(status.vault)
        assertEquals("rotating", cur.state)
        assertEquals(cur.vaultVersion, req.expectedVaultVersion)
        assertEquals(cur.pendingVaultAuthHash, E2eeCrypto.sha256Hex(req.pendingAuthProof.toByteArray(Charsets.UTF_8)))
        assertEquals(encrypted.size, rotationStaging.size)
        for ((recId, existing) in encrypted.toMap()) {
            val staged = checkNotNull(rotationStaging[existing.taskId])
            encrypted[recId] = existing.copy(keyVersion = staged.keyVersion, ciphertext = staged.ciphertext)
        }
        rotationStaging.clear()
        val swapped = cur.copy(
            state = "active",
            vaultVersion = cur.vaultVersion + 1,
            keyVersion = checkNotNull(cur.pendingKeyVersion),
            passphraseVersion = checkNotNull(cur.pendingPassphraseVersion),
            recoveryVersion = checkNotNull(cur.pendingRecoveryVersion),
            kdf = checkNotNull(cur.pendingKdf),
            kdfParams = checkNotNull(cur.pendingKdfParams),
            kdfSalt = checkNotNull(cur.pendingKdfSalt),
            recoverySalt = checkNotNull(cur.pendingRecoverySalt),
            vaultAuthSalt = checkNotNull(cur.pendingVaultAuthSalt),
            wrappedDekPassphrase = checkNotNull(cur.pendingWrappedDekPassphrase),
            wrappedDekRecovery = checkNotNull(cur.pendingWrappedDekRecovery),
            vaultAuthHash = req.nextNewAuthHash,
            pendingKeyVersion = null,
            pendingPassphraseVersion = null,
            pendingRecoveryVersion = null,
            pendingKdf = null,
            pendingKdfParams = null,
            pendingKdfSalt = null,
            pendingRecoverySalt = null,
            pendingVaultAuthSalt = null,
            pendingWrappedDekPassphrase = null,
            pendingWrappedDekRecovery = null,
            pendingVaultAuthHash = null,
        )
        status = status.copy(vault = swapped)
        return swapped
    }

    override suspend fun abortRotation(req: RotationAbortRequest): VaultRecord {
        val cur = checkNotNull(status.vault)
        assertEquals("rotating", cur.state)
        assertEquals(cur.vaultVersion, req.expectedVaultVersion)
        assertEquals(cur.vaultAuthHash, E2eeCrypto.sha256Hex(req.authProof.toByteArray(Charsets.UTF_8)))
        rotationStaging.clear()
        val restored = cur.copy(
            state = "active",
            vaultVersion = cur.vaultVersion + 1,
            vaultAuthHash = req.nextAuthHash,
            pendingKeyVersion = null,
            pendingPassphraseVersion = null,
            pendingRecoveryVersion = null,
            pendingKdf = null,
            pendingKdfParams = null,
            pendingKdfSalt = null,
            pendingRecoverySalt = null,
            pendingVaultAuthSalt = null,
            pendingWrappedDekPassphrase = null,
            pendingWrappedDekRecovery = null,
            pendingVaultAuthHash = null,
        )
        status = status.copy(vault = restored)
        return restored
    }

    override suspend fun revokeOtherSessions(): SessionRevokeOthersResponse {
        revokedOtherSessionsCount++
        return SessionRevokeOthersResponse(token = "fresh-jwt-token")
    }

    override suspend fun listEncryptedTasks(page: Int, updatedCursor: String): EncryptedTaskListPage {
        val items = encrypted.values.filter { it.updated >= updatedCursor || updatedCursor.startsWith("1970") }
        return EncryptedTaskListPage(
            page = 1,
            totalPages = 1,
            totalItems = items.size,
            items = items,
            updatedStamps = items.map { it.updated },
        )
    }

    override suspend fun createEncryptedTask(body: EncryptedTaskWriteBody): EncryptedTaskRecord {
        if (injectVaultConflict409) throw PocketBaseApi.VaultConflict("vault_migrating")
        val id = "enc_${nextId++}"
        val rec = EncryptedTaskRecord(
            id = id,
            owner = body.owner,
            taskId = body.taskId,
            clientUpdatedAt = body.clientUpdatedAt,
            deviceId = body.deviceId,
            encVersion = body.encVersion,
            keyVersion = body.keyVersion,
            ciphertext = body.ciphertext,
            created = "2026-12-31 12:00:00.000Z",
            updated = "2026-12-31 12:00:00.000Z",
        )
        encrypted[id] = rec
        return rec
    }

    override suspend fun updateEncryptedTaskGuarded(recordId: String, expectedVersion: String, body: EncryptedTaskWriteBody) {
        if (injectVaultConflict409) throw PocketBaseApi.VaultConflict("vault_rotating")
        val existing = checkNotNull(encrypted[recordId])
        if (existing.clientUpdatedAt != expectedVersion) throw PocketBaseApi.VersionConflict()
        assertTrue(body.clientUpdatedAt != expectedVersion, "Guarded update must bump equal client_updated_at")
        encrypted[recordId] = existing.copy(
            clientUpdatedAt = body.clientUpdatedAt,
            deviceId = body.deviceId,
            encVersion = body.encVersion,
            keyVersion = body.keyVersion,
            ciphertext = body.ciphertext,
            updated = "2026-12-31 12:05:00.000Z",
        )
    }

    override suspend fun deleteEncryptedTaskGuarded(recordId: String, expectedVersion: String) {
        val existing = checkNotNull(encrypted[recordId])
        if (existing.clientUpdatedAt != expectedVersion) throw PocketBaseApi.VersionConflict()
        encrypted.remove(recordId)
    }

    override suspend fun eraseAllEncryptedTasks() {
        encrypted.clear()
        erasedAtomicCount++
    }
}

class E2eeSyncEngineTest {
    private val now = Instant.parse("2026-12-31T12:00:00.000Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun sampleTask(id: String = "task_e2ee_01", title: String = "Top secret task", updated: Instant = now): Task =
        Task(
            id = id,
            title = title,
            description = "Confidential note",
            urgent = true,
            important = true,
            completed = false,
            completedAt = null,
            createdAt = now.minusSeconds(60),
            updatedAt = updated,
            dueDate = null,
            tags = listOf("security"),
        )

    private fun makeVault(
        dek: ByteArray,
        state: String = "active",
        vaultUuid: String = "11111111-2222-4333-8444-555555555555",
        vaultVersion: Int = 1,
        keyVersion: Int = 1,
        kdf: String = "pbkdf2-sha256",
        iterations: Int = 600_000,
    ): VaultRecord {
        val authSalt = E2eeCrypto.randomBytes(32)
        val proof = E2eeCrypto.deriveVaultAuthProof(dek, authSalt, "u1", vaultUuid, keyVersion, vaultVersion)
        return VaultRecord(
            id = "v_test",
            user = "u1",
            vaultUuid = vaultUuid,
            state = state,
            vaultVersion = vaultVersion,
            keyVersion = keyVersion,
            passphraseVersion = 1,
            recoveryVersion = 1,
            kdf = kdf,
            kdfParams = VaultKdfParams(iterations),
            kdfSalt = E2eeCrypto.encodeBase64Url(E2eeCrypto.randomBytes(32)),
            recoverySalt = E2eeCrypto.encodeBase64Url(E2eeCrypto.randomBytes(32)),
            vaultAuthSalt = E2eeCrypto.encodeBase64Url(authSalt),
            wrappedDekPassphrase = "dummy",
            wrappedDekRecovery = "dummy",
            vaultAuthHash = proof.hashHex,
        )
    }

    @Test
    fun stateEvaluatorCoversAllTenStates() {
        val dek = E2eeCrypto.randomBytes(32)
        val vault = makeVault(dek)
        val key = StoredE2eeKey("u1", vault.vaultUuid, 1, E2eeCrypto.encodeBase64Url(dek))
        val pin = E2eePin("u1", vault.vaultUuid, 1, 1)

        // 1. Plaintext
        assertIs<E2eeState.Plaintext>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(false, true, "legacy_opt_in", null), null, null),
        )
        // 2. Active
        assertIs<E2eeState.Active>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", vault), pin, key),
        )
        // 3. Locked (no key)
        assertIs<E2eeState.Locked>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", vault), pin, null),
        )
        // 4. Migrating
        assertIs<E2eeState.Migrating>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", vault.copy(state = "migrating")), pin, key),
        )
        // 5. Rotating
        assertIs<E2eeState.Rotating>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", vault.copy(state = "rotating")), pin, key),
        )
        // 6. KeyVersionMismatch
        val kv2Vault = makeVault(dek, keyVersion = 2, vaultVersion = 2)
        assertIs<E2eeState.KeyVersionMismatch>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", kv2Vault), pin, key),
        )
        // 7. VaultChanged
        val newUuidVault = makeVault(dek, vaultUuid = "99999999-2222-4333-8444-555555555555")
        assertIs<E2eeState.VaultChanged>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", newUuidVault), pin, key),
        )
        // 8. PinDowngrade
        assertIs<E2eeState.PinDowngrade>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(false, true, "legacy_opt_in", null), pin, null),
        )
        // 9. PinRollback
        val higherPin = pin.copy(vaultVersion = 3)
        assertIs<E2eeState.PinRollback>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", vault), higherPin, key),
        )
        // 10. UnsupportedKdf
        val badKdfVault = makeVault(dek, kdf = "scrypt", iterations = 100)
        assertIs<E2eeState.UnsupportedKdf>(
            E2eeStateEvaluator.evaluate("u1", VaultStatusResponse(true, true, "legacy_opt_in", badKdfVault), pin, key),
        )
    }

    @Test
    fun lockedVaultPausesSyncCleanIsFalseAndNeverTouchesData() = runTest {
        val local = FakeE2eeLocal()
        val remote = FakeRemote()
        val server = FakeE2eeServer()
        val dek = E2eeCrypto.randomBytes(32)
        server.status = VaultStatusResponse(true, true, "legacy_opt_in", makeVault(dek))

        val task = sampleTask()
        local.tasks[task.id] = task
        local.enqueueUpdate(task, now.toEpochMilli())

        val engine = SyncEngine(
            remote = remote,
            local = local,
            clock = clock,
            throttleMs = 0,
            e2ee = SyncE2eeContext(server, InMemoryE2eeKeyStore(), InMemoryE2eePinStore()),
        ) { "u1" }

        val result = engine.runSync(triggeredByUser = true)
        assertEquals("paused", result.status)
        assertIs<E2eeState.Locked>(result.e2eeState)
        assertFalse(result.clean, "Paused sync must NOT be clean so auto-archive sweep never runs")
        assertEquals(0, result.pushed)
        assertEquals(0, result.pulled)
        assertEquals(1, local.pendingQueue().size, "Queued edit must stay intact while locked")
        assertEquals(0, local.history.size, "Paused sync must not log failure history")
    }

    @Test
    fun activeE2eePullPushCasBumpAndFailClosedDecrypt() = runTest {
        val local = FakeE2eeLocal()
        val remote = FakeRemote()
        val server = FakeE2eeServer()
        val keyStore = InMemoryE2eeKeyStore()
        val pinStore = InMemoryE2eePinStore()
        val dek = E2eeCrypto.randomBytes(32)
        val vault = makeVault(dek)
        server.status = VaultStatusResponse(true, true, "legacy_opt_in", vault)
        keyStore.save(StoredE2eeKey("u1", vault.vaultUuid, 1, E2eeCrypto.encodeBase64Url(dek)))

        // Pre-populate a remote encrypted task with equal timestamp to trigger +1ms CAS bump on local edit
        val t1 = sampleTask("task_cas_01", "Original Title", updated = now)
        val initialWire = WireMapper.push(t1, "other-device", "u1", 15)
        val initialEnc = E2eeWireMapper.encrypt(initialWire, dek, 1)
        server.createEncryptedTask(initialEnc)

        val engine = SyncEngine(
            remote = remote,
            local = local,
            clock = clock,
            throttleMs = 0,
            e2ee = SyncE2eeContext(server, keyStore, pinStore),
        ) { "u1" }

        // 1. Pull encrypted task
        val pullRes = engine.runSync(true)
        assertTrue(pullRes.clean)
        assertEquals(1, pullRes.pulled)
        assertEquals("Original Title", local.tasks["task_cas_01"]?.title)
        assertNotNull(local.savedEncryptedCursor)
        assertNull(local.savedCursor, "Plaintext cursor must remain untouched")

        // 2. Push local update with EQUAL updatedAt -> must bump +1ms BEFORE encrypting so AAD matches!
        val edited = local.tasks["task_cas_01"]!!.copy(title = "Edited Title")
        local.tasks[edited.id] = edited
        local.enqueueUpdate(edited, now.toEpochMilli())

        val pushRes = engine.runSync(true)
        assertTrue(pushRes.clean)
        assertEquals(1, pushRes.pushed)
        val updatedRec = server.encrypted.values.single { it.taskId == "task_cas_01" }
        assertEquals("2026-12-31T12:00:00.001Z", updatedRec.clientUpdatedAt)
        val decrypted = E2eeWireMapper.decrypt(updatedRec, dek)
        assertEquals("Edited Title", decrypted.title)
        assertEquals(Instant.parse("2026-12-31T12:00:00.001Z"), local.tasks["task_cas_01"]?.updatedAt)

        // 3. Corrupt ciphertext on server -> pull MUST fail closed and freeze encrypted cursor
        val cursorBeforeCorrupt = local.savedEncryptedCursor
        server.encrypted["enc_bad"] = updatedRec.copy(
            id = "enc_bad",
            taskId = "task_corrupt_01",
            ciphertext = "AAAA_corrupt_ciphertext_payload_data_1234567890",
            updated = "2026-12-31 12:10:00.000Z",
        )
        val badRes = engine.runSync(true)
        assertFalse(badRes.clean)
        assertEquals("error", badRes.status)
        assertEquals(cursorBeforeCorrupt, local.savedEncryptedCursor, "Encrypted cursor must freeze on decrypt failure")
    }

    @Test
    fun unauthorized401WipesDekWhilePreservingPin() = runTest {
        val local = FakeE2eeLocal()
        val remote = FakeRemote()
        val server = FakeE2eeServer()
        val keyStore = InMemoryE2eeKeyStore()
        val pinStore = InMemoryE2eePinStore()
        val dek = E2eeCrypto.randomBytes(32)
        val vault = makeVault(dek)
        keyStore.save(StoredE2eeKey("u1", vault.vaultUuid, 1, E2eeCrypto.encodeBase64Url(dek)))
        pinStore.save(E2eePin("u1", vault.vaultUuid, 1, 1))
        server.injectUnauthorized401 = true

        val engine = SyncEngine(
            remote = remote,
            local = local,
            clock = clock,
            throttleMs = 0,
            e2ee = SyncE2eeContext(server, keyStore, pinStore),
        ) { "u1" }

        val res = engine.runSync(true)
        assertTrue(res.notSignedIn)
        assertNull(keyStore.load("u1"), "401 must wipe DEK")
        assertNotNull(pinStore.load("u1"), "401 must preserve TOFU pin")
    }

    @Test
    fun vaultLifecycleMigrationFullDekRotationLosslessAbortAndReset() = runTest {
        val server = FakeE2eeServer()
        val keyStore = InMemoryE2eeKeyStore()
        val pinStore = InMemoryE2eePinStore()
        var replacedToken: String? = null

        val task1 = sampleTask("task_mig_01", "Migrated task #1")
        val task2 = sampleTask("task_mig_02", "Migrated task #2")
        server.plaintext[task1.id] = WireMapper.push(task1, "dev-1", "u1", 15)
        server.plaintext[task2.id] = WireMapper.push(task2, "dev-1", "u1", 15)

        val manager = E2eeVaultManager(
            remote = server,
            keyStore = keyStore,
            pinStore = pinStore,
            deviceIdProvider = { "dev-1" },
            ownerIdProvider = { "u1" },
            clock = clock,
            onNewSessionToken = { replacedToken = it },
        )

        // 1. Enable & Migrate
        val (activeVault, recoveryKey) = manager.enableAndMigrate("correct-horse-battery-staple")
        assertEquals("active", activeVault.state)
        assertEquals(1, activeVault.keyVersion)
        assertTrue(recoveryKey.startsWith("GSD1-"))
        assertTrue(server.plaintext.isEmpty())
        assertEquals(2, server.encrypted.size)

        // 2. Sign out clears DEK, keeps pin -> unlock with recovery key restores exact DEK
        val dekV1 = checkNotNull(keyStore.load("u1")).dekBytes()
        manager.signOutCleanup()
        assertNull(keyStore.load("u1"))
        assertNotNull(pinStore.load("u1"))
        manager.unlock(recoveryKey = recoveryKey)
        assertContentEquals(dekV1, checkNotNull(keyStore.load("u1")).dekBytes())

        // 3. Unlocked-device passphrase reset updates passphrase_version and works on next unlock
        val patched = manager.resetPassphraseFromUnlockedDevice("brand-new-passphrase-1234")
        assertEquals(2, patched.passphraseVersion)
        assertEquals(2, patched.vaultVersion)
        manager.signOutCleanup()
        manager.unlock(passphrase = "brand-new-passphrase-1234")
        assertContentEquals(dekV1, checkNotNull(keyStore.load("u1")).dekBytes())

        // 4. Full DEK Rotation (key_version 1 -> 2) with revokeOtherSessions
        val (rotatedVault, newRecoveryKey) = manager.rotateDek(
            newPassphrase = "rotated-passphrase-5678",
            revokeOtherSessions = true,
        )
        assertEquals("active", rotatedVault.state)
        assertEquals(2, rotatedVault.keyVersion)
        assertEquals(1, server.revokedOtherSessionsCount)
        assertEquals("fresh-jwt-token", replacedToken)
        assertTrue(newRecoveryKey.startsWith("GSD1-"))
        assertTrue(server.encrypted.values.all { it.keyVersion == 2 })

        val dekV2 = checkNotNull(keyStore.load("u1")).dekBytes()
        assertFalse(dekV1.contentEquals(dekV2))
        for (enc in server.encrypted.values) {
            val dec = E2eeWireMapper.decrypt(enc, dekV2)
            assertTrue(dec.title.startsWith("Migrated task"))
        }

        // 5. RemoteEraser refuses when locked, performs atomic erase when active
        val remote = FakeRemote()
        val eraser = RemoteEraser(remote, throttleMs = 0, e2ee = SyncE2eeContext(server, keyStore, pinStore))
        manager.signOutCleanup()
        assertFailsWith<E2eeEraseBlockedException> { eraser.erase("u1") }
        assertEquals(2, server.encrypted.size)

        manager.unlock(passphrase = "rotated-passphrase-5678")
        eraser.erase("u1")
        assertEquals(1, server.erasedAtomicCount)
        assertTrue(server.encrypted.isEmpty())

        // 6. Atomic Vault Reset creates new vault_uuid
        val (resetVault, _) = manager.resetVault("fresh-vault-passphrase-99")
        assertEquals("active", resetVault.state)
        assertTrue(resetVault.vaultUuid != rotatedVault.vaultUuid)
    }

    @Test
    fun resetVaultPreservesAndUploadsAlreadySyncedLocalTasks() = runTest {
        val server = FakeE2eeServer()
        val remote = FakeRemote()
        val local = FakeE2eeLocal()
        val keyStore = InMemoryE2eeKeyStore()
        val pinStore = InMemoryE2eePinStore()

        val manager = E2eeVaultManager(
            remote = server,
            keyStore = keyStore,
            pinStore = pinStore,
            deviceIdProvider = { "dev-1" },
            ownerIdProvider = { "u1" },
            clock = clock,
            onPrepareLocalForNewVault = { prepareLocalForNewVault(local, now.toEpochMilli()) },
        )
        val engine = SyncEngine(
            remote = remote,
            local = local,
            clock = clock,
            throttleMs = 0,
            e2ee = SyncE2eeContext(server, keyStore, pinStore),
            ownerId = { "u1" },
        )

        // Start with an active vault and a task that was already synced (no pending queue row).
        manager.enableAndMigrate("initial-passphrase-1234")
        val syncedTask = sampleTask(id = "task_synced_before_reset", title = "Keep me after reset")
        local.upsertFromRemote(syncedTask)
        local.enqueueUpdate(syncedTask, now.toEpochMilli())
        val firstSync = engine.runSync(triggeredByUser = true)
        assertEquals("success", firstSync.status)
        assertEquals(1, server.encrypted.size)
        assertTrue(local.pendingQueue().isEmpty())
        local.saveEncryptedCursor("2026-12-31 12:00:00.001Z")

        // Reset the vault (server wipes encrypted_tasks) and sync immediately.
        val (freshVault, recoveryKey) = manager.resetVault("new-reset-passphrase-5678")
        assertEquals("active", freshVault.state)
        assertTrue(recoveryKey.startsWith("GSD1-"))
        assertNull(local.encryptedCursor())
        assertTrue(local.pendingQueue().any { it.taskId == syncedTask.id })

        val postResetSync = engine.runSync(triggeredByUser = true)
        assertEquals("success", postResetSync.status)
        assertEquals(1, postResetSync.pushed)
        assertNotNull(local.taskById(syncedTask.id), "Previously synced task must survive vault reset")
        assertEquals(1, server.encrypted.size, "Local task must upload to the new vault")

        val newDek = checkNotNull(keyStore.load("u1")).dekBytes()
        val decrypted = E2eeWireMapper.decrypt(server.encrypted.values.single(), newDek)
        assertEquals("Keep me after reset", decrypted.title)
    }
}
