package dev.vinny.gsd.store

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.vinny.gsd.model.ArchivedTask
import dev.vinny.gsd.model.BackupAppPreferences
import dev.vinny.gsd.model.BackupArchiveSettings
import dev.vinny.gsd.model.BackupEnvelope
import dev.vinny.gsd.model.BackupImport
import dev.vinny.gsd.model.BackupNotificationSettings
import dev.vinny.gsd.model.DeletedTask
import dev.vinny.gsd.model.FilterCriteria
import dev.vinny.gsd.model.Interchange
import dev.vinny.gsd.model.SmartView
import dev.vinny.gsd.model.Task
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Round-trips the seven-store backup envelope through [BackupAssembler] and
 * [ImportApplier] (P§2.1/§2.2): export shape, replace-mode present-empty vs
 * absent-key semantics, merge-mode skip-on-collision, the singleton
 * merge-never-adopts rule, sync-queue silence for the six non-task stores,
 * and the one-store-per-id invariant.
 */
@RunWith(AndroidJUnit4::class)
class BackupRoundTripTest {
    private val fixed = Clock.fixed(Instant.parse("2026-08-29T12:00:00.000Z"), ZoneOffset.UTC)
    private lateinit var db: GsdDatabase
    private lateinit var taskStore: TaskStore
    private lateinit var archiveStore: ArchiveStore
    private lateinit var smartViewStore: SmartViewStore
    private lateinit var assembler: BackupAssembler
    private lateinit var applier: ImportApplier

    @Before
    fun setUp() {
        db = GsdDatabase.buildInMemory(ApplicationProvider.getApplicationContext())
        taskStore = TaskStore(db, fixed)
        archiveStore = ArchiveStore(db, fixed)
        smartViewStore = SmartViewStore(db, fixed)
        assembler = BackupAssembler(db)
        applier = ImportApplier(db, taskStore, fixed)
    }

    @After
    fun tearDown() = db.close()

    private fun draft(id: String, title: String = "t") =
        Task(id = id, title = title, urgent = false, important = false,
            createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)

    @Test
    fun assemble_exportsCustomViewsOnly_andAllSingletons() = runTest {
        smartViewStore.seedBuiltInsIfEmpty()
        smartViewStore.create("Custom", "star", FilterCriteria())

        db.notificationSettingsDao().upsert(NotificationSettingsEntity(updatedAt = fixed.millis()))
        db.archiveSettingsDao().upsert(ArchiveSettingsEntity(enabled = true, archiveAfterDays = 45))
        db.appPreferencesDao().upsert(AppPreferencesEntity(pinnedSmartViewIdsJson = "[]"))

        val archived = taskStore.add(draft("archived-001", "archived"))
        taskStore.setCompleted(archived.id, true)
        archiveStore.archive(archived.id)

        val trashed = taskStore.add(draft("trashed-001", "trashed"))
        taskStore.delete(trashed.id)

        taskStore.add(draft("active-0001", "a1"))
        taskStore.add(draft("active-0002", "a2"))

        val envelope = assembler.assemble()

        assertEquals(2, envelope.tasks.size)
        assertEquals(1, envelope.archivedTasks!!.size)
        assertEquals(1, envelope.deletedTasks!!.size)
        assertEquals(1, envelope.smartViews!!.size) // built-ins excluded
        assertNotNull(envelope.notificationSettings)
        assertNotNull(envelope.archiveSettings)
        assertNotNull(envelope.appPreferences)
    }

