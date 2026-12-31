package dev.vinny.gsd

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.preferencesDataStore
import dev.vinny.gsd.prefs.GsdPrefs
import dev.vinny.gsd.prefs.resetOnCorruption
import dev.vinny.gsd.store.ArchiveStore
import dev.vinny.gsd.store.BackupAssembler
import dev.vinny.gsd.store.GsdDatabase
import dev.vinny.gsd.store.ImportApplier
import dev.vinny.gsd.store.SmartViewStore
import dev.vinny.gsd.store.TaskStore
import dev.vinny.gsd.store.TrashStore
import java.time.Clock
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first

private val Context.dataStore by preferencesDataStore(name = "gsd_prefs", corruptionHandler = resetOnCorruption)

/**
 * Manual composition root (spec §3 — no DI framework). One database, one
 * store, one prefs instance, shared everywhere.
 */
class AppContainer(context: Context) {
    val clock: Clock = Clock.systemUTC()

    /**
     * Work for the life of the process: sync, reminders, and a user's import, export, erase, or
     * account change, which a rotation must not cancel midway (review finding 40). A failure there is
     * logged, never fatal: a widget write or a purge that throws must not take the app down. The log
     * names only the exception's class, because a message can carry task text (spec §13.4).
     */
    val appScope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            Log.e("GsdApp", "background work failed: ${error.javaClass.simpleName}")
        },
    )

    /** What that work has to tell the user, shown once by Settings, even after a trip elsewhere. */
    val settingsMessages = dev.vinny.gsd.palette.OneShotRequest<String>()

    /** What the last account deletion or sign-out everywhere has to say. It stays until the next sign-in attempt (spec §8.21). */
    val accountMessage = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)

    val db: GsdDatabase = GsdDatabase.build(context)

    val store: TaskStore = TaskStore(db, clock)

    val archiveStore: ArchiveStore = ArchiveStore(db, clock)

    val trashStore: TrashStore = TrashStore(db, clock)

    val smartViewStore: SmartViewStore = SmartViewStore(db, clock)

    val backupAssembler: BackupAssembler = BackupAssembler(db)

    val importApplier: ImportApplier = ImportApplier(db, store, clock)

    val prefs: GsdPrefs = GsdPrefs(context.dataStore)

    val notificationSettingsStore: dev.vinny.gsd.store.NotificationSettingsStore =
        dev.vinny.gsd.store.NotificationSettingsStore(db, clock)

    val reminderScheduler: dev.vinny.gsd.notifications.ReminderScheduler =
        dev.vinny.gsd.notifications.ReminderScheduler(context.applicationContext)

    val palette: PaletteController = PaletteController()

    val tokenStore: dev.vinny.gsd.auth.CachedTokenStore =
        dev.vinny.gsd.auth.CachedTokenStore(dev.vinny.gsd.auth.KeystoreTokenStore(context.applicationContext))

    val api: dev.vinny.gsd.sync.PocketBaseApi =
        dev.vinny.gsd.sync.PocketBaseApi(BACKEND_URL, { tokenStore.cachedToken() })

    val feedbackApi: dev.vinny.gsd.sync.FeedbackApi = dev.vinny.gsd.sync.FeedbackApi(baseUrl = BACKEND_URL)

    val authManager: dev.vinny.gsd.sync.AuthManager =
        dev.vinny.gsd.sync.AuthManager(api, tokenStore, clock)

    val syncLocal: dev.vinny.gsd.sync.RoomSyncLocalStore = dev.vinny.gsd.sync.RoomSyncLocalStore(
        db = db,
        getEncryptedCursor = { prefs.encryptedCursor() },
        putEncryptedCursor = { prefs.setEncryptedCursor(it) },
    )

    val e2eeKeyStore: dev.vinny.gsd.sync.E2eeKeyStore =
        dev.vinny.gsd.auth.KeystoreE2eeKeyStore(context.applicationContext)

    val e2eePinStore: dev.vinny.gsd.sync.E2eePinStore =
        dev.vinny.gsd.auth.PrefsE2eePinStore(prefs)

    val deviceOwnerAuth: dev.vinny.gsd.sync.DeviceOwnerAuth =
        dev.vinny.gsd.auth.FrameworkDeviceOwnerAuth(context.applicationContext)

    private val e2eeStateFlow = kotlinx.coroutines.flow.MutableStateFlow<dev.vinny.gsd.sync.E2eeState?>(null)

    val e2eeContext: dev.vinny.gsd.sync.SyncE2eeContext = dev.vinny.gsd.sync.SyncE2eeContext(
        remote = api,
        keyStore = e2eeKeyStore,
        pinStore = e2eePinStore,
        onStateEvaluated = { e2eeStateFlow.value = it },
    )

    val e2eeVaultManager: dev.vinny.gsd.sync.E2eeVaultManager = dev.vinny.gsd.sync.E2eeVaultManager(
        remote = api,
        keyStore = e2eeKeyStore,
        pinStore = e2eePinStore,
        deviceIdProvider = { syncLocal.deviceId() },
        ownerIdProvider = { authManager.currentUserId() },
        clock = clock,
        onNewSessionToken = { authManager.replaceToken(it) },
        onPrepareLocalForNewVault = {
            dev.vinny.gsd.sync.prepareLocalForNewVault(syncLocal, clock.instant().toEpochMilli())
        },
    )

    val e2eeController: dev.vinny.gsd.sync.E2eeController = dev.vinny.gsd.sync.E2eeController(
        manager = e2eeVaultManager,
        deviceOwnerAuth = deviceOwnerAuth,
        stateFlow = e2eeStateFlow,
        onUnlockedSync = {
            if (::syncCoordinator.isInitialized) syncCoordinator.onE2eeUnlocked()
        },
    )

    val syncEngine: dev.vinny.gsd.sync.SyncEngine =
        dev.vinny.gsd.sync.SyncEngine(
            api, syncLocal, clock,
            onResurrectFailed = { Log.w("GsdSync", "resurrect on sight failed: ${it.javaClass.simpleName}") },
            e2ee = e2eeContext,
            ownerId = { authManager.currentUserId() },
        )

    val sseClient: dev.vinny.gsd.sync.SseClient =
        dev.vinny.gsd.sync.SseClient(BACKEND_URL, { tokenStore.cachedToken() })

    lateinit var syncCoordinator: dev.vinny.gsd.sync.SyncCoordinator
        private set

    fun startSync(scope: kotlinx.coroutines.CoroutineScope, context: Context) {
        syncCoordinator = dev.vinny.gsd.sync.SyncCoordinator(
            context, syncEngine, authManager, tokenStore, db, syncLocal, sseClient, scope, prefs,
            e2eeContext = e2eeContext,
            e2eeStateFlow = e2eeStateFlow,
        )
        syncCoordinator.lastOwnerId = { prefs.lastOwnerId.first() }
        syncCoordinator.onOwnerConfirmed = { result ->
            prefs.setLastOwner(result.record.id, result.record.email.ifBlank { null })
            prefs.setLastAuthProvider(syncCoordinator.providerFor(result.record.id))
        }
        // Signed in, auto-archive runs only after a pull has landed (parity backlog B-46)
        syncCoordinator.afterCleanSync = { archiveStore.sweepIfEnabled() }
        syncCoordinator.start()
    }

    companion object {
        const val BACKEND_URL = "https://api.vinny.io"
        const val SITE_URL = "https://gsdtaskmanager.com"
        const val PRIVACY_POLICY_URL = "$SITE_URL/privacy/"
        const val SUPPORT_EMAIL = "gsdapp@vinny.dev"
        const val MAKER_URL = "https://vinny.dev/"
    }
}

