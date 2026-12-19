package dev.vinny.gsd.editor

import dev.vinny.gsd.model.Subtask
import dev.vinny.gsd.model.Task
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A subtask or tag typed into its input and never added was lost at Save. Save now adds it first
 * (spec §8.3). [TypedRows.addedTo] is the whole of that step, and the view model's save calls it.
 */
class TypedRowsTest {
    private val t0 = Instant.parse("2026-07-19T12:00:00.000Z")
    private val task = Task(title = "t", urgent = false, important = false, createdAt = t0, updatedAt = t0)

    private fun subtasks(count: Int): List<Subtask> =
        (1..count).map { Subtask(id = "sub$it".padEnd(8, '0'), title = "step $it") }

    @Test
    fun `save commits a typed subtask`() {
        val existing = Subtask(id = "sub00001", title = "outline")

        val saved = TypedRows(subtask = "  write the intro ").addedTo(task.copy(subtasks = listOf(existing)))

        assertEquals(listOf("outline", "write the intro"), saved.subtasks.map { it.title })
        assertEquals(false, saved.subtasks.last().completed)
        assertEquals(21, saved.subtasks.last().id.length)
    }

    @Test
    fun `save commits a typed tag`() {
        val saved = TypedRows(tag = " Work ").addedTo(task.copy(tags = listOf("home")))

        assertEquals(listOf("home", "work"), saved.tags)
    }

    @Test
    fun `save ignores blank typed text`() {
        val stored = task.copy(tags = listOf("home"), subtasks = listOf(Subtask(id = "sub00001", title = "outline")))

        assertEquals(stored, TypedRows(subtask = "   ", tag = " \t").addedTo(stored))
        assertEquals(stored, TypedRows().addedTo(stored))
    }

    @Test
    fun `save doesn't add a 51st subtask`() {
        val full = task.copy(subtasks = subtasks(MAX_SUBTASKS))

        val saved = TypedRows(subtask = "one more").addedTo(full)

        assertEquals(MAX_SUBTASKS, saved.subtasks.size)
        assertEquals(full, saved)
    }

    @Test
    fun `save doesn't add a 21st tag`() {
        val full = task.copy(tags = (1..MAX_TAGS).map { "tag$it" })

        val saved = TypedRows(tag = "one-more").addedTo(full)

        assertEquals(MAX_TAGS, saved.tags.size)
        assertEquals(full, saved)
    }

    @Test
    fun `save still adds the 50th subtask and the 20th tag`() {
        val nearlyFull = task.copy(
            subtasks = subtasks(MAX_SUBTASKS - 1),
            tags = (1 until MAX_TAGS).map { "tag$it" },
        )

        val saved = TypedRows(subtask = "the last step", tag = "the-last").addedTo(nearlyFull)

        assertEquals(MAX_SUBTASKS, saved.subtasks.size)
        assertEquals(MAX_TAGS, saved.tags.size)
    }

    @Test
    fun `a typed tag that duplicates an existing tag adds nothing`() {
        val tagged = task.copy(tags = listOf("home", "work"))

        assertEquals(tagged, TypedRows(tag = " WORK ").addedTo(tagged))
    }

    // A pulled task keeps its tags as the server sent them. Save runs this step every time, and a
    // rewritten list reads as a tag edit, which then overwrites a tag another device added.
    @Test
    fun `a save that typed no tag leaves tags from another client as they are`() {
        val pulled = task.copy(tags = listOf("Work", " errands "))

        assertEquals(pulled, TypedRows().addedTo(pulled))
        assertEquals(pulled, TypedRows(tag = "  ").addedTo(pulled))
    }

    @Test
    fun `a typed duplicate leaves tags from another client as they are`() {
        val pulled = task.copy(tags = listOf("Work"))

        assertEquals(pulled, TypedRows(tag = "work").addedTo(pulled))
    }

    // Closing the sheet asks first when this is true, as iOS and the web do (spec §8.3).
    @Test
    fun `text typed into either input is something to lose`() {
        assertEquals(true, TypedRows(subtask = "write the intro").hasText)
        assertEquals(true, TypedRows(tag = "work").hasText)
        assertEquals(false, TypedRows(subtask = "  ", tag = "\t").hasText)
        assertEquals(false, TypedRows().hasText)
    }

    @Test
    fun `a new tag still tidies the list it joins`() {
        val pulled = task.copy(tags = listOf("Work"))

        assertEquals(listOf("work", "home"), TypedRows(tag = "Home").addedTo(pulled).tags)
    }
}