    @Test
    fun replaceMode_presentEmptyArrayClearsStore_absentKeyLeavesIt() = runTest {
        val archived = taskStore.add(draft("archive-r001", "r"))
        taskStore.setCompleted(archived.id, true)
        archiveStore.archive(archived.id)
        assertEquals(1, db.archivedTaskDao().allIds().size)

        applier.apply(
            BackupImport(BackupEnvelope(tasks = emptyList(), archivedTasks = emptyList()), "2.1.0", 0),
            ImportMode.REPLACE,
        )
        assertTrue(db.archivedTaskDao().allIds().isEmpty())

        val reseeded = taskStore.add(draft("archive-r002", "r2"))
        taskStore.setCompleted(reseeded.id, true)
        archiveStore.archive(reseeded.id)
        assertEquals(1, db.archivedTaskDao().allIds().size)

        applier.apply(
            BackupImport(BackupEnvelope(tasks = emptyList(), archivedTasks = null), "2.1.0", 0),
            ImportMode.REPLACE,
        )
        assertEquals(1, db.archivedTaskDao().allIds().size)
    }

    @Test
    fun mergeMode_existingArchiveRowWinsOnCollision() = runTest {
        val local = taskStore.add(draft("collide-a01", "local"))
        taskStore.setCompleted(local.id, true)
        archiveStore.archive(local.id)

        val imported = ArchivedTask(task = draft(local.id, "imported"), archivedAt = fixed.instant())
        applier.apply(
            BackupImport(BackupEnvelope(tasks = emptyList(), archivedTasks = listOf(imported)), "2.1.0", 0),
            ImportMode.MERGE,
        )

        assertEquals("local", db.archivedTaskDao().byId(local.id)?.title)
    }

    @Test
    fun mergeMode_neverAdoptsSingletons() = runTest {
        db.notificationSettingsDao().upsert(
            NotificationSettingsEntity(
                enabled = true, defaultReminder = 15, soundEnabled = true,
                quietHoursStart = null, quietHoursEnd = null, permissionAsked = false,
                updatedAt = 1_000L,
            ),
        )
        val imported = BackupNotificationSettings(
            enabled = false, defaultReminder = 45, soundEnabled = false,
            quietHoursStart = "22:00", quietHoursEnd = "07:00",
            permissionAsked = true, updatedAt = fixed.instant(),
        )

        applier.apply(
            BackupImport(BackupEnvelope(tasks = emptyList(), notificationSettings = imported), "2.1.0", 0),
            ImportMode.MERGE,
        )
        assertEquals(15, db.notificationSettingsDao().get()?.defaultReminder)

        applier.apply(
            BackupImport(BackupEnvelope(tasks = emptyList(), notificationSettings = imported), "2.1.0", 0),
            ImportMode.REPLACE,
        )
        assertEquals(45, db.notificationSettingsDao().get()?.defaultReminder)
    }

    @Test
    fun importedTombstoneStoresEnqueueNothing() = runTest {
        taskStore.add(draft("prior-00001", "keep"))
        val queuedBefore = db.syncQueueDao().pending().size

        val envelope = BackupEnvelope(
            tasks = emptyList(),
            archivedTasks = listOf(ArchivedTask(draft("tomb-arch01", "a"), fixed.instant())),
            deletedTasks = listOf(DeletedTask(draft("tomb-del001", "d"), fixed.instant())),
            smartViews = listOf(
                SmartView(
                    id = "custom-view1", name = "Custom", icon = "star",
                    criteria = FilterCriteria(), isBuiltIn = false,
                    createdAt = fixed.instant(), updatedAt = fixed.instant(),
                ),
            ),
            notificationSettings = BackupNotificationSettings(
                enabled = true, defaultReminder = 20, soundEnabled = true,
                quietHoursStart = null, quietHoursEnd = null, permissionAsked = false,
                updatedAt = fixed.instant(),
            ),
            archiveSettings = BackupArchiveSettings(enabled = true, archiveAfterDays = 60),
            appPreferences = BackupAppPreferences(pinnedSmartViewIds = emptyList()),
        )

        applier.apply(BackupImport(envelope, "2.1.0", 0), ImportMode.MERGE)

        assertEquals(queuedBefore, db.syncQueueDao().pending().size)
    }

