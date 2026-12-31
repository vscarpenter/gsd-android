package dev.vinny.gsd.matrix

import android.animation.ValueAnimator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.vinny.gsd.ui.reorderMotion
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.vinny.gsd.AppContainer
import dev.vinny.gsd.R
import dev.vinny.gsd.capture.CaptureBarContent
import dev.vinny.gsd.capture.CaptureViewModel
import dev.vinny.gsd.editor.TaskEditorSheet
import dev.vinny.gsd.editor.TaskEditorViewModel
import dev.vinny.gsd.model.Quadrant
import dev.vinny.gsd.model.TodayView
import dev.vinny.gsd.palette.ConsumeWhileResumed
import dev.vinny.gsd.theme.GsdType
import dev.vinny.gsd.theme.LocalGsdColors

@Composable
fun MatrixScreen(
    container: AppContainer,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
    onNavigate: (String) -> Unit = {},
) {
    val viewModel: MatrixViewModel =
        viewModel { MatrixViewModel(container.store, container.prefs) }
    val actions: TaskActionsViewModel =
        viewModel { TaskActionsViewModel(container.store, container.trashStore) }
    val listState = rememberLazyListState()
    val todayViewModel: TodayViewModel =
        viewModel { TodayViewModel(container.store, container.prefs) }
    val captureViewModel: CaptureViewModel = viewModel { CaptureViewModel(container.store) }
    val editorViewModel: TaskEditorViewModel = viewModel { TaskEditorViewModel(container.store) }
    val sections by viewModel.sections.collectAsStateWithLifecycle()
    val todayView by todayViewModel.view.collectAsStateWithLifecycle()
    val tidyDismissed by todayViewModel.tidyDismissed.collectAsStateWithLifecycle()
    var suggestionsOpen by rememberSaveable { mutableStateOf(false) }
    // A sleeping device can miss the midnight timer, so the date is re-read whenever the screen returns
    LifecycleResumeEffect(Unit) {
        todayViewModel.refreshNow()
        onPauseOrDispose {}
    }
    // "Pick today's top three" at the end of a sweep opens the suggestions (spec-weekly-sweep.md §7)
    ConsumeWhileResumed(container.palette.todaySuggestionsRequests) {
        suggestionsOpen = true
        listState.scrollToItem(0)
    }
    val captureState by captureViewModel.state.collectAsStateWithLifecycle()
    val editorDraft by editorViewModel.draft.collectAsStateWithLifecycle()
    val celebration = rememberCompletionCelebration()
    val snackbarHost = remember { SnackbarHostState() }
    val todayFull = stringResource(R.string.today_full)
    LaunchedEffect(todayViewModel) { todayViewModel.refusals.collect { snackbarHost.showSnackbar(todayFull) } }
    val showCompleted by container.prefs.showCompleted.collectAsStateWithLifecycle(initialValue = true)
    val scope = rememberCoroutineScope()
    var paletteVisible by remember { mutableStateOf(false) }
    ConsumeWhileResumed(container.palette.openRequests) { paletteVisible = true }
    ConsumeWhileResumed(container.palette.newTaskRequests) { editorViewModel.openNew(null) }
    // gsd://quadrant/<id> and Ctrl+1 to Ctrl+4 (§6.4, §6.6). The grid shows all four quadrants at once.
    ConsumeWhileResumed(container.palette.quadrantRequests) { quadrant ->
        if (expanded) return@ConsumeWhileResumed
        // A cold start's request waits for the first snapshot and the list's first layout
        viewModel.sections.filterNotNull().first()
        val laidOut = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        val rows = viewModel.sections.value.orEmpty().map { it.quadrant to it.tasks.size }
        val index = quadrantHeaderIndex(rows, quadrant).coerceAtMost(laidOut - 1)
        if (ValueAnimator.areAnimatorsEnabled()) listState.animateScrollToItem(index) else listState.scrollToItem(index)
    }
    val appContext = androidx.compose.ui.platform.LocalContext.current
    val taskNotFound by rememberUpdatedState(stringResource(R.string.task_not_found))
    LaunchedEffect(Unit) {
        container.palette.openTaskRequests.collect { taskId ->
            if (taskId != null) {
                editorViewModel.openExisting(taskId, onMissing = {
                    android.widget.Toast.makeText(
                        appContext,
                        taskNotFound,
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                })
                container.palette.openTaskRequests.value = null
            }
        }
    }
    val selectionMode by viewModel.selectionMode.collectAsStateWithLifecycle()
    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            GsdTopBar(
                screenName = stringResource(R.string.nav_matrix),
                showCompleted = showCompleted,
                onToggleShowCompleted = { scope.launch { container.prefs.setShowCompleted(!showCompleted) } },
                onSearch = { paletteVisible = true },
                onToggleSelectMode = viewModel::toggleSelectionMode,
                selectMode = selectionMode,
                syncChip = {
                    val signedIn by container.syncCoordinator.signedIn.collectAsStateWithLifecycle()
                    val syncing by container.syncCoordinator.syncing.collectAsStateWithLifecycle()
                    val pending by container.syncCoordinator.pendingCount
                        .collectAsStateWithLifecycle(initialValue = 0)
                    val failedItems by container.syncCoordinator.failedCount
                        .collectAsStateWithLifecycle(initialValue = 0)
                    val e2eeState by container.e2eeController.state.collectAsStateWithLifecycle()
                    SyncStatusChip(
                        SyncChipState(
                            signedIn = signedIn,
                            syncing = syncing,
                            pending = pending,
                            failed = failedItems,
                            e2eeLocked = e2eeState?.pausesSync == true && e2eeState?.isSecurityAlarm == false,
                            e2eeAlarm = e2eeState?.isSecurityAlarm == true,
                        ),
                    )
                },
            )
            CaptureBarContent(
                state = captureState,
                onTextChange = captureViewModel::onTextChange,
                onCycleOverride = captureViewModel::cycleOverride,
                onSubmit = captureViewModel::submit,
                onDetails = { editorViewModel.openNew(captureViewModel.draftForEditor()) },
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            )
            dev.vinny.gsd.whatsnew.WhatsNewCue(
                container = container,
                existingUser = sections?.any { it.activeCount > 0 || it.tasks.isNotEmpty() },
                onOpen = { onNavigate("whats-new") },
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            val sweepShown by viewModel.sweepEntryShown.collectAsStateWithLifecycle()
            if (sweepShown && !selectionMode) {
                SweepEntryLine(
                    onOpen = { onNavigate("sweep") },
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
            val onToggle: (dev.vinny.gsd.model.Task) -> Unit = { task ->
                celebration.onToggle(task)
                actions.toggleCompleted(task.id)
            }
            val context = androidx.compose.ui.platform.LocalContext.current
            val selection by viewModel.selection.collectAsStateWithLifecycle()
            val rowActions: (dev.vinny.gsd.model.Task) -> TaskRowActions = if (selectionMode) {
                { task ->
                    TaskRowActions(
                        onEdit = { viewModel.toggleSelected(task.id) },
                        onToggleComplete = { viewModel.toggleSelected(task.id) },
                    )
                }
            } else { task ->
                taskRowActions(
                    task = task,
                    context = context,
                    actions = actions,
                    celebration = celebration,
                    onEdit = { editorViewModel.openExisting(task.id) },
                    today = todayView.rowMenu(task, todayViewModel),
                )
            }
            val todayHeader: (@Composable () -> Unit)? = todayView?.takeIf { !selectionMode }?.let { view ->
                {
                    TodaySection(
                        view = view,
                        suggestionsOpen = suggestionsOpen,
                        tidyDismissed = tidyDismissed,
                        today = java.time.LocalDate.now(),
                        onToggleSuggestions = { suggestionsOpen = !suggestionsOpen },
                        onAdd = { todayViewModel.addToToday(it.id) },
                        onTidy = todayViewModel::tidy,
                        onNotNow = todayViewModel::dismissTidy,
                        rowActions = rowActions,
                    )
                }
            }
            // Shown as soon as select mode is on, so an empty selection still says the mode is on (finding 13)
            if (selectionMode) {
                val selectedTags = sections.orEmpty().flatMap { it.tasks }
                    .filter { it.id in selection }
                    .flatMap { it.tags }
                    .distinct()
                BulkActionBar(
                    selectedCount = selection.size,
                    selectionTags = selectedTags,
                    onRun = viewModel::runBulk,
                )
            }
            val signedIn by container.syncCoordinator.signedIn.collectAsStateWithLifecycle()
            val finishedRuns by container.syncCoordinator.finishedRuns.collectAsStateWithLifecycle()
            MatrixPullToRefresh(
                signedIn = signedIn,
                finishedRuns = finishedRuns,
                onRefresh = { container.syncCoordinator.requestSync(user = true) },
                modifier = Modifier.weight(1f),
            ) {
                if (expanded) {
                    val currentSections = sections
                    if (currentSections == null) {
                        MatrixSkeleton(expanded = true)
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            todayHeader?.let { header ->
                                Box(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp)) { header() }
                            }
                        MatrixGrid(
                            modifier = Modifier.weight(1f),
                            sections = currentSections,
                            onToggleComplete = onToggle,
                            onOpen = editorViewModel::openExisting,
                            onDropToQuadrant = actions::moveToQuadrant,
                            onDelete = { actions.delete(it.id) },
                            rowActions = rowActions,
                            selection = selection.takeIf { selectionMode },
                        )
                        }
                    }
                } else {
                    MatrixList(
                        // Compose anchors the first visible row when a keyed item is inserted above it.
                        // Wait for both initial snapshots so the first layout includes Today.
                        sections = sections.takeIf { todayView != null },
                        onToggleComplete = onToggle,
                        onOpen = editorViewModel::openExisting,
                        onDelete = { actions.delete(it.id) },
                        rowActions = rowActions,
                        selection = selection.takeIf { selectionMode },
                        listState = listState,
                        header = todayHeader,
                    )
                }
            }
        }
        ConfettiOverlay(trigger = celebration.confettiTrigger)
        SnackbarHost(
            hostState = snackbarHost,
            // Above the keyboard, which the capture bar often has open
            modifier = Modifier.align(Alignment.BottomCenter).imePadding(),
        )
    }
    val lastBulk by viewModel.lastBulkResult.collectAsStateWithLifecycle()
    val bulkLabel = lastBulk?.let {
        if (it.failed > 0) stringResource(R.string.bulk_result_failed, it.succeeded, it.failed)
        else stringResource(R.string.bulk_result, it.succeeded)
    }
    LaunchedEffect(lastBulk) {
        if (lastBulk == null || bulkLabel == null) return@LaunchedEffect
        snackbarHost.showSnackbar(bulkLabel)
        viewModel.clearBulkResult()
    }
    UndoDeleteEffect(actions, snackbarHost)
    UndoSaveEffect(actions, snackbarHost)
    UndoUrgentEffect(actions, snackbarHost)
    if (editorDraft != null) {
        TaskEditorSheet(
            viewModel = editorViewModel,
            reminderSettings = container.notificationSettingsStore,
            onDismiss = {},
        )
    }
    if (paletteVisible) {
        val allTasks by editorViewModel.allTasks.collectAsStateWithLifecycle()
        val views by container.smartViewStore.observeViews()
            .collectAsStateWithLifecycle(initialValue = emptyList())
        val themePref by container.prefs.theme.collectAsStateWithLifecycle(
            initialValue = dev.vinny.gsd.prefs.ThemePref.SYSTEM,
        )
        dev.vinny.gsd.palette.CommandPalette(
            tasks = allTasks,
            views = views,
            onOpenTask = editorViewModel::openExisting,
            onOpenView = { onNavigate("browse/view/$it") },
            onAction = { action ->
                when (action) {
                    dev.vinny.gsd.palette.PaletteAction.NEW_TASK -> editorViewModel.openNew(null)
                    dev.vinny.gsd.palette.PaletteAction.TOGGLE_SHOW_COMPLETED ->
                        scope.launch { container.prefs.setShowCompleted(!showCompleted) }
                    dev.vinny.gsd.palette.PaletteAction.TOGGLE_THEME -> scope.launch {
                        container.prefs.setTheme(
                            when (themePref) {
                                dev.vinny.gsd.prefs.ThemePref.SYSTEM -> dev.vinny.gsd.prefs.ThemePref.LIGHT
                                dev.vinny.gsd.prefs.ThemePref.LIGHT -> dev.vinny.gsd.prefs.ThemePref.DARK
                                dev.vinny.gsd.prefs.ThemePref.DARK -> dev.vinny.gsd.prefs.ThemePref.SYSTEM
                            },
                        )
                    }
                    dev.vinny.gsd.palette.PaletteAction.SEND_FEEDBACK -> onNavigate("feedback")
                    dev.vinny.gsd.palette.PaletteAction.WHATS_NEW -> onNavigate("whats-new")
                }
            },
            onNavigate = { nav ->
                when (nav) {
                    dev.vinny.gsd.palette.PaletteNav.MATRIX -> onNavigate("matrix")
                    dev.vinny.gsd.palette.PaletteNav.DASHBOARD -> onNavigate("dashboard")
                    dev.vinny.gsd.palette.PaletteNav.SAVED -> onNavigate("saved")
                    dev.vinny.gsd.palette.PaletteNav.ARCHIVE -> onNavigate("archive")
                    dev.vinny.gsd.palette.PaletteNav.SETTINGS -> onNavigate("settings")
                }
            },
            onDismiss = { paletteVisible = false },
            onOpenSaved = { onNavigate("saved") },
        )
    }
}

