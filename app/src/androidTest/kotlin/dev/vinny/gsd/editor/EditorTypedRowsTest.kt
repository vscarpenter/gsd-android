package dev.vinny.gsd.editor

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.vinny.gsd.ComposeDatabaseRule
import dev.vinny.gsd.store.NotificationSettingsStore
import dev.vinny.gsd.store.TaskStore
import dev.vinny.gsd.theme.GsdTheme
import java.time.Clock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import kotlin.test.assertEquals

/**
 * A subtask or tag typed into its input and never added was lost at Save (spec §8.3). The rule is
 * pinned in the JVM suite (`TypedRowsTest`). These pin the path from the sheet's inputs to the store.
 */
@RunWith(AndroidJUnit4::class)
class EditorTypedRowsTest {
    private val database = ComposeDatabaseRule()
    private val rule = createComposeRule()

    /** The database closes only after the Compose rule disposes the content (AND-TEARDOWN-RACE). */
    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(database).around(rule)

    private lateinit var store: TaskStore
    private lateinit var viewModel: TaskEditorViewModel
    private lateinit var reminders: NotificationSettingsStore

    @Before
    fun setUp() {
        store = TaskStore(database.db, Clock.systemUTC())
        viewModel = database.track(TaskEditorViewModel(store))
        reminders = NotificationSettingsStore(database.db, Clock.systemUTC())
        viewModel.openNew(null)
    }

    @Test
    fun saveAddsATagAndASubtaskStillInTheirInputs() {
        rule.setContent { GsdTheme { TaskEditorSheet(viewModel, reminders, onDismiss = {}) } }
        rule.onNodeWithTag("editor_title").performTextInput("Draft the essay")
        rule.onNodeWithTag("editor_tag_input").performScrollTo().performTextInput("Writing")
        rule.onNodeWithTag("subtask_input").performScrollTo().performTextInput("write the intro")

        rule.onNodeWithText("Save").performClick()
        rule.waitUntil(5_000) { viewModel.draft.value == null }

        val stored = runBlocking { store.observeTasks().first() }.single()
        assertEquals(listOf("writing"), stored.tags)
        assertEquals(listOf("write the intro"), stored.subtasks.map { it.title })
    }

    @Test
    fun addStillClearsTheSubtaskInput() {
        rule.setContent { GsdTheme { TaskEditorSheet(viewModel, reminders, onDismiss = {}) } }

        rule.onNodeWithTag("subtask_input").performScrollTo().performTextInput("write the intro")
        rule.waitForIdle()
        assertEquals("write the intro", viewModel.typed.subtask)

        rule.onNodeWithTag("subtask_input").performTextInput(",")
        rule.waitForIdle()

        assertEquals(listOf("write the intro"), viewModel.draft.value?.subtasks?.map { it.title })
        assertEquals("", viewModel.typed.subtask)
    }
}
