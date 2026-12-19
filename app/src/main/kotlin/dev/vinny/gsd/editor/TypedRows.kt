package dev.vinny.gsd.editor

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.vinny.gsd.model.NanoId
import dev.vinny.gsd.model.Subtask
import dev.vinny.gsd.model.Task
import dev.vinny.gsd.model.TaskValidator

/**
 * Text in the subtask and tag inputs that is not a row yet (spec §8.3). The view model holds it, so
 * Save can add it first. A row typed and never added used to be lost at Save.
 *
 * It is Compose state, as it was inside the inputs, so the keyboard's Done reads the last keystroke.
 */
@Stable
class TypedRows(subtask: String = "", tag: String = "") {
    var subtask by mutableStateOf(subtask)
    var tag by mutableStateOf(tag)

    /** [task] with both inputs added. Each goes through its input's own Add, so the rules can't drift. */
    fun addedTo(task: Task): Task = task.withSubtask(subtask).withTag(tag)

    /** Whether either input holds text that closing the sheet would lose. Blank text doesn't count. */
    val hasText: Boolean get() = subtask.isNotBlank() || tag.isNotBlank()

    fun clear() {
        subtask = ""
        tag = ""
    }
}

/** The subtask input's Add. Blank text adds nothing, and neither does a task that holds 50 already. */
internal fun Task.withSubtask(typed: String): Task {
    val title = typed.trim()
    if (title.isEmpty() || subtasks.size >= MAX_SUBTASKS) return this
    return copy(subtasks = subtasks + Subtask(NanoId.generate(), title))
}

/**
 * The tag input's Add: trimmed, lowercased, and deduplicated. Blank text and a duplicate add
 * nothing, and neither does a new tag on a task that holds 20 already.
 *
 * Adding nothing returns the task untouched. Save runs this every time, and the merge reads a
 * rewritten list as a tag edit, so tidying a pulled list here dropped a tag another device added.
 */
internal fun Task.withTag(typed: String): Task {
    val current = TaskValidator.normalizeTags(tags)
    val normalized = TaskValidator.normalizeTags(current + typed)
    if (normalized.size == current.size || normalized.size > MAX_TAGS) return this
    return copy(tags = normalized)
}