/**
 * Compact-width matrix: a vertical stack of quadrant sections (spec §6.1). [selection] is null
 * outside select mode. In it every card shows whether it is selected, and rows do not swipe.
 */
@Composable
fun MatrixList(
    sections: List<QuadrantSectionState>?,
    onToggleComplete: (dev.vinny.gsd.model.Task) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
    onDelete: (dev.vinny.gsd.model.Task) -> Unit = {},
    rowActions: ((dev.vinny.gsd.model.Task) -> TaskRowActions)? = null,
    selection: Set<String>? = null,
    listState: LazyListState = rememberLazyListState(),
    /** The Today section, above the first quadrant. */
    header: (@Composable () -> Unit)? = null,
) {
    if (sections == null) {
        MatrixSkeleton(modifier = modifier)
        return
    }
    val allVisible = sections.flatMap { it.tasks }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        header?.let { item(key = "today") { it() } }
        sections.forEach { section ->
            // Headers and prompts move with the rows, so the whole board slides as a task changes place
            item(key = "header-${section.quadrant.id}") {
                QuadrantHeader(
                    section,
                    modifier = reorderMotion()
                        .padding(top = if (section.quadrant == Quadrant.DO_FIRST) 0.dp else 20.dp),
                )
            }
            if (section.tasks.isEmpty()) {
                item(key = "empty-${section.quadrant.id}") {
                    EmptyQuadrantPrompt(section.quadrant, modifier = reorderMotion())
                }
            } else {
                items(section.tasks, key = { it.id }) { task ->
                    val badges = TaskBadges(
                        blocked = dev.vinny.gsd.model.DependencyGraph.uncompletedBlockers(allVisible, task).size,
                        blocking = dev.vinny.gsd.model.DependencyGraph.blocking(allVisible, task).size,
                    )
                    val actions = rowActions?.invoke(task) ?: TaskRowActions(
                        onEdit = { onOpen(task.id) },
                        onToggleComplete = { onToggleComplete(task) },
                        onDelete = { onDelete(task) },
                    )
                    SwipeTaskRow(
                        task = task,
                        onComplete = { onToggleComplete(task) },
                        onDelete = { onDelete(task) },
                        modifier = reorderMotion(),
                        enabled = selection == null,
                        onSnooze = { actions.onSnooze(QuickSnooze) },
                        onMarkUrgent = actions.onMarkUrgent,
                    ) {
                        TaskRowWithMenu(
                            task = task,
                            badges = badges,
                            actions = actions,
                            selected = selection?.let { task.id in it },
                        )
                    }
                }
            }
        }
    }
}