/** Bridges hardware shortcuts (§6.6) and notification taps to whichever screen hosts them. */
class PaletteController {
    /** Delivered once. A StateFlow would replay the request to every new Matrix composition (§6.4). */
    val openRequests = dev.vinny.gsd.palette.OneShotRequest<Unit>()
    val newTaskRequests = dev.vinny.gsd.palette.OneShotRequest<Unit>()
    val openTaskRequests = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    /** `gsd://quadrant/<id>` and Ctrl+1 to Ctrl+4: the Matrix scrolls to that quadrant (§6.4, §6.6). */
    val quadrantRequests = dev.vinny.gsd.palette.OneShotRequest<dev.vinny.gsd.model.Quadrant>()
    /** "Pick today's top three" at the end of a sweep: the Matrix opens the Today section's suggestions. */
    val todaySuggestionsRequests = dev.vinny.gsd.palette.OneShotRequest<Unit>()
    /** §6.4 deep link held until the nav host consumes it — cold-start safe. */
    val pendingRoute = kotlinx.coroutines.flow.MutableStateFlow<dev.vinny.gsd.nav.GsdRoute?>(null)

    fun requestOpen() {
        openRequests.send(Unit)
    }

    fun requestNewTask() {
        newTaskRequests.send(Unit)
    }

    fun requestOpenTask(taskId: String) {
        openTaskRequests.value = taskId
    }

    fun requestTodaySuggestions() {
        todaySuggestionsRequests.send(Unit)
    }

    fun requestQuadrant(quadrant: dev.vinny.gsd.model.Quadrant) {
        quadrantRequests.send(quadrant)
    }
}