    @Test
    fun anIdNeverLandsInTwoStores() = runTest {
        val envelope = BackupEnvelope(
            tasks = listOf(draft("shared-id01", "active")),
            archivedTasks = listOf(ArchivedTask(draft("shared-id01", "archived"), fixed.instant())),
        )
        applier.apply(BackupImport(envelope, "2.1.0", 0), ImportMode.MERGE)

        assertNotNull(taskStore.get("shared-id01"))
        assertNull(db.archivedTaskDao().byId("shared-id01"))
    }

    @Test
    fun importSweepsLocalTombstonesForIdsThatBecomeActive_mergeMode() = runTest {
        // Seed a local trash row and a local archive row.
        val trashed = taskStore.add(draft("trash-id001", "local-trashed"))
        taskStore.delete(trashed.id)
        val archived = taskStore.add(draft("arch-id0001", "local-archived"))
        taskStore.setCompleted(archived.id, true)
        archiveStore.archive(archived.id)
        assertNotNull(db.deletedTaskDao().byId("trash-id001"))
        assertNotNull(db.archivedTaskDao().byId("arch-id0001"))

        val envelope = BackupEnvelope(
            tasks = listOf(draft("trash-id001", "now-active-1"), draft("arch-id0001", "now-active-2")),
        )
        applier.apply(BackupImport(envelope, "2.1.0", 0), ImportMode.MERGE)

        assertNotNull(taskStore.get("trash-id001"))
        assertNotNull(taskStore.get("arch-id0001"))
        assertNull(db.deletedTaskDao().byId("trash-id001"))
        assertNull(db.archivedTaskDao().byId("arch-id0001"))
    }

    @Test
    fun importSweepsLocalTombstonesForIdsThatBecomeActive_replaceModeV1Envelope() = runTest {
        // Seed a local trash row and a local archive row (different ids from the merge-mode test).
        val trashed = taskStore.add(draft("trash-id002", "local-trashed"))
        taskStore.delete(trashed.id)
        val archived = taskStore.add(draft("arch-id0002", "local-archived"))
        taskStore.setCompleted(archived.id, true)
        archiveStore.archive(archived.id)
        assertNotNull(db.deletedTaskDao().byId("trash-id002"))
        assertNotNull(db.archivedTaskDao().byId("arch-id0002"))

        // A v1-style envelope: only a tasks array, no tombstone keys at all.
        val envelope = BackupEnvelope(
            tasks = listOf(draft("trash-id002", "now-active-1"), draft("arch-id0002", "now-active-2")),
        )
        applier.apply(BackupImport(envelope, "1", 0), ImportMode.REPLACE)

        assertNotNull(taskStore.get("trash-id002"))
        assertNotNull(taskStore.get("arch-id0002"))
        assertNull(db.deletedTaskDao().byId("trash-id002"))
        assertNull(db.archivedTaskDao().byId("arch-id0002"))
    }

    @Test
    fun importAdmitsOneHundredNewViewsAndSkipsTheRest_overwriteAtCapIsFree() = runTest {
        val t0 = Instant.parse("2026-07-19T12:00:00.000Z")
        fun view(id: String, name: String = id) =
            SmartView(id, name, "bolt", FilterCriteria(), false, t0, t0)
        // seed one existing custom view so an overwrite can be observed
        db.smartViewDao().upsert(view("existing", "Old name").toEntity())
        val incoming = (1..100).map { view("new$it") } + view("existing", "New name") + view("new101")
        val summary = applier.apply(BackupImport(BackupEnvelope(tasks = emptyList(), smartViews = incoming), "2.1.0", 0), ImportMode.MERGE)
        val stored = db.smartViewDao().observeAll().first().filter { !it.isBuiltIn }
        assertEquals(101, stored.size)                          // existing + 100 new
        assertEquals("New name", stored.first { it.id == "existing" }.name)
        assertNull(stored.firstOrNull { it.id == "new101" })   // the 101st new id is skipped
        assertEquals(1, summary.skipped)
    }