/** A quiet line, not a banner: it states what's there and asks nothing (spec-weekly-sweep.md §7). */
@Composable
private fun SweepEntryLine(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val gsd = LocalGsdColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onOpen)
            .testTag("sweep_entry"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.sweep_entry), style = GsdType.subhead, color = gsd.tint, modifier = Modifier.weight(1f))
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = gsd.ink3,
        )
    }
}

private val quadrantIcons: Map<Quadrant, ImageVector> = mapOf(
    Quadrant.DO_FIRST to Icons.Outlined.LocalFireDepartment,
    Quadrant.SCHEDULE to Icons.Outlined.CalendarMonth,
    Quadrant.DELEGATE to Icons.Outlined.Group,
    Quadrant.ELIMINATE to Icons.Outlined.Delete,
)

@Composable
internal fun QuadrantHeader(section: QuadrantSectionState, modifier: Modifier = Modifier) {
    val gsd = LocalGsdColors.current
    val accent = gsd.accent(section.quadrant)
    Row(
        // One heading, "Do First, 3", so TalkBack can jump from quadrant to quadrant (review, Accessibility)
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.size(26.dp), contentAlignment = Alignment.Center) {
            Icon(quadrantIcons.getValue(section.quadrant), contentDescription = null, tint = accent)
        }
        Text(
            section.quadrant.title,
            style = GsdType.quadrantTitle,
            color = gsd.accentInk(section.quadrant),
            modifier = Modifier.weight(1f),
        )
        Text(
            section.activeCount.toString(),
            style = GsdType.metadata.copy(fontFeatureSettings = "tnum"),
            color = gsd.ink2,
        )
    }
}

