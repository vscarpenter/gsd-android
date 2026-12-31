package dev.vinny.gsd.sync

import dev.vinny.gsd.model.Task
import dev.vinny.gsd.store.SyncQueueEntity

/** Remote surface the engine drives — PocketBaseApi implements it; tests fake it. */
interface SyncRemote {
    suspend fun listTasks(page: Int, updatedCursor: String): TaskListPage
    suspend fun createTask(wire: WireTask): WireTask
    suspend fun updateTaskGuarded(recordId: String, expectedVersion: String, wire: WireTask)
    suspend fun deleteTaskGuarded(recordId: String, expectedVersion: String)
    /** The unconditional collection delete, for Erase Everywhere and account deletion only (ADR 0021). */
    suspend fun deleteTask(recordId: String)

    /**
     * Returns only when the server recognizes this session as [ownerId]. A guest or another
     * account throws, so an empty listing is never mistaken for an empty account (spec §9.4).
     */
    suspend fun confirmIdentity(ownerId: String)
}

/** The server answered the identity check with a different account than the local owner. */
class IdentityMismatch : Exception("Server session belongs to a different account")

/** The two account-level calls deletion needs, separated from the task listing (S§8.4). */
interface AccountRemote {
    /** `DELETE /api/gsd/account`; throws `PocketBaseApi.HttpError(404, …)` where the hook is not deployed. */
    suspend fun deleteAccountViaRoute()
    suspend fun deleteUser(userId: String)
}

sealed interface DeleteAccountOutcome {
    data object Deleted : DeleteAccountOutcome
    /** Nothing was deleted; the listing (or the route's transport) failed first. */
    data object ListingFailed : DeleteAccountOutcome
    /** Some tasks were deleted, then the session was rejected; the account survives. */
    data object PartialAuthRejected : DeleteAccountOutcome
    /** Some tasks were deleted, then another failure or the pass budget ran out; the account survives. */
    data object PartialRetry : DeleteAccountOutcome
    /** Cloud account was deleted and the queue/session already cleared, but the local erase step threw. */
    data object LocalEraseIncomplete : DeleteAccountOutcome
}

data class SyncHistoryEntry(
    val timestamp: Long,
    val status: String,
    val pushedCount: Int,
    val pulledCount: Int,
    val conflictsResolved: Int,
    val failedCount: Int,
    val errorMessage: String?,
    val durationMs: Long,
    val deviceId: String,
    val triggeredBy: String,
)

/**
 * Local surface the engine drives. Remote-sourced writes bypass the TaskStore
 * mutation path on purpose: no re-stamping, no queue enqueue (spec §9.4's
 * enqueue-before-write applies to LOCAL mutations only).
 */
interface SyncLocalStore {
    suspend fun activeTasks(): List<Task>
    suspend fun taskById(id: String): Task?
    suspend fun upsertFromRemote(task: Task)
    suspend fun deleteFromRemote(id: String)

    /** ABANDON verdict (S§8.3): the content never reached the server — keep it recoverable. */
    suspend fun abandonToTrash(id: String, deletedAtMs: Long)
    suspend fun pendingQueue(): List<SyncQueueEntity>
    suspend fun failedQueue(): List<SyncQueueEntity>
    suspend fun markQueueItemDone(id: Long)
    suspend fun bumpQueueRetry(id: Long, error: String, attemptAtMs: Long, nowFailed: Boolean)
    suspend fun requeueFailed()
    suspend fun cursor(): String?
    suspend fun saveCursor(cursor: String)

    /** Forget the pull cursor so the next run lists the whole account (spec §8.21). */
    suspend fun clearCursor()

    /** Separate pull cursor for `encrypted_tasks` (plan §4.1). */
    suspend fun encryptedCursor(): String? = null
    suspend fun saveEncryptedCursor(cursor: String) {}
    suspend fun clearEncryptedCursor() {}

    /** The pull contract the cursor was written under; 0 for a cursor from a build before contracts. */
    suspend fun pullContractVersion(): Int
    suspend fun savePullContractVersion(version: Int)

    /** Queue a push of [task] exactly as stored: no restamp, so LWW still decides (spec §8.21). */
    suspend fun enqueueUpdate(task: Task, nowMs: Long)

    suspend fun deviceId(): String
    suspend fun insertHistory(entry: SyncHistoryEntry)

    /** archivedAt/deletedAt in epoch millis, or null when the id is not tombstoned. */
    suspend fun tombstoneAtMs(id: String): Long?

    /** Remove the id from whichever tombstone store holds it (archive or trash). */
    suspend fun removeTombstone(id: String)

    /**
     * Ids of deletes made while signed out and dropped at sign-in (spec §8.21). The next run that lists
     * the account brings each one it finds back over its tombstone, then forgets them, except one the far-future
     * hold-off skipped (§9.4).
     */
    suspend fun resurrectOnSight(): Set<String>
    suspend fun rememberResurrectOnSight(ids: Set<String>)
    /** Forget [ids] and keep the rest, so an id the step skipped, or one a sign-in added meanwhile, stays. */
    suspend fun forgetResurrectOnSight(ids: Set<String>)

    /** This device's default reminder (D-10): what a null offset resolves to on the wire. */
    suspend fun defaultReminderMinutes(): Int

    /**
     * Writes a resolved offset onto a row that still holds null (D-10). Like reminder bookkeeping, it neither
     * restamps `updatedAt` nor enqueues: the drain just pushed this number, so the device and the server agree.
     */
    suspend fun settleNotifyBefore(id: String, minutes: Int)

    /**
     * Moves the row's `updatedAt` from [fromMs] to [toMs] and returns whether a row changed. The push calls it after a
     * write that sent a stamp one millisecond past the queued one, so the row holds what the server holds. One
     * column, conditional on the row still holding [fromMs] (a newer local edit is never overwritten), and no
     * queue row: the server already has this version.
     */
    suspend fun restampIfUnchanged(id: String, fromMs: Long, toMs: Long): Boolean

    /**
     * The archive or Trash row for [id], or null. A task that comes back over its tombstone merges into it, so this
     * device's reminder state, parent link, and rich time entries survive (§9.2, §9.4: SPEC-3 rule 3, S-IOS-02).
     */
    suspend fun buriedTask(id: String): Task?

    /** True when [id] is in the archive. A remembered id there keeps its archive (SPEC-3 §8 item 2). */
    suspend fun isArchived(id: String): Boolean
}

enum class SyncHealth { OFFLINE, SESSION_EXPIRED, FAILED_ITEMS, STALE_QUEUE, OK }

/** §9.7 health precedence: offline → expired → failed → stale (>1 h) → OK. */
object Health {
    fun evaluate(
        offline: Boolean,
        tokenExpiresAtMs: Long?,
        nowMs: Long,
        failedCount: Int,
        oldestPendingAgeMs: Long?,
    ): SyncHealth = when {
        offline -> SyncHealth.OFFLINE
        tokenExpiresAtMs != null && tokenExpiresAtMs <= nowMs -> SyncHealth.SESSION_EXPIRED
        failedCount > 0 -> SyncHealth.FAILED_ITEMS
        oldestPendingAgeMs != null && oldestPendingAgeMs > 60L * 60 * 1000 -> SyncHealth.STALE_QUEUE
        else -> SyncHealth.OK
    }
}