    /** Review finding 39: one task over a local limit aborted the merge part way through. */
    @Test
    fun mergeMode_skipsATaskOverTheLimitAndImportsTheRest() = runTest {
        val envelope = BackupEnvelope(
            tasks = listOf(draft("fits-a00001", "fine"), draft("too-long001", "x".repeat(81)), draft("fits-b00001", "also fine")),
        )

        val summary = applier.apply(BackupImport(envelope, "2.1.0", 0), ImportMode.MERGE)

        assertEquals(ImportSummary(imported = 2, skipped = 1), summary)
        assertEquals(setOf("fine", "also fine"), taskStore.observeTasks().first().map { it.title }.toSet())
    }

    @Test
    fun replaceMode_skipsATaskOverTheLimitAndImportsTheRest() = runTest {
        taskStore.add(draft("old-task001", "old"))
        val envelope = BackupEnvelope(tasks = listOf(draft("fits-a00001", "fine"), draft("too-long001", "x".repeat(81))))

        val summary = applier.apply(BackupImport(envelope, "2.1.0", 0), ImportMode.REPLACE)

        assertEquals(ImportSummary(imported = 1, skipped = 1), summary)
        assertEquals(listOf("fine"), taskStore.observeTasks().first().map { it.title })
    }

    private suspend fun queuedFor(taskId: String): List<SyncQueueEntity> =
        (db.syncQueueDao().pending() + db.syncQueueDao().failed()).filter { it.taskId == taskId }

    /**
     * A task the backup lists but this build skips is not left out of the backup. Replace used to delete this
     * device's copy and queue a server delete, which removed the task from every device. The user's own backup
     * can carry one: iOS counts title characters, Android counts UTF-16 units, and pull stores the task as is
     * (`SyncedTaskOverLimitTest`). The rule itself is pinned in the JVM suite (`ReplacePlan`, `InterchangeTest`).
     */
    @Test
    fun replaceMode_keepsAnExistingTaskTheBackupListsButSkips() = runTest {
        val legalOnIos = draft("ios-title01", "x".repeat(79) + "👍") // 80 characters on iOS, 81 UTF-16 units here
        db.taskDao().upsert(legalOnIos.toEntity()) // lands the way a pulled task does, with no validation
        taskStore.setCompleted(legalOnIos.id, true) // a local write still waiting to sync
        val leftOut = taskStore.add(draft("left-out001", "left out"))
        val rowBefore = db.taskDao().byId(legalOnIos.id)
        val queuedBefore = queuedFor(legalOnIos.id)
        val envelope = BackupEnvelope(tasks = listOf(draft("fits-a00001", "fine"), legalOnIos))

        val summary = applier.apply(BackupImport(envelope, "2.1.0", 0), ImportMode.REPLACE)

        assertEquals(ImportSummary(imported = 1, skipped = 1), summary)
        assertNotNull(rowBefore)
        assertEquals(rowBefore, db.taskDao().byId(legalOnIos.id))
        assertEquals(listOf(SyncOp.UPDATE), queuedBefore.map { it.operation })
        assertEquals(queuedBefore, queuedFor(legalOnIos.id))
        // a task the backup leaves out is still deleted, and its tombstone replaces its queued create
        assertNull(taskStore.get(leftOut.id))
        assertEquals(listOf(SyncOp.DELETE), queuedFor(leftOut.id).map { it.operation })
    }

    /** A row that doesn't decode names its task by id alone, and Replace keeps this device's copy (spec §8.16). */
    @Test
    fun replaceMode_keepsAnExistingTaskWhoseBackupRowDoesNotDecode() = runTest {
        val kept = taskStore.add(draft("undecoded01", "kept"))
        val rowBefore = db.taskDao().byId(kept.id)
        val queuedBefore = queuedFor(kept.id)
        val envelope = BackupEnvelope(tasks = listOf(draft("fits-a00001", "fine")))

        val summary = applier.apply(
            BackupImport(envelope, "2.2.0", skipped = 1, skippedTaskIds = setOf(kept.id)),
            ImportMode.REPLACE,
        )

        assertEquals(ImportSummary(imported = 1, skipped = 1), summary)
        assertNotNull(rowBefore)
        assertEquals(rowBefore, db.taskDao().byId(kept.id))
        assertEquals(queuedBefore, queuedFor(kept.id))
    }