private val emptyCopy: Map<Quadrant, Int> = mapOf(
    Quadrant.DO_FIRST to R.string.matrix_empty_q1,
    Quadrant.SCHEDULE to R.string.matrix_empty_q2,
    Quadrant.DELEGATE to R.string.matrix_empty_q3,
    Quadrant.ELIMINATE to R.string.matrix_empty_q4,
)

/** Dashed in-context empty prompt (spec §5.10): hairlineStrong dash 5, radius 22. */
@Composable
private fun EmptyQuadrantPrompt(quadrant: Quadrant, modifier: Modifier = Modifier) {
    val gsd = LocalGsdColors.current
    val strokeColor = gsd.hairlineStrong
    val density = LocalDensity.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                val dash = with(density) { 5.dp.toPx() }
                drawRoundRect(
                    color = strokeColor,
                    cornerRadius = CornerRadius(with(density) { 22.dp.toPx() }),
                    style = Stroke(
                        width = with(density) { 1.dp.toPx() },
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash)),
                    ),
                )
            }
            .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(emptyCopy.getValue(quadrant)), style = GsdType.subhead, color = gsd.ink2)
    }
}

/** The Today rows of a card's menu, wired to [vm]. */
private fun TodayView?.rowMenu(task: dev.vinny.gsd.model.Task, vm: TodayViewModel): TodayRowMenu =
    todayRowMenu(
        view = this,
        task = task,
        onAdd = { vm.addToToday(task.id) },
        onRemove = { vm.removeFromToday(task.id) },
        onMove = { vm.move(task.id, it) },
    )
