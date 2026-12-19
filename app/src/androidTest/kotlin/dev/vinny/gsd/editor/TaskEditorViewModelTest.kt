package dev.vinny.gsd.editor

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.vinny.gsd.model.Subtask
import dev.vinny.gsd.model.Task
import dev.vinny.gsd.store.GsdDatabase
import dev.vinny.gsd.store.TaskStore
import java.time.Clock
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Review finding S4: a New Task request that arrives while the editor is open must not wipe the draft. */
@RunWith(AndroidJUnit4::class)
class TaskEditorViewModelTest {
    private val t0 = Instant.parse("2026-07-19T12:00:00.000Z")
    private lateinit var db: GsdDatabase
    private lateinit var store: TaskStore
    private lateinit var viewModel: TaskEditorViewModel

    @Before
    fun setUp() {
        db = GsdDatabase.buildInMemory(ApplicationProvider.getApplicationContext())
        store = TaskStore(db, Clock.systemUTC())
        viewModel = TaskEditorViewModel(store)
    }

    @After
    fun tearDown() = db.close()

    /** Review finding 25: a swipe down threw edits away with no prompt. The sheet asks when this is true. */
    @Test
    fun onlyAnEditedNewDraftHasUnsavedChanges() {
        viewModel.openNew(null)
        assertFalse(viewModel.hasUnsavedChanges())

        viewModel.edit { it.copy(title = "typed") }

        assertTrue(viewModel.hasUnsavedChanges())
    }

    @Test
    fun textTypedIntoAnInputIsAnUnsavedChange() {
        viewModel.openNew(null)

        viewModel.typed.tag = "work"
        assertTrue(viewModel.hasUnsavedChanges())

        viewModel.typed.clear()
        viewModel.typed.subtask = "   "
        assertFalse(viewModel.hasUnsavedChanges())
    }

    @Test
    fun anExistingTaskOpensWithNoUnsavedChanges() = runTest {
        val saved = store.add(Task(title = "existing", urgent = false, important = false, createdAt = t0, updatedAt = t0))
        viewModel.openExisting(saved.id)
        viewModel.draft.first { it != null }
        assertFalse(viewModel.hasUnsavedChanges())

        viewModel.edit { it.copy(title = "renamed") }

        assertTrue(viewModel.hasUnsavedChanges())
    }

    @Test
    fun aNewTaskRequestKeepsAHalfTypedDraft() {
        viewModel.openNew(null)
        viewModel.edit { it.copy(title = "half-typed") }

        viewModel.openNew(null) // Ctrl+N again, or a widget tap, with the sheet still open

        assertEquals("half-typed", viewModel.draft.value?.title)
    }

    @Test
    fun aNewTaskRequestKeepsAnOpenEdit() = runTest {
        val saved = store.add(Task(title = "existing", urgent = true, important = true, createdAt = t0, updatedAt = t0))
        viewModel.openExisting(saved.id)
        viewModel.draft.first { it != null }

        viewModel.openNew(null)

        assertEquals(saved.id, viewModel.draft.value?.id)
        assertFalse(viewModel.isNew) // a save must still update the task, not add a copy
    }

    /**
     * Review finding 44: the editor saved the whole row it read when it opened. A Complete tapped on
     * the reminder in the meantime came back undone, with a fresh updatedAt that wins elsewhere too.
     */
    @Test
    fun aSaveKeepsACompletionMadeWhileTheEditorWasOpen(): Unit = runBlocking {
        val saved = store.add(Task(title = "existing", urgent = true, important = true, createdAt = t0, updatedAt = t0))
        viewModel.openExisting(saved.id)
        viewModel.draft.first { it != null }

        store.setCompleted(saved.id, true) // the Complete button on the reminder
        viewModel.edit { it.copy(title = "retitled") }
        val done = CompletableDeferred<Unit>()
        viewModel.save(onDone = { done.complete(Unit) }, onError = { done.completeExceptionally(AssertionError(it)) })
        withTimeout(5_000) { done.await() }

        val stored = assertNotNull(store.get(saved.id))
        assertEquals("retitled", stored.title)
        assertTrue(stored.completed, "the save undid a completion it never saw")
        assertNotNull(stored.completedAt)
    }