    /**
     * A skipped task's only copy can sit in the archive or the Trash. The archive is local only, and archiving
     * deleted the server record, so a Replace that cleared it there erased the task everywhere.
     */
    @Test
    fun replaceMode_keepsASkippedTasksArchivedCopy() = runTest {
        val skipped = draft("ios-title01", "x".repeat(79) + "👍")
        db.archivedTaskDao().upsert(skipped.toEntity().toArchived(archivedAt = 1_000))
        db.archivedTaskDao().upsert(draft("left-out001").toEntity().toArchived(archivedAt = 1_000))
        val envelope = BackupEnvelope(tasks = listOf(draft("fits-a00001", "fine"), skipped), archivedTasks = emptyList())

        applier.apply(BackupImport(envelope, "2.2.0", 0), ImportMode.REPLACE)

        assertNotNull(db.archivedTaskDao().byId(skipped.id))
        assertNull(db.archivedTaskDao().byId("left-out001")) // Replace still clears what the backup leaves out
    }

    @Test
    fun replaceMode_keepsASkippedTasksTrashCopy() = runTest {
        val skipped = draft("ios-title01", "x".repeat(79) + "👍")
        db.deletedTaskDao().upsert(skipped.toEntity().toDeleted(deletedAt = 1_000))
        db.deletedTaskDao().upsert(draft("left-out001").toEntity().toDeleted(deletedAt = 1_000))
        val envelope = BackupEnvelope(tasks = listOf(draft("fits-a00001", "fine"), skipped), deletedTasks = emptyList())

        applier.apply(BackupImport(envelope, "2.2.0", 0), ImportMode.REPLACE)

        assertNotNull(db.deletedTaskDao().byId(skipped.id))
        assertNull(db.deletedTaskDao().byId("left-out001"))
    }

    /** An archived row that doesn't decode names its task too, wherever this device keeps its copy. */
    @Test
    fun replaceMode_keepsATaskTheBackupListsOnlyAsAnArchivedRowThatDoesNotDecode() = runTest {
        val live = taskStore.add(draft("archived-row1", "live here"))
        db.archivedTaskDao().upsert(draft("archived-row2", "archived here").toEntity().toArchived(archivedAt = 1_000))
        val raw = """{"version":"2.2.0","tasks":[{"id":"fits-a00001","title":"fine","urgent":false,"important":false,
            "createdAt":"2026-06-15T08:30:00.500Z","updatedAt":"2026-06-15T08:30:00.500Z"}],"archivedTasks":[
            {"id":"archived-row1","title":42},{"id":"archived-row2","title":42}]}"""

        applier.apply(Interchange.parse(raw), ImportMode.REPLACE)

        assertNotNull(taskStore.get(live.id))
        assertTrue(queuedFor(live.id).none { it.operation == SyncOp.DELETE })
        assertNotNull(db.archivedTaskDao().byId("archived-row2"))
    }

