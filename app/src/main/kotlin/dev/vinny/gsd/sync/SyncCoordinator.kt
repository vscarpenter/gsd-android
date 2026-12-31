package dev.vinny.gsd.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import dev.vinny.gsd.auth.CachedTokenStore
import dev.vinny.gsd.prefs.GsdPrefs
import dev.vinny.gsd.prefs.PendingSignIn
import dev.vinny.gsd.store.GsdDatabase
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The trigger fabric around the SyncEngine (spec §9.5–§9.6): launch,
 * foreground, network-regained, 120 s cadence, 1.5 s debounced mutation push,
 * manual Sync Now — plus the foreground-only SSE stream with reconnect
 * backoff and a full sync after every drop.
 */
@OptIn(FlowPreview::class)
class SyncCoordinator(
    private val context: Context,
    private val engine: SyncEngine,
    private val auth: AuthManager,
    private val tokens: CachedTokenStore,
    private val db: GsdDatabase,
    private val local: SyncLocalStore,
    private val sse: SseClient,
    private val scope: CoroutineScope,
    private val prefs: GsdPrefs,
    /** In noBackupFilesDir, the one place a phone-to-phone transfer never copies (see [ensureOwnDeviceId]). */
    private val deviceMarker: File = File(context.noBackupFilesDir, "device-identity"),
    private val e2eeContext: SyncE2eeContext? = null,
    private val e2eeStateFlow: MutableStateFlow<E2eeState?> = MutableStateFlow(null),
) {
    private val foreground = MutableStateFlow(false)
    private val syncRequests = MutableSharedFlow<Boolean>(extraBufferCapacity = 16)

    val syncing = MutableStateFlow(false)

    /** Counts finished runs. Unlike [syncing], a run this quick can't be conflated away. */
    val finishedRuns = MutableStateFlow(0L)
    private val _signedIn = MutableStateFlow(false)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()
    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired: StateFlow<Boolean> = _sessionExpired.asStateFlow()
    private val _endingSessions = MutableStateFlow(false)

    /** True while the server is asked to end every session. Settings holds its account actions until it answers. */
    val endingSessions: StateFlow<Boolean> = _endingSessions.asStateFlow()
    val pendingCount = db.syncQueueDao().observePendingCount()
    val failedCount = db.syncQueueDao().observeFailedCount()
    val lastResult = MutableStateFlow<SyncResult?>(null)

    fun start() {
        scope.launch {
            ensureOwnDeviceId() // first: sync and realtime only begin once this launch signs in, below
            tokens.warm()
            val userId = auth.currentUserId()
            val previous = lastOwnerId()
            if (userId != null && previous != userId) {
                // The app died before it recorded this owner: the token is saved, the owner is not. The
                // pending sign-in keeps the email, or Settings would show none until the next sign-in (review S3).
                val email = prefs.pendingSignIn.first()?.takeIf { it.id == userId }?.email
                val unfinished = AuthResult(tokens.token().orEmpty(), AuthRecord(userId, email.orEmpty()))
                if (previous != null && local.activeTasks().isNotEmpty()) {
                    // A different account with tasks to decide about. Ask again and stay signed out,
                    // so nothing syncs before the user decides (spec §8.21).
                    switchPrompt.value = unfinished
                    return@launch
                }
                // Nothing to ask: this is the first owner, or no tasks are left. Finish the change before
                // any sync. adopt clears a cursor the old account left behind. Recording the owner matters
                // even for the first one, or a later account switch finds no previous owner and never asks.
                OwnerChange.adopt(local, previous, userId, keepLocalTasks = false, nowMs = System.currentTimeMillis())
                onOwnerConfirmed(unfinished)
            }
            _signedIn.value = userId != null
            if (_signedIn.value) {
                engine.requeueFailed() // launch trigger requeues failed items (spec §9.5)
                requestSync(false)
            }
        }
        scope.launch {
            syncRequests.collect { user ->
                if (!_signedIn.value) return@collect
                syncing.value = true
                try {
                    auth.ensureFreshToken()
                    val session = tokens.token()
                    val result = engine.runSync(user)
                    lastResult.value = result
                    if (result.clean) runAfterCleanSync()
                    if (result.notSignedIn) {
                        // The server rejected the token, or a refresh already cleared it: the session is over
                        // (spec §10.3). Forget the token too, or a restart would sign back in to a dead
                        // session (review S1). Expired first, so whoever sees "signed out" also sees why.
                        val ended = auth.endRefusedSession(session)
                        // Unless the user got there first: signing out everywhere makes the server refuse a
                        // request already out, and a sign-out they chose isn't an expired session. If they
                        // have signed in again since this run started, that session stands.
                        if (ended && _signedIn.value) {
                            e2eeContext?.keyStore?.clear()
                            e2eeStateFlow.value = null
                            _sessionExpired.value = true
                            _signedIn.value = false
                        }
                    }
                } finally {
                    syncing.value = false
                    finishedRuns.value += 1
                }
            }
        }
        scope.launch {
            // 1.5 s debounced push after local mutations (spec §9.6)
            db.syncQueueDao().observePendingCount().debounce(1_500).collect { count ->
                if (count > 0) requestSync(false)
            }
        }
        scope.launch {
            // 120 s cadence safety net while active (spec §9.6)
            foreground.collectLatest { active ->
                while (active && scope.isActive) {
                    delay(120_000)
                    requestSync(false)
                }
            }
        }
        scope.launch {
            // SSE runs foreground-only; stops quietly when E2EE pauses sync; switches collection between
            // `tasks` (plaintext) and `encrypted_tasks` (active E2EE); every drop → full sync + backoff reconnect.
            combine(foreground, _signedIn, e2eeStateFlow) { fg, si, e2ee ->
                Triple(fg, si, e2ee)
            }.collectLatest { (fg, si, e2ee) ->
                if (!fg || !si) return@collectLatest
                if (e2ee != null && e2ee.pausesSync) return@collectLatest
                val encryptedMode = e2ee is E2eeState.Active
                var backoffMs = 1_000L
                while (scope.isActive) {
                    val healthy = try {
                        if (encryptedMode) {
                            sse.runEncrypted { event -> applyEncryptedRealtime(event) }
                        } else {
                            sse.run { event -> applyRealtime(event) }
                        }
                        true
                    } catch (_: Exception) {
                        false
                    }
                    if (healthy) backoffMs = 1_000L
                    requestSync(false)
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000)
                }
            }
        }
        context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch {
                        if (_signedIn.value) {
                            engine.requeueFailed()
                            requestSync(false)
                        }
                    }
                }
            },
        )
    }

    fun onForeground() {
        foreground.value = true
        scope.launch {
            if (_signedIn.value) {
                engine.requeueFailed()
                requestSync(false)
            }
        }
    }

    fun onBackground() {
        foreground.value = false
    }

    fun requestSync(user: Boolean) {
        if (user) scope.launch { engine.requeueFailed() } // manual sync requeues (spec §9.5)
        syncRequests.tryEmit(user)
    }

    /** Called immediately after E2EE unlock/enable/rotate/reset so queued local edits upload right away. */
    suspend fun onE2eeUnlocked() {
        engine.requeueFailed()
        syncRequests.tryEmit(true)
    }

    /**
     * The session is checked on arrival and again before each write, since the reads in between
     * suspend and a sign-out can land there (sprint backlog AND-RT-FENCE). The rules live in
     * `:core:sync` so the wiring has JVM tests.
     */
    private suspend fun applyRealtime(event: SseClient.TaskEvent) {
        val ownUser = auth.currentUserId() ?: return
        applyRealtimeEvent(local, event.action, event.record, ownUser, java.time.Instant.now()) {
            auth.currentUserId() == ownUser
        }
    }

    private suspend fun applyEncryptedRealtime(event: SseClient.EncryptedTaskEvent) {
        val ownUser = auth.currentUserId() ?: return
        val rec = event.record
        if (event.action == "delete") {
            val synthetic = WireTask(
                id = rec.id,
                taskId = rec.taskId,
                owner = rec.owner,
                deviceId = rec.deviceId,
                clientUpdatedAt = rec.clientUpdatedAt,
            )
            applyRealtimeEvent(local, event.action, synthetic, ownUser, java.time.Instant.now()) {
                auth.currentUserId() == ownUser
            }
            return
        }
        val storedKey = e2eeContext?.keyStore?.load(ownUser) ?: run {
            requestSync(false)
            return
        }
        val wire = try {
            E2eeWireMapper.decrypt(rec, storedKey.dekBytes())
        } catch (_: Exception) {
            // Concurrent rotation or key mismatch: drop event and let runSync refresh vault state.
            requestSync(false)
            return
        }
        applyRealtimeEvent(local, event.action, wire, ownUser, java.time.Instant.now()) {
            auth.currentUserId() == ownUser
        }
    }

    /**
     * Gives this install its own device id before anything reads it (spec §9.8). Without the marker,
     * the data is new or came from another phone, which keeps the old id. Sharing it, each phone
     * dropped the other's realtime events as echoes until the next pull (review finding 42).
     */
    private suspend fun ensureOwnDeviceId() {
        if (deviceMarker.exists()) return
        db.syncMetadataDao().get()?.let { row ->
            db.syncMetadataDao().upsert(row.copy(deviceId = UUID.randomUUID().toString()))
        }
        deviceMarker.parentFile?.mkdirs()
        deviceMarker.createNewFile()
    }

    /** Set when a sign-in resolves to a different owner with local tasks present (spec §8.21). */
    val switchPrompt = MutableStateFlow<AuthResult?>(null)

    var lastOwnerId: suspend () -> String? = { null }
    var onOwnerConfirmed: suspend (AuthResult) -> Unit = {}

    /**
     * Work that must see data at least as fresh as the server. Signed in, the auto-archive sweep runs
     * here rather than on its own schedule: archiving deletes the server copy, so sweeping a stale
     * local copy could delete a task another device reopened (parity backlog B-46).
     */
    var afterCleanSync: suspend () -> Unit = {}

    /** A failure here is logged and never ends the loop that runs every later sync. */
    private suspend fun runAfterCleanSync() {
        try {
            afterCleanSync()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("GsdSync", "after-sync work failed: ${error.javaClass.simpleName}")
        }
    }

    suspend fun completeOAuthCallback(uri: String): AuthResult {
        val result = auth.completeOAuth(uri)
        // Saved before the decision, so a prompt rebuilt after a restart still knows the email and provider
        prefs.setPendingSignIn(PendingSignIn(result.record.id, result.record.email.ifBlank { null }, auth.lastProvider))
        val previous = lastOwnerId()
        val hasLocalTasks = local.activeTasks().isNotEmpty()
        if (previous != null && previous != result.record.id && hasLocalTasks) {
            switchPrompt.value = result // decision deferred to the UI
        } else {
            confirmOwner(result, eraseLocalFirst = false)
        }
        return result
    }

    /**
     * "Keep my tasks" or "Start fresh" (§8.21). A different owner clears the pull cursor, and
     * kept tasks are seeded into the queue once so reconciliation protects them until they upload.
     * The new owner is recorded last, so [start] can tell when the app died partway. With tasks
     * left it raises the prompt again. With none left it finishes the change itself. Queued deletes
     * are dropped first: a delete made while signed out stays local (parity backlog B-56), and the ids
     * of the Trash and Replace deletes among them are remembered so the next listing brings the server
     * copies back (§9.4, resurrect on sight).
     */
    suspend fun confirmOwner(result: AuthResult, eraseLocalFirst: Boolean) {
        val previous = lastOwnerId()
        if (eraseLocalFirst) dev.vinny.gsd.store.LocalErase.eraseAll(db)
        // The store queues every mutation whatever the sign-in state, since the queue is also how a first
        // sign-in uploads local tasks. These rows would otherwise delete on the server after this sign-in,
        // a Replace import's included. Creates and edits still upload. A task created and then trashed while signed
        // out is not uploaded, because the push drops its row (F4). One replaced away isn't either, because Replace
        // cleared its rows. An edit to a task already on the server, then trashed, still uploads once
        // resurrect-on-sight brings it back. An edit to one that Replace then removed doesn't, since Replace cleared
        // it (spec §9.5). A Trash or Replace delete's task comes back when the account lists it (spec §9.4); an
        // archive's delete carries the archived task and the archive stands.
        val queue = db.syncQueueDao().pending() + db.syncQueueDao().failed()
        local.rememberResurrectOnSight(
            queue.filter { it.operation == dev.vinny.gsd.store.SyncOp.DELETE && it.payloadJson == null }
                .map { it.taskId }.toSet(),
        )
        db.syncQueueDao().deleteByOperation(dev.vinny.gsd.store.SyncOp.DELETE)
        OwnerChange.adopt(
            local, previous, result.record.id,
            keepLocalTasks = !eraseLocalFirst, nowMs = System.currentTimeMillis(),
        )
        onOwnerConfirmed(result)
        prefs.clearPendingSignIn()
        switchPrompt.value = null
        _sessionExpired.value = false
        _signedIn.value = true
        requestSync(true)
    }

    /**
     * The provider of [userId]'s sign-in. Held in memory until a restart, and in the pending sign-in
     * after one, so an owner confirmed on a rebuilt prompt still gets the right account note.
     */
    suspend fun providerFor(userId: String): String? =
        auth.lastProvider ?: prefs.pendingSignIn.first()?.takeIf { it.id == userId }?.provider

    /** Cancel on the switch prompt signs back out (spec §8.21). */
    suspend fun cancelSwitch() {
        switchPrompt.value = null
        signOut()
    }

    suspend fun signOut() {
        e2eeContext?.keyStore?.clear()
        e2eeStateFlow.value = null
        auth.signOut()
        _signedIn.value = false
    }

    /**
     * Throws, and stays signed in, when the server can't confirm that the other sessions ended (spec §10.3).
     * Null when this session had already ended, so there was nothing to send.
     */
    suspend fun signOutEverywhere(): SessionsEnded? {
        _endingSessions.value = true
        try {
            val ended = try {
                auth.signOutEverywhere()
            } catch (_: AuthManager.NotSignedIn) {
                null
            }
            e2eeContext?.keyStore?.clear()
            e2eeStateFlow.value = null
            _signedIn.value = false
            _sessionExpired.value = false // a run the server refused before this answer arrived may have set it
            return ended
        } finally {
            _endingSessions.value = false
        }
    }

    /**
     * Erase every remote record (spec §9.8): fresh index, DELETE each with the
     * ~100 ms throttle, clear the queue only after ALL deletes succeed. A dead
     * session throws so callers refuse to wipe local data on a false success.
     * That includes a token the server refuses long before it expires: its listing
     * is empty, so [RemoteEraser] asks the server whose token it is before it deletes.
     */
    suspend fun eraseRemote(remote: SyncRemote) {
        if (!_signedIn.value) return // signed-out is a silent no-op
        auth.ensureFreshToken()
        val owner = auth.currentUserId() ?: throw PocketBaseApi.Unauthorized(401)
        RemoteEraser(remote, e2ee = e2eeContext).erase(owner)
        db.syncQueueDao().clear()
    }

    /**
     * §8.4/§8.21 order: server route first, bounded fallback, then the token.
     * Never throws: a missing user id, a failed token refresh, or any failure inside
     * [AccountDeleter.delete] means nothing changed, so it reports [DeleteAccountOutcome.ListingFailed]
     * rather than letting the caller mistake a pre-flight failure for a completed erase.
     */
    suspend fun deleteAccount(remote: SyncRemote, account: AccountRemote, eraseLocal: Boolean): DeleteAccountOutcome {
        val userId = auth.currentUserId() ?: return DeleteAccountOutcome.ListingFailed
        val outcome = try {
            auth.ensureFreshToken()
            AccountDeleter(remote, account).delete(userId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return DeleteAccountOutcome.ListingFailed
        }
        if (outcome != DeleteAccountOutcome.Deleted) return outcome
        db.syncQueueDao().clear()
        e2eeContext?.keyStore?.clear()
        e2eeStateFlow.value = null
        auth.signOut()
        _signedIn.value = false
        if (eraseLocal) {
            try {
                dev.vinny.gsd.store.LocalErase.eraseAll(db)
                prefs.clearFeedbackDraft()
                prefs.clearSweepState()
                e2eeContext?.pinStore?.clear()
                local.clearEncryptedCursor()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return DeleteAccountOutcome.LocalEraseIncomplete
            }
        }
        return outcome
    }
}
