package dev.vinny.gsd.sync

import dev.vinny.gsd.model.FocusFields
import dev.vinny.gsd.model.SavedPlacement
import dev.vinny.gsd.model.Task
import dev.vinny.gsd.model.TaskJson
import dev.vinny.gsd.model.TopThree
import dev.vinny.gsd.model.TopThree.PullAction
import dev.vinny.gsd.store.SyncOp
import dev.vinny.gsd.store.SyncQueueEntity
import java.time.Clock
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SyncResult(
    val status: String, // success | partial | error | paused
    val pushed: Int,
    val pulled: Int,
    val conflicts: Int,
    val failedItems: Int,
    val error: String? = null,
    /** True when the run did nothing because no owner was signed in. */
    val notSignedIn: Boolean = false,
    /** Evaluated E2EE state when E2EE support is attached. */
    val e2eeState: E2eeState? = null,
) {
    /**
     * The run pulled, pushed, and reconciled without an error, though some pushes may still be failing
     * ("partial"). Work that must see data at least as fresh as the server, such as the auto-archive
     * sweep, waits for a clean run (parity backlog B-46). Never true when E2EE paused sync.
     */
    val clean: Boolean get() = error == null && (e2eeState == null || !e2eeState.pausesSync)
}

class MalformedRemoteVersion : Exception("Remote task version is missing or malformed")

/** No owner resolved: a guest listing is empty and must never drive pull or reconciliation (spec §9.4). */
class NotSignedIn : Exception("Not signed in")

/**
 * The account this run started for signed out, or another signed in, before a write (parity backlog B-14,
 * web #538). The run stops where it is: nothing pulled lands, nothing is deleted, and no retry is spent.
 */
class StaleSyncSession : Exception("Sync session ended before this write")

/**
 * The last-write-wins sync engine (spec §9.3–§9.5): pull → push → deletion
 * reconciliation, one run at a time. Every rule here is exercised by JVM
 * tests over fakes — this class must stay free of Android imports.
 */