    /**
     * A file whose task rows are all skipped isn't a backup this app can restore, such as another app's export.
     * Replace imported nothing from it and still deleted every task it didn't name, here and on the server.
     * It's refused before the first write (spec §8.16).
     */
    @Test
    fun replaceMode_refusesAFileWhoseRowsAllFailToDecode() = runTest {
        val named = taskStore.add(draft("named-000001", "named"))
        val unnamed = taskStore.add(draft("unnamed-0001", "unnamed"))
        db.archivedTaskDao().upsert(draft("archived-0001").toEntity().toArchived(archivedAt = 1_000))
        val queueBefore = db.syncQueueDao().pending()
        val raw = """{"version":"2.2.0","tasks":[{"id":"named-000001","title":42},{"name":"not a task"}],
            "archivedTasks":[],"archiveSettings":{"enabled":true,"archiveAfterDays":7}}"""
        val archiveSettingsBefore = db.archiveSettingsDao().get()

        assertFailsWith<Interchange.NotABackup> { applier.apply(Interchange.parse(raw), ImportMode.REPLACE) }

        assertNotNull(taskStore.get(named.id))
        assertNotNull(taskStore.get(unnamed.id))
        assertNotNull(db.archivedTaskDao().byId("archived-0001"))
        assertEquals(queueBefore, db.syncQueueDao().pending())
        assertEquals(archiveSettingsBefore, db.archiveSettingsDao().get()) // its settings aren't adopted either
    }

    /** The applier skips a row over a local limit after the parse, and those count the same way. */
    @Test
    fun replaceMode_refusesAFileWhoseRowsAreAllOverALocalLimit() = runTest {
        val tooLong = draft("ios-title01", "x".repeat(79) + "👍")
        db.taskDao().upsert(tooLong.toEntity())
        val unnamed = taskStore.add(draft("unnamed-0001", "unnamed"))

        assertFailsWith<Interchange.NotABackup> {
            applier.apply(BackupImport(BackupEnvelope(tasks = listOf(tooLong)), "2.2.0", 0), ImportMode.REPLACE)
        }

        assertNotNull(db.taskDao().byId(tooLong.id))
        assertNotNull(taskStore.get(unnamed.id))
        assertTrue(queuedFor(unnamed.id).none { it.operation == SyncOp.DELETE })
    }

    /** One readable row in any of the three arrays makes the file a backup. */
    @Test
    fun replaceMode_stillTakesAFileWhoseOnlyReadableRowIsArchived() = runTest {
        val leftOut = taskStore.add(draft("left-out001", "left out"))
        val kept = taskStore.add(draft("undecoded01", "kept"))
        val envelope = BackupEnvelope(
            tasks = emptyList(),
            archivedTasks = listOf(ArchivedTask(draft("archived-ok01", "from backup"), Instant.EPOCH)),
        )

        applier.apply(
            BackupImport(envelope, "2.2.0", skipped = 1, skippedTaskIds = setOf(kept.id), skippedTaskRows = 1),
            ImportMode.REPLACE,
        )

        assertNotNull(db.archivedTaskDao().byId("archived-ok01"))
        assertNotNull(taskStore.get(kept.id))
        assertNull(taskStore.get(leftOut.id))
    }

    @Test
    fun replaceMode_stillTakesAFileWhoseOnlyReadableRowIsTrashed() = runTest {
        val leftOut = taskStore.add(draft("left-out001", "left out"))
        val envelope = BackupEnvelope(
            tasks = emptyList(),
            deletedTasks = listOf(DeletedTask(draft("trashed-ok01", "from backup"), Instant.EPOCH)),
        )

        applier.apply(BackupImport(envelope, "2.2.0", skipped = 1, skippedTaskRows = 1), ImportMode.REPLACE)

        assertNotNull(db.deletedTaskDao().byId("trashed-ok01"))
        assertNull(taskStore.get(leftOut.id))
    }

    /**
     * The file lists one task twice: a live row that doesn't decode, and a readable archived row. This device's
     * live copy is kept, so the archived row has nowhere to land and nothing is imported. Replace used to go
     * on and delete every other task.
     */
    @Test
    fun replaceMode_isRefusedWhenItsOnlyReadableRowNamesASkippedTask() = runTest {
        val twice = taskStore.add(draft("twice-000001", "live here"))
        val other = taskStore.add(draft("other-000001", "live here"))
        val envelope = BackupEnvelope(
            tasks = emptyList(),
            archivedTasks = listOf(ArchivedTask(draft("twice-000001", "from backup"), Instant.EPOCH)),
        )

        assertFailsWith<Interchange.NotABackup> {
            applier.apply(
                BackupImport(envelope, "2.2.0", skipped = 1, skippedTaskIds = setOf(twice.id), skippedTaskRows = 1),
                ImportMode.REPLACE,
            )
        }

        assertNotNull(taskStore.get(twice.id))
        assertNotNull(taskStore.get(other.id))
        assertNull(db.archivedTaskDao().byId(twice.id))
        assertTrue(queuedFor(other.id).none { it.operation == SyncOp.DELETE })
    }