    /** The old save upserted the snapshot, so a task deleted while the sheet was open came back. */
    @Test
    fun aSaveOnATaskDeletedWhileTheEditorWasOpenWritesNothing(): Unit = runBlocking {
        val saved = store.add(Task(title = "existing", urgent = true, important = true, createdAt = t0, updatedAt = t0))
        viewModel.openExisting(saved.id)
        viewModel.draft.first { it != null }

        store.delete(saved.id)
        viewModel.edit { it.copy(title = "too late") }
        val outcome = CompletableDeferred<String>()
        viewModel.save(
            onDone = { outcome.complete("done") },
            onError = { outcome.complete("error: $it") },
            onMissing = { outcome.complete("missing") },
        )

        assertEquals("missing", withTimeout(5_000) { outcome.await() })
        assertEquals(null, store.get(saved.id))
        assertEquals(null, viewModel.draft.value) // the sheet closes
    }

    @Test
    fun aSaveStillRejectsATitleThatIsTooLong(): Unit = runBlocking {
        val saved = store.add(Task(title = "existing", urgent = true, important = true, createdAt = t0, updatedAt = t0))
        viewModel.openExisting(saved.id)
        viewModel.draft.first { it != null }

        viewModel.edit { it.copy(title = "x".repeat(81)) }
        val outcome = CompletableDeferred<String>()
        viewModel.save(onDone = { outcome.complete("done") }, onError = { outcome.complete("error") })

        assertEquals("error", withTimeout(5_000) { outcome.await() })
        assertEquals("existing", store.get(saved.id)?.title)
        assertNotNull(viewModel.draft.value) // the sheet stays open so the user can shorten it
    }

    /**
     * A subtask or tag typed into its input and never added was lost at Save. The rule is pinned in the
     * JVM suite (`TypedRowsTest`). These pin that save applies it and that typed text ends with its draft.
     */
    @Test
    fun aSaveAddsTypedRowsToANewTask(): Unit = runBlocking {
        viewModel.openNew(null)
        viewModel.edit { it.copy(title = "new") }
        viewModel.typed.subtask = "write the intro"
        viewModel.typed.tag = "Writing"
        val done = CompletableDeferred<Unit>()
        viewModel.save(onDone = { done.complete(Unit) }, onError = { done.completeExceptionally(AssertionError(it)) })
        withTimeout(5_000) { done.await() }

        val stored = store.observeTasks().first().single()
        assertEquals(listOf("write the intro"), stored.subtasks.map { it.title })
        assertEquals(listOf("writing"), stored.tags)
    }

    @Test
    fun aSaveAddsATypedSubtaskToAnExistingTask(): Unit = runBlocking {
        val saved = store.add(
            Task(
                title = "existing", urgent = true, important = true, createdAt = t0, updatedAt = t0,
                subtasks = listOf(Subtask(id = "sub00001", title = "outline")),
            ),
        )
        viewModel.openExisting(saved.id)
        viewModel.draft.first { it != null }

        viewModel.typed.subtask = "write the intro"
        val done = CompletableDeferred<Unit>()
        viewModel.save(onDone = { done.complete(Unit) }, onError = { done.completeExceptionally(AssertionError(it)) })
        withTimeout(5_000) { done.await() }

        assertEquals(listOf("outline", "write the intro"), store.get(saved.id)?.subtasks?.map { it.title })
    }

    /** Save is Add and then save, so a rejected save leaves the typed text as a row and the input empty. */
    @Test
    fun aRejectedSaveKeepsTheTypedSubtaskAsARow(): Unit = runBlocking {
        viewModel.openNew(null)
        viewModel.edit { it.copy(title = "x".repeat(81)) }
        viewModel.typed.subtask = "write the intro"
        val outcome = CompletableDeferred<String>()
        viewModel.save(onDone = { outcome.complete("done") }, onError = { outcome.complete("error") })

        assertEquals("error", withTimeout(5_000) { outcome.await() })
        assertEquals(listOf("write the intro"), viewModel.draft.value?.subtasks?.map { it.title })
        assertEquals("", viewModel.typed.subtask)
    }

    /** The view model outlives the sheet, so text typed into a cancelled editor must not reach the next task. */
    @Test
    fun aClosedEditorLeavesNoTypedTextForTheNextOne() {
        viewModel.openNew(null)
        viewModel.typed.subtask = "half-typed"
        viewModel.typed.tag = "half"

        viewModel.dismiss()
        viewModel.openNew(null)

        assertEquals("", viewModel.typed.subtask)
        assertEquals("", viewModel.typed.tag)
    }
}