class SyncEngine(
    private val remote: SyncRemote,
    private val local: SyncLocalStore,
    private val clock: Clock,
    private val throttleMs: Long = 100,
    /** A resurrect-on-sight step that failed but didn't fail the run (§9.4). The engine has no logger, so the app logs it. */
    private val onResurrectFailed: (Exception) -> Unit = {},
    private val e2ee: SyncE2eeContext? = null,
    // Last, so a trailing lambda at a call site stays the owner
    private val ownerId: suspend () -> String? = { null },
) {
    private class ActiveE2eeSession(
        val remote: E2eeRemote,
        val vault: VaultRecord,
        val dek: ByteArray,
    )
    companion object {
        /**
         * Bump when a build first reads a new synced field, in step with the web's
         * `SYNC_CONFIG.PULL_CURSOR_VERSION` and iOS `SyncCursor.contractVersion`. 3 is `saved_at`, and 4 is the top
         * three pick, `focus_date` and `focus_rank` (spec-top-three.md §6).
         */
        const val PULL_CONTRACT_VERSION = TopThree.FOCUS_CONTRACT
        private const val EPOCH_CURSOR = "1970-01-01 00:00:00.000Z"
    }

    private val mutex = Mutex()

    private val backoffMs = longArrayOf(5_000, 10_000, 30_000, 60_000, 300_000)

    suspend fun runSync(triggeredByUser: Boolean): SyncResult = mutex.withLock {
        val startedAt = clock.instant()
        var pulled = 0
        var conflicts = 0
        var pushed = 0
        var pushFailures = 0
        var error: String? = null
        var notSignedIn = false
        var evaluatedE2ee: E2eeState? = null
        try {
            val owner = ownerId() ?: throw NotSignedIn()
            var activeE2ee: ActiveE2eeSession? = null
            if (e2ee != null) {
                val statusResp = e2ee.remote.fetchVaultStatus()
                val pin = e2ee.pinStore.load(owner)
                val storedKey = e2ee.keyStore.load(owner)
                val state = E2eeStateEvaluator.evaluate(owner, statusResp, pin, storedKey)
                evaluatedE2ee = state
                e2ee.onStateEvaluated?.invoke(state)
                if (state.pausesSync) {
                    return@withLock SyncResult(
                        status = "paused",
                        pushed = 0,
                        pulled = 0,
                        conflicts = 0,
                        failedItems = local.failedQueue().size,
                        error = null,
                        notSignedIn = false,
                        e2eeState = state,
                    )
                }
                if (state is E2eeState.Active) {
                    val existingPin = e2ee.pinStore.load(owner)
                    if (existingPin == null || existingPin.vaultVersion != state.vault.vaultVersion || existingPin.keyVersion != state.vault.keyVersion) {
                        e2ee.pinStore.save(
                            E2eePin(owner, state.vault.vaultUuid, state.vault.vaultVersion, state.vault.keyVersion),
                        )
                    }
                    activeE2ee = ActiveE2eeSession(e2ee.remote, state.vault, checkNotNull(storedKey).dekBytes())
                }
            }

            val pullOutcome = pull(owner, activeE2ee)
            pulled = pullOutcome.pulled
            conflicts = pullOutcome.conflicts
            pulled += resurrectOnSightOrReport(owner, activeE2ee)

            val pushOutcome = push(owner, activeE2ee)
            pushed = pushOutcome.first
            pushFailures = pushOutcome.second

            reconcileDeletions(owner, activeE2ee)
            // The one-time full pull is spent only by a run that finished. A refused token lists as an empty
            // account, and that run can't get this far: with rows to repair, reconcile asks the server who the
            // token belongs to and stops. Stamped at the end of the pull, a guest's empty listing spent it.
            if (pullOutcome.stampsContract) {
                fence(owner)
                local.savePullContractVersion(PULL_CONTRACT_VERSION)
            }
        } catch (failure: Exception) {
            error = failure.message ?: failure.javaClass.simpleName
            // A token the server rejects is a dead session, however long before it expires (review S1).
            // That's a 401. A 403 ends the run and keeps the session (spec §10.3).
            val endsSession = (failure as? PocketBaseApi.Unauthorized)?.endsSession == true
            if (endsSession) {
                // Wipe DEK on 401 while preserving TOFU pin (plan §4.2).
                e2ee?.keyStore?.clear()
            }
            notSignedIn = failure is NotSignedIn || endsSession
        }
        val failedCount = local.failedQueue().size
        val status = when {
            error != null -> "error"
            pushFailures > 0 || failedCount > 0 -> "partial"
            else -> "success"
        }
        val result = SyncResult(status, pushed, pulled, conflicts, failedCount, error, notSignedIn, evaluatedE2ee)
        local.insertHistory(
            SyncHistoryEntry(
                timestamp = startedAt.toEpochMilli(),
                status = status,
                pushedCount = pushed,
                pulledCount = pulled,
                conflictsResolved = conflicts,
                failedCount = failedCount,
                errorMessage = error,
                durationMs = clock.instant().toEpochMilli() - startedAt.toEpochMilli(),
                deviceId = local.deviceId(),
                triggeredBy = if (triggeredByUser) "user" else "auto",
            ),
        )
        result
    }

    /**
     * Checked just before each write rather than inside its Room transaction: the session lives in the
     * token store, not the database, so a sign-out can still land between the check and one write.
     */
    private suspend fun fence(owner: String) {
        if (ownerId() != owner) throw StaleSyncSession()
    }

    private suspend fun pull(owner: String, activeE2ee: ActiveE2eeSession?): PullOutcome {
        var pulled = 0
        var conflicts = 0
        var maxApplied: Instant? = null
        val now = clock.instant()
        val stored = if (activeE2ee != null) local.encryptedCursor() else local.cursor()
        val contract = local.pullContractVersion()
        // A build older than this one stored rows without a field this build reads, behind its cursor: re-pull once and
        // merge, before any push could send that field empty (spec 2026-10-29 §2). The stored version alone decides, so
        // a missing cursor doesn't exempt a device (spec-top-three.md C4-1).
        val backfill = contract < PULL_CONTRACT_VERSION
        val cursor = if (backfill) EPOCH_CURSOR else stored ?: EPOCH_CURSOR

        suspend fun applyPulledWire(wire: WireTask, updatedStamp: String?) {
            val existing = local.taskById(wire.taskId)
            // A task coming back over its tombstone merges into that row, so this device's fields survive (§9.4)
            val mapped = WireMapper.pull(wire, existing ?: local.buriedTask(wire.taskId)) ?: return
            fence(owner) // resolving a tombstone can remove it, and that's a write to this account's data
            if (!resolveTombstone(local, mapped.id, mapped.updatedAt, now)) {
                return // archived/trashed locally, remote not strictly newer (parity spec P§4)
            }
            val incoming = mapped.copy(updatedAt = RemoteStamp.capped(mapped.updatedAt, now))
            val heldOff = RemoteStamp.isPastCeiling(mapped.updatedAt, now) && local.hasQueuedWrite(mapped.id)
            val merge = merge(contract, existing, incoming, heldOff) ?: return
            when (merge.action) {
                PullAction.NONE -> Unit // equal or local newer, outside a backfill (spec §9.3)
                PullAction.COPY_FIELDS -> {
                    fence(owner)
                    local.upsertFromRemote(checkNotNull(existing).withUnreadFields(checkNotNull(merge.row)))
                }
                PullAction.INSERT, PullAction.TAKE_REMOTE -> {
                    if (merge.conflict) conflicts++ // remote won over a local copy, informational (spec §9.7)
                    fence(owner)
                    local.upsertFromRemote(incoming)
                    pulled++
                    PbDates.parse(updatedStamp)?.let { stamp ->
                        if (maxApplied == null || stamp.isAfter(maxApplied)) maxApplied = stamp
                    }
                }
            }
        }

        if (activeE2ee != null) {
            BoundedListing.collectEncrypted(cursor, activeE2ee.remote::listEncryptedTasks) { result ->
                // Fail-closed: decrypt every record in the page; any decrypt/AAD/padding error throws and
                // freezes the encrypted cursor without partial advance.
                val decrypted = result.items.mapIndexed { index, enc ->
                    val wire = E2eeWireMapper.decrypt(enc, activeE2ee.dek)
                    wire to result.updatedStamps.getOrNull(index)
                }
                for ((wire, stamp) in decrypted) {
                    applyPulledWire(wire, stamp)
                }
            }
        } else {
            BoundedListing.collect(cursor, remote::listTasks) { result ->
                result.items.forEachIndexed { index, wire ->
                    applyPulledWire(wire, result.updatedStamps.getOrNull(index))
                }
            }
        }
        fence(owner)
        maxApplied?.let { applied ->
            val next = PbDates.cursorAfter(applied)
            // A backfill never moves the cursor back
            if (!backfill || stored == null || next > stored) {
                if (activeE2ee != null) local.saveEncryptedCursor(next) else local.saveCursor(next)
            }
        }
        return PullOutcome(pulled, conflicts, stampsContract = stored == null || backfill)
    }

    /** What a pull did, and whether the run owes the contract stamp once it finishes. */
    private class PullOutcome(val pulled: Int, val conflicts: Int, val stampsContract: Boolean)

    /**
     * Deletes made while signed out were dropped at sign-in and their ids remembered (spec §8.21). The
     * pull cannot bring those tasks back: the local tombstone is newer than the server copy, and a kept
     * cursor would not even list it. So one listing of the account, with the owner confirmed as for
     * reconciliation, brings back every remembered id it finds and then forgets them (§9.4). A task with no
     * server copy keeps its Trash row, the only copy there is. Two ids stay remembered for the next run. One the
     * far-future hold-off skips: this run's push heals that record, and the next run brings the task back (SPEC-3
     * rule 4). One with a delete queued since it was remembered: that delete is the user's latest act, so the task
     * stays in Trash while the push sends it (AND-RESURRECT-2). Returns how many came back.
     */
    private suspend fun resurrectOnSight(owner: String, activeE2ee: ActiveE2eeSession?): Int {
        val remembered = local.resurrectOnSight()
        if (remembered.isEmpty()) return 0
        val listing: List<WireTask> = if (activeE2ee != null) {
            BoundedListing.collectEncrypted(EPOCH_CURSOR, activeE2ee.remote::listEncryptedTasks)
                .filter { it.taskId in remembered }
                .map { E2eeWireMapper.decrypt(it, activeE2ee.dek) }
        } else {
            BoundedListing.collect(EPOCH_CURSOR, remote::listTasks)
                .filter { it.taskId in remembered }
        }
        remote.confirmIdentity(owner) // a guest listing is empty, and would forget every id (§9.4)
        val now = clock.instant()
        var pulled = 0
        val kept = mutableSetOf<String>()
        listing.forEach { wire ->
            if (local.isArchived(wire.taskId)) return@forEach // the archive was the last act, so it stands (SPEC-3 §8.2)
            if (local.hasQueuedDelete(wire.taskId)) {
                kept += wire.taskId
                return@forEach
            }
            val existing = local.taskById(wire.taskId)
            // A trashed task merges into its Trash row, so the rich time entries and this device's reminder state survive
            val mapped = WireMapper.pull(wire, existing ?: local.buriedTask(wire.taskId)) ?: return@forEach
            if (RemoteStamp.isPastCeiling(mapped.updatedAt, now) && local.hasQueuedWrite(mapped.id)) {
                kept += mapped.id
                return@forEach
            }
            val incoming = mapped.copy(updatedAt = RemoteStamp.capped(mapped.updatedAt, now))
            if (existing != null && incoming.updatedAt.toEpochMilli() <= existing.updatedAt.toEpochMilli()) return@forEach
            fence(owner)
            local.removeTombstone(incoming.id)
            local.upsertFromRemote(incoming)
            pulled++
        }
        fence(owner)
        local.forgetResurrectOnSight(remembered - kept)
        return pulled
    }

    private suspend fun resurrectOnSightOrReport(owner: String, activeE2ee: ActiveE2eeSession?): Int = try {
        resurrectOnSight(owner, activeE2ee)
    } catch (failure: Exception) {
        val endsTheRun = failure is CancellationException || failure is StaleSyncSession ||
            failure is IdentityMismatch || failure is PocketBaseApi.Unauthorized || failure is E2eeCryptoException
        if (endsTheRun) throw failure
        onResurrectFailed(failure)
        0
    }

    /**
     * One pulled record against the local row, decided by the corpus's [TopThree.pullMerge] (spec-top-three.md §6).
     * A queued write that holds off a far-future remote makes the local copy win, as a newer one would, so the
     * backfill still copies what this row never read, and the push heals the record (§9.3, sprint question S-SPEC-01).
     * Null skips the record: a held-off remote with no local copy waits for the push.
     */
    private fun merge(contract: Int, existing: Task?, incoming: Task, heldOff: Boolean): TopThree.PullMergeResult? {
        if (heldOff && existing == null) return null
        val remote = incoming.mergeRow().let { row ->
            if (heldOff) row.copy(updatedAt = checkNotNull(existing).updatedAt.minusMillis(1)) else row
        }
        return TopThree.pullMerge(contract, tombstoned = false, local = existing?.mergeRow(), remote = remote)
    }

    private fun Task.withPlacementOf(current: Task): Task =
        copy(savedAt = current.savedAt, focusDate = current.focusDate, focusRank = current.focusRank)

    private fun Task.mergeRow(): TopThree.MergeRow =
        TopThree.MergeRow(updatedAt, FocusFields(focusDate, focusRank), savedAt)

    /**
     * What a backfill copies onto a row this device wins: the pick, and `savedAt` only when the row can be Saved, so
     * a newer completion or timer wins and the push clears `saved_at` (sprint question S-WEB-02). Every other field,
     * `updatedAt` included, stays, and nothing is queued.
     */
    private fun Task.withUnreadFields(merged: TopThree.MergeRow): Task = copy(
        focusDate = merged.focus.focusDate,
        focusRank = merged.focus.focusRank,
        savedAt = if (SavedPlacement.canSave(this)) merged.savedAt else savedAt,
    )

    /** [version] is the listed `client_updated_at` as the server wrote it: the guarded route compares it byte for byte. */
    private data class RemoteEntry(val recordId: String, val version: String, val stamp: Instant?, val deviceId: String)

    private suspend fun fetchRemoteIndex(activeE2ee: ActiveE2eeSession?): MutableMap<String, RemoteEntry> =
        if (activeE2ee != null) {
            BoundedListing.collectEncrypted(EPOCH_CURSOR, activeE2ee.remote::listEncryptedTasks)
                .associateTo(mutableMapOf()) { enc ->
                    enc.taskId to RemoteEntry(enc.id, enc.clientUpdatedAt, PbDates.parse(enc.clientUpdatedAt), enc.deviceId)
                }
        } else {
            BoundedListing.collect(EPOCH_CURSOR, remote::listTasks)
                .associateTo(mutableMapOf()) { wire ->
                    wire.taskId to RemoteEntry(wire.id, wire.clientUpdatedAt, PbDates.parse(wire.clientUpdatedAt), wire.deviceId)
                }
        }

    /** Returns pushed count to permanently-failed-this-drain count. */
    private suspend fun push(owner: String, activeE2ee: ActiveE2eeSession?): Pair<Int, Int> {
        val pending = local.pendingQueue().sortedBy { it.id }
        // The index is for the queue. With nothing queued, reconciliation's listing is the only one (§9.5).
        if (pending.isEmpty()) return 0 to 0
        val deviceId = local.deviceId()
        val defaultReminder = local.defaultReminderMinutes()
        val index = fetchRemoteIndex(activeE2ee)
        var pushed = 0
        var failures = 0
        var identityConfirmed = false
        // taskId -> the version this push wrote, so a later delete in the same push knows the listed version is its own
        val writtenThisPush = mutableMapOf<String, String>()
        val now = clock.instant()
        for (item in pending) {
            fence(owner) // outside the item's try: a session that ended must not spend this item's retries
            if (item.retryCount > 0) {
                val waitMs = backoffMs[(item.retryCount - 1).coerceAtMost(backoffMs.lastIndex)]
                val lastAttempt = item.lastAttemptAt ?: 0L
                if (now.toEpochMilli() < lastAttempt + waitMs) continue // backoff gate
            }
            // A refused token lists as a guest, so an unlisted task proves nothing until the server names this
            // account. Once per push, outside the item's try: a refusal ends the push and charges no row.
            if (index[item.taskId] == null && !identityConfirmed) {
                remote.confirmIdentity(owner)
                identityConfirmed = true
                fence(owner) // the call waited on the network: a sign-out or account switch in that window ends the push
            }
            try {
                when (item.operation) {
                    SyncOp.CREATE, SyncOp.UPDATE -> {
                        val payload = item.payloadJson?.let { raw ->
                            TaskJson.decodeOrNull(TaskJson.json.parseToJsonElement(raw))
                        }
                        if (payload == null) {
                            local.markQueueItemDone(item.id)
                            continue
                        }
                        val remoteEntry = index[item.taskId]
                        if (remoteEntry != null && remoteEntry.stamp == null) {
                            // a missing or malformed remote version may protect, never authorize overwrite (S§8.2)
                            throw MalformedRemoteVersion()
                        }
                        val remoteStamp = remoteEntry?.stamp
                        if (remoteStamp != null && RemoteStamp.isNewer(remoteStamp, payload.updatedAt.toEpochMilli(), now)) {
                            local.markQueueItemDone(item.id) // LWW payload guard: pull delivers remote (spec §9.3)
                            continue
                        }
                        // Placement and the pick come from the current row: a payload queued by an older build has
                        // neither (C4-6)
                        val current = local.taskById(item.taskId)
                        if (remoteEntry == null && current == null) {
                            // F4: the server lists no record and this device no longer holds the task (archived,
                            // Trash, or gone), either because its delete landed or because it never uploaded, so a
                            // create from this snapshot would bring back a task the user removed
                            local.markQueueItemDone(item.id)
                            continue
                        }
                        // D-10: payload ?? current row ?? this device's default, so an older null sends a number
                        val offsetDefault = current?.notifyBefore ?: defaultReminder
                        val wire = if (current != null) {
                            WireMapper.push(payload.withPlacementOf(current), deviceId, owner, offsetDefault)
                        } else {
                            WireMapper.push(payload, deviceId, owner, offsetDefault, hasCurrentRow = false)
                        }
                        if (remoteEntry != null) {
                            // Compute +1ms CAS bump BEFORE encrypting so AAD client_updated_at matches the wire column!
                            val sent = RemoteStamp.guardedVersion(wire.clientUpdatedAt, remoteEntry.version)
                            val updatedWire = wire.copy(clientUpdatedAt = sent)
                            if (activeE2ee != null) {
                                val encBody = E2eeWireMapper.encrypt(updatedWire, activeE2ee.dek, activeE2ee.vault.keyVersion)
                                activeE2ee.remote.updateEncryptedTaskGuarded(remoteEntry.recordId, remoteEntry.version, encBody)
                            } else {
                                remote.updateTaskGuarded(remoteEntry.recordId, remoteEntry.version, updatedWire)
                            }
                            index[item.taskId] = RemoteEntry(remoteEntry.recordId, sent, PbDates.parse(sent), wire.deviceId)
                            writtenThisPush[item.taskId] = sent
                            if (sent != wire.clientUpdatedAt) {
                                // The server holds the bumped stamp, so the row takes it too: an archive queued next
                                // carries the row's stamp, and a stale one would read as a newer remote edit.
                                fence(owner)
                                local.restampIfUnchanged(
                                    item.taskId, payload.updatedAt.toEpochMilli(), PbDates.parse(sent)!!.toEpochMilli(),
                                )
                            }
                        } else {
                            if (activeE2ee != null) {
                                val encBody = E2eeWireMapper.encrypt(wire, activeE2ee.dek, activeE2ee.vault.keyVersion)
                                val created = activeE2ee.remote.createEncryptedTask(encBody)
                                index[item.taskId] = RemoteEntry(
                                    created.id, created.clientUpdatedAt, PbDates.parse(created.clientUpdatedAt), created.deviceId,
                                )
                                writtenThisPush[item.taskId] = created.clientUpdatedAt
                            } else {
                                val created = remote.createTask(wire)
                                index[item.taskId] = RemoteEntry(
                                    created.id, created.clientUpdatedAt, PbDates.parse(created.clientUpdatedAt), created.deviceId,
                                )
                                writtenThisPush[item.taskId] = created.clientUpdatedAt
                            }
                        }
                        if (payload.notifyBefore == null && current != null && current.notifyBefore == null) {
                            local.settleNotifyBefore(item.taskId, defaultReminder) // the row now matches the server
                        }
                        local.markQueueItemDone(item.id)
                        pushed++
                    }
                    SyncOp.DELETE -> {
                        val listed = index[item.taskId]
                        val remoteStamp = listed?.stamp
                        val ownWrite = listed != null &&
                            (writtenThisPush[item.taskId] == listed.version || isOwnBump(item, listed, deviceId))
                        // An own write relaxes the archived-version check only. The queued-after check always applies: with a
                        // skewed writer clock the pull reads this delete as stale and keeps the task live, and the push must agree.
                        if ((!ownWrite && remoteEditedAfterArchive(item, remoteStamp, now)) || remoteEditedAfterQueued(item, remoteStamp, now)) {
                            local.markQueueItemDone(item.id) // resolved: the newer remote edit stays (B-42, B-47)
                            continue
                        }
                        if (listed != null) {
                            // A delete carries no payload to compare, and the user asked for the record to go. With no
                            // parseable stamp the staleness checks pass, and the raw listed version is the guard (R15).
                            if (activeE2ee != null) {
                                activeE2ee.remote.deleteEncryptedTaskGuarded(listed.recordId, listed.version)
                            } else {
                                remote.deleteTaskGuarded(listed.recordId, listed.version)
                            }
                        }
                        index.remove(item.taskId)
                        local.markQueueItemDone(item.id)
                        pushed++
                    }
                }
                if (throttleMs > 0) delay(throttleMs)
            } catch (_: PocketBaseApi.RateLimited) {
                return pushed to failures // abort the whole push loop; items stay pending (spec §9.5)
            } catch (_: PocketBaseApi.VaultConflict) {
                return pushed to failures // vault migrated or rotated concurrently; stay pending without spending retries
            } catch (_: PocketBaseApi.VersionConflict) {
                continue // another device wrote since the listing: the row stays queued, uncharged, and the next sync's LWW decides
            } catch (ended: StaleSyncSession) {
                throw ended // a session that ended charges no row; runSync reports the error
            } catch (refused: PocketBaseApi.Unauthorized) {
                throw refused // a 401 or a 403 ends the push and charges no row; runSync reports which it was
            } catch (failure: Exception) {
                val newCount = item.retryCount + 1
                val nowFailed = newCount >= 5
                if (nowFailed) failures++
                local.bumpQueueRetry(
                    item.id,
                    failure.message ?: failure.javaClass.simpleName,
                    now.toEpochMilli(),
                    nowFailed,
                )
            }
        }
        return pushed to failures
    }

    /**
     * This device's own bump from an earlier push or a push that was cut short (F3): the listed record carries this
     * device's id and sits exactly one millisecond past the archived version, which only the equal-stamp bump produces.
     * Another device's edit at that stamp carries its own id, so it still reads as newer.
     */
    private fun isOwnBump(item: SyncQueueEntity, listed: RemoteEntry, deviceId: String): Boolean {
        val archived = item.payloadJson?.let { raw -> TaskJson.decodeOrNull(TaskJson.json.parseToJsonElement(raw)) }
            ?: return false
        return listed.deviceId == deviceId && listed.stamp?.toEpochMilli() == archived.updatedAt.toEpochMilli() + 1
    }

    /** Any delete, Trash or manual, is stale once the server copy changed after it was queued (B-42). */
    private fun remoteEditedAfterQueued(item: SyncQueueEntity, remoteStamp: Instant?, now: Instant): Boolean =
        remoteStamp != null && RemoteStamp.isNewer(remoteStamp, item.timestamp, now)

    /**
     * An archive's delete carries the task as it was archived (spec §9.5). A remote newer than that
     * version means another device edited the task after this copy last synced: a pull missed the
     * edit, or it landed between the pull and the archive. Archiving the stale copy must not delete it
     * (parity backlog B-47). A delete with no payload (trash) skips this check. A listed remote with no
     * usable version passes this check and is sent with its raw version (R15).
     */
    private fun remoteEditedAfterArchive(item: SyncQueueEntity, remoteStamp: Instant?, now: Instant): Boolean {
        if (remoteStamp == null) return false
        val archived = item.payloadJson?.let { raw -> TaskJson.decodeOrNull(TaskJson.json.parseToJsonElement(raw)) }
            ?: return false
        return RemoteStamp.isNewer(remoteStamp, archived.updatedAt.toEpochMilli(), now)
    }

    /**
     * Destructive, runs LAST; safe only because of enqueue-before-write (spec §9.4).
     * Three verdicts per task absent from the remote index (S§8.3): a pending queue
     * row PROTECTs it (still trying to push); a failed-only row means the content
     * never reached the server, so it is ABANDONed to trash instead of erased; no
     * queue row at all means the remote delete already landed, so it is APPLYed locally.
     * A guest listing is empty too, so ABANDON and APPLY wait for the server to confirm the
     * owner in this same run. A steady-state run with nothing to reconcile makes no extra request.
     * That check waits on the network, so the pending queue is read once more after it: an edit
     * queued meanwhile protects its task (sprint backlog RECONCILE-RECHECK).
     */
    private suspend fun reconcileDeletions(owner: String, activeE2ee: ActiveE2eeSession?) {
        val remoteIds = fetchRemoteIndex(activeE2ee).keys
        // Tasks before queues: a task and its queue row commit together, so any task in this snapshot
        // has its row visible to the reads below. The other order deletes a task captured in between.
        val active = local.activeTasks()
        val pending = local.pendingQueue().map { it.taskId }.toSet()
        val failed = local.failedQueue().map { it.taskId }.toSet()
        val now = clock.instant().toEpochMilli()
        val unprotected = active.filter { it.id !in remoteIds && it.id !in pending } // pending → PROTECT
        if (unprotected.isEmpty()) return
        remote.confirmIdentity(owner)
        val queuedSince = local.pendingQueue().map { it.taskId }.toSet()
        unprotected.filter { it.id !in queuedSince }.forEach { task ->
            fence(owner)
            if (task.id in failed) local.abandonToTrash(task.id, now) // ABANDON
            else local.deleteFromRemote(task.id)                      // APPLY
        }
    }

    suspend fun requeueFailed() = local.requeueFailed()
}