    /** A file that lists no rows is a backup of nothing, and Replace still clears the device. */
    @Test
    fun replaceMode_stillTakesABackupOfNothing() = runTest {
        val gone = taskStore.add(draft("gone-000001", "gone"))

        val summary = applier.apply(Interchange.parse("""{"version":"2.2.0","tasks":[]}"""), ImportMode.REPLACE)

        assertEquals(ImportSummary(imported = 0, skipped = 0), summary)
        assertNull(taskStore.get(gone.id))
    }

    /** A skipped smart view isn't a task row, so it doesn't make a backup of nothing unreadable. */
    @Test
    fun replaceMode_aSkippedSmartViewDoesNotRefuseABackupOfNothing() = runTest {
        val gone = taskStore.add(draft("gone-000001", "gone"))
        val raw = """{"version":"2.2.0","tasks":[],"smartViews":[{"id":"x"}]}"""

        val summary = applier.apply(Interchange.parse(raw), ImportMode.REPLACE)

        assertEquals(ImportSummary(imported = 0, skipped = 1), summary)
        assertNull(taskStore.get(gone.id))
    }

    /** Merge deletes nothing, so it still reports the rows it skipped. */
    @Test
    fun mergeMode_stillReportsAFileWhoseRowsAreAllSkipped() = runTest {
        val kept = taskStore.add(draft("kept-000001", "kept"))
        val raw = """{"version":"2.2.0","tasks":[{"id":"x","title":42},{"name":"not a task"}]}"""

        val summary = applier.apply(Interchange.parse(raw), ImportMode.MERGE)

        assertEquals(ImportSummary(imported = 0, skipped = 2), summary)
        assertNotNull(taskStore.get(kept.id))
    }

    /**
     * Spec name: `a backup with no offset imports with the default`. Merge keeps this device's settings, so it
     * resolves with this device's default. Replace adopts the backup's settings in the same transaction, so a
     * task resolves with the default this device has once the import lands.
     */
    @Test
    fun aBackupWithNoOffsetImportsWithTheDefault() = runTest {
        db.notificationSettingsDao().upsert(
            NotificationSettingsEntity(
                enabled = true, defaultReminder = 30, soundEnabled = true,
                quietHoursStart = null, quietHoursEnd = null, permissionAsked = false, updatedAt = 1_000L,
            ),
        )
        val backupSettings = BackupNotificationSettings(
            enabled = true, defaultReminder = 60, soundEnabled = true,
            quietHoursStart = null, quietHoursEnd = null, permissionAsked = false, updatedAt = fixed.instant(),
        )
        val withSettings = BackupEnvelope(tasks = listOf(draft("no-offset01")), notificationSettings = backupSettings)

        applier.apply(BackupImport(withSettings, "2.1.0", 0), ImportMode.MERGE)
        assertEquals(30, taskStore.get("no-offset01")?.notifyBefore)

        applier.apply(BackupImport(BackupEnvelope(tasks = listOf(draft("no-offset02"))), "2.1.0", 0), ImportMode.REPLACE)
        assertEquals(30, taskStore.get("no-offset02")?.notifyBefore)

        applier.apply(BackupImport(withSettings, "2.1.0", 0), ImportMode.REPLACE)
        assertEquals(60, taskStore.get("no-offset01")?.notifyBefore)
    }
}
