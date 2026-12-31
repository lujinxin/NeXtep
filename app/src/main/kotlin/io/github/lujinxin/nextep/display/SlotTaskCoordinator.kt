package io.github.lujinxin.nextep.display

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.DragEvent
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.framework.ActivityTaskManagerCompat
import io.github.lujinxin.nextep.framework.TaskSurfaceCompat
import io.github.lujinxin.nextep.framework.UserTargetedActivityLauncher
import io.github.lujinxin.nextep.framework.WindowContainerTransactionCompat
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.task.MainTaskPresentationCoordinator
import io.github.lujinxin.nextep.task.TaskRepository
import io.github.lujinxin.nextep.trigger.TriggerBroadcastContract
import io.github.lujinxin.nextep.workspace.RecentTaskSelection
import io.github.lujinxin.nextep.workspace.RecentTaskSelectionContract
import io.github.lujinxin.nextep.workspace.SelectedRecentTask
import io.github.lujinxin.nextep.workspace.WorkspaceGeometry

class SlotTaskCoordinator(
    context: Context,
    private val slots: List<VirtualDisplaySlot>,
    private val mainTaskPresenter: MainTaskPresentationCoordinator,
    private val geometryProvider: () -> WorkspaceGeometry,
    private val returnAfterSharing: () -> Boolean,
    private val openDockedPip: (Int) -> Boolean = { false },
    private val onDragActiveChanged: (Boolean) -> Unit = {},
    private val onSwapAnimation: (SlotTaskDrag, Int?, () -> Boolean, () -> Unit) -> Unit =
        { _, _, move, finished -> try { move() } finally { finished() } },
    private val onMainSlotAnimation: (Int, () -> Boolean, () -> Unit) -> Unit =
        { _, move, finished -> try { move() } finally { finished() } },
    private val onInternalSlotDrag: (TaskSwitcherView, SlotTaskDrag) -> Boolean = { _, _ -> false },
    private val onInternalDragTouch: (android.view.View, android.view.MotionEvent) -> Boolean = { _, _ -> false },
    private val onTaskEnteredSlot: (Int) -> Unit = {},
) : VirtualDisplaySlot.Listener, TaskSwitcherView.Listener {
    private data class SlotRecord(
        var state: SlotState = SlotState.Empty,
        var retainedTaskId: Int? = null,
        var exitTask: TaskRepository.RetainedTask? = null,
        var pendingComponent: ComponentName? = null,
        var pendingAttempts: Int = 0,
        var originalLayout: TaskLayout? = null,
        var mismatchSince: Long = 0L,
        var migrationRecoveryTask: TaskRepository.TaskSnapshot? = null,
        var migrationRecoveryDeadline: Long = 0L,
        var migrationRecoveryAttempts: Int = 0,
        var layoutRetryTaskId: Int? = null,
        var layoutRetryAfter: Long = 0L,
    )

    private data class TaskLayout(
        val bounds: Rect,
        val densityDpi: Int,
        val windowingMode: Int,
        val resizeMode: Int?,
        val vendorWindowed: Boolean = false,
    )

    private val applicationContext = context.applicationContext ?: context
    private val packageManager = applicationContext.packageManager
    private val taskRepository = TaskRepository(applicationContext)
    private val settingsComponent = ComponentName(
        TriggerBroadcastContract.MODULE_PACKAGE,
        "${TriggerBroadcastContract.MODULE_PACKAGE}.config.MainActivity",
    )
    private val handler = Handler(Looper.getMainLooper())
    private val slotRecords = MutableList(slots.size) { SlotRecord() }
    private var active = false
    private var suspended = false
    private var transitionInProgress = false
    private var recentSelectionPending = false
    private var recentSelectionGeneration = 0
    private var activeDrag: SlotTaskDrag? = null
    private var visualTransitionPending = false
    private var transitionGeneration = 0
    private val refreshPolicy = WorkspaceRefreshPolicy()
    private var reconciliationAt = 0L
    private var lastFullReconciliationAt = 0L
    private var pendingSelection: (() -> Unit)? = null
    private var mainSelectionGeneration = 0
    private var promotedRecoveryGeneration = 0
    private var promotedRecoveryTask: TaskRepository.TaskSnapshot? = null
    private var promotedRecoveryDeadline = 0L
    private var promotedRecoveryAttempts = 0
    private val contentDrag = SlotContentDragController(
        context = applicationContext,
        returnAfterSharing = returnAfterSharing,
        canExchange = { active && !suspended && !transitionInProgress && !recentSelectionPending && activeDrag == null },
        foregroundTask = { taskRepository.foregroundTask()?.takeIf(::isExchangeableMainTask) },
        slotTask = { index ->
            (slotRecords.getOrNull(index)?.state as? SlotState.Occupied)?.let { occupied ->
                taskRepository.findTask(occupied.taskId)?.takeIf { it.displayId == occupied.displayId }
            }
        },
        exchange = ::exchangeContentDragTasks,
        highlight = { index -> slots.forEachIndexed { i, slot -> slot.view.setDropHighlighted(i == index) } },
    )

    private val reconciliation = object : Runnable {
        override fun run() {
            reconciliationAt = 0L
            if (!active || suspended) return
            if (!transitionInProgress) {
                val now = SystemClock.uptimeMillis()
                if (now - lastFullReconciliationAt >= FULL_RECONCILE_INTERVAL_MS) {
                    lastFullReconciliationAt = now
                    reconcile("periodic")
                } else {
                    reconcileForeground("periodic")
                }
            }
            scheduleReconciliation(refreshPolicy.delayMs(SystemClock.uptimeMillis(), hasPendingRecovery()))
        }
    }

    /** Called from the main thread after an existing Shell task callback. */
    fun onTasksChanged() {
        ensureMainThread()
        if (!active || suspended) return
        refreshPolicy.onTaskChanged(SystemClock.uptimeMillis())
        scheduleReconciliation(TASK_CHANGE_COALESCE_MS)
    }

    private fun hasPendingRecovery(): Boolean = promotedRecoveryTask != null || slotRecords.any {
        it.pendingComponent != null || shouldRecoverMigratedTask(it) || it.mismatchSince != 0L
    } || slots.any { it.isSuspended() }

    private fun scheduleReconciliation(delayMs: Long) {
        val target = SystemClock.uptimeMillis() + delayMs
        if (reconciliationAt != 0L && reconciliationAt <= target) return
        handler.removeCallbacks(reconciliation)
        reconciliationAt = target
        handler.postAtTime(reconciliation, target)
    }

    init {
        require(slots.size == WORKSPACE_SLOT_COUNT) {
            "P6 requires exactly $WORKSPACE_SLOT_COUNT slots"
        }
        slots.forEach { slot ->
            slot.setListener(this)
            slot.view.setListener(this)
        }
    }

    fun activate() {
        ensureMainThread()
        if (active) return
        validateExitedTasks()
        active = true
        lastFullReconciliationAt = 0L
        refreshPolicy.onTaskChanged(SystemClock.uptimeMillis())
        slots.forEach(VirtualDisplaySlot::activate)
        handler.removeCallbacks(reconciliation)
        reconciliationAt = 0L
        scheduleReconciliation(WorkspaceRefreshPolicy.FAST_INTERVAL_MS)
        NeXtepLog.info("slot_coordinator", "Activated retained=${retainedTaskDescription()}")
    }

    fun deactivate() {
        ensureMainThread()
        if (!active) return
        contentDrag.cancel()
        // Never destroy a display while a task failed to leave it.
        try {
            parkTasksBeforeExit()
        } catch (error: Throwable) {
            slots.forEachIndexed { index, slot ->
                if (slotRecords[index].exitTask != null) {
                    slot.displayId()?.let { onDisplayReady(index, it) }
                }
            }
            throw error
        }
        active = false
        cancelPendingExchange()
        onSlotDragEnded()
        recentSelectionGeneration += 1
        recentSelectionPending = false
        suspended = false
        transitionInProgress = false
        pendingSelection = null
        mainSelectionGeneration += 1
        clearPromotedTaskRecovery()
        handler.removeCallbacksAndMessages(null)
        reconciliationAt = 0L
        slots.forEach { slot ->
            slot.view.setBusy(false)
            slot.deactivate()
        }
        slotRecords.forEach { record ->
            record.pendingComponent = null
            record.pendingAttempts = 0
            record.migrationRecoveryTask = null
            record.migrationRecoveryDeadline = 0L
            record.migrationRecoveryAttempts = 0
        }
        NeXtepLog.info("slot_coordinator", "Deactivated retained=${retainedTaskDescription()}")
    }

    private fun parkTasksBeforeExit() {
        val tasks = taskRepository.runningTasks()
        val saved = mutableSetOf<Int>()
        slots.forEachIndexed { index, slot ->
            val record = slotRecords[index]
            record.exitTask = null
            val task = tasks.firstOrNull { it.displayId == slot.displayId() }
            record.retainedTaskId = null
            if (task == null || !saved.add(task.taskId)) return@forEachIndexed
            runCatching {
                val layout = record.originalLayout ?: defaultMainLayout(task.resizeMode)
                WindowContainerTransactionCompat.parkInDefaultDisplay(
                    checkNotNull(task.token), layout.defaultDisplayBounds(), layout.densityDpi, layout.windowingMode,
                ).getOrThrow()
                val parkedTask = taskRepository.findTask(task.taskId)
                check(parkedTask == null || parkedTask.displayId == Display.DEFAULT_DISPLAY) {
                    "Task ${task.taskId} did not return to the default display"
                }
                layout.resizeMode?.let { resizeMode ->
                    if (parkedTask != null) ActivityTaskManagerCompat.setTaskResizeable(task.taskId, resizeMode)
                        .onFailure { NeXtepLog.warn("slot_retention", "Unable to restore parked task resize mode", it) }
                }
                val recent = taskRepository.recentTasks(checkNotNull(task.userId)).getOrThrow()
                    .firstOrNull { it.taskId == task.taskId }
                record.exitTask = recent
                record.retainedTaskId = recent?.taskId
                NeXtepLog.info("slot_retention", "Parked slot=$index task=${recent?.taskId}")
            }.onFailure {
                NeXtepLog.warn("slot_retention", "Could not retain slot=$index task=${task.taskId}", it)
            }
            // Some apps open secondary tasks on the same display. Preserve those in recents
            // too, while only the top task owns this slot's restore reservation.
            tasks.filter { it.displayId == slot.displayId() && it.taskId != task.taskId }
                .forEach { secondary ->
                    val layout = defaultMainLayout(secondary.resizeMode)
                    WindowContainerTransactionCompat.parkInDefaultDisplay(
                        checkNotNull(secondary.token), layout.defaultDisplayBounds(), layout.densityDpi, layout.windowingMode,
                    ).getOrThrow()
                }
        }
        val displays = slots.mapNotNull { it.displayId() }.toSet()
        check(taskRepository.runningTasks().none { it.displayId in displays }) {
            "Slot tasks are still attached; refusing to destroy their displays"
        }
    }

    private fun validateExitedTasks() {
        val queries = slotRecords.mapNotNull { it.exitTask?.userId }.distinct()
            .associateWith { taskRepository.recentTasks(it).getOrNull() }
        val foreground = taskRepository.foregroundTask()?.taskId
        slotRecords.forEach { record ->
            val saved = record.exitTask ?: return@forEach
            val recents = queries[saved.userId] ?: return@forEach
            val current = recents.firstOrNull { it.taskId == saved.taskId && it.userId == saved.userId }
            val live = taskRepository.findTask(saved.taskId)
            // Binder returns a fresh Intent on every query. Compare the task's
            // stable identity and whether it was used since parking.
            if (current == null || current.baseComponent != saved.baseComponent ||
                !current.baseIntent.filterEquals(saved.baseIntent) || current.lastActiveTime > saved.lastActiveTime ||
                foreground == saved.taskId ||
                (live != null && (live.displayId != Display.DEFAULT_DISPLAY || live.vendorWindowed))) {
                record.exitTask = null
                record.retainedTaskId = null
                record.originalLayout = null
                NeXtepLog.info("slot_retention", "Discarded changed/removed task=${saved.taskId}")
            }
        }
    }

    fun setSuspended(value: Boolean) {
        ensureMainThread()
        if (!active || suspended == value) return
        if (value) {
            contentDrag.cancel()
            suspended = true
            cancelPendingExchange()
            onSlotDragEnded()
            recentSelectionGeneration += 1
            recentSelectionPending = false
            handler.removeCallbacksAndMessages(null)
            reconciliationAt = 0L
            transitionInProgress = false
            pendingSelection = null
            mainSelectionGeneration += 1
            clearPromotedTaskRecovery()
            slots.forEach {
                it.view.setBusy(true)
                it.setSuspended(true)
            }
        } else {
            slots.forEach { slot ->
                runCatching { slot.setSuspended(false) }.onFailure {
                    // One delayed/invalid preview Surface must not keep HOME and
                    // all SystemUI panels hidden. Retry that slot in reconciliation.
                    NeXtepLog.warn("virtual_display", "Output resume pending display=${slot.displayId()}", it)
                }
            }
            suspended = false
            slots.forEach { it.view.setBusy(false) }
            handler.removeCallbacks(reconciliation)
            reconciliationAt = 0L
            refreshPolicy.onTaskChanged(SystemClock.uptimeMillis())
            scheduleReconciliation(0L)
        }
    }

    fun updateSuspendedOutputs(screenAwake: Boolean) {
        ensureMainThread()
        if (!active || !suspended) return
        slots.forEachIndexed { index, slot ->
            runCatching { slot.updateSuspendedOutput(screenAwake) }.onFailure {
                NeXtepLog.warn("workspace_unlock", "Suspended output pending slot=$index awake=$screenAwake", it)
            }
        }
    }

    fun launchInSlot(intent: Intent, slotIndex: Int = 0): Result<Unit> {
        ensureMainThread()
        return assignIntent(slotIndex, intent)
    }

    fun openInMain(sourceIntent: Intent, autoMinimizeCurrent: Boolean = false): Result<Unit> {
        ensureMainThread()
        if (!active || suspended) {
            return Result.failure(IllegalStateException("Workspace transition is busy"))
        }
        if (transitionInProgress || recentSelectionPending) {
            val selected = Intent(sourceIntent)
            pendingSelection = { openInMain(selected, autoMinimizeCurrent) }
            return Result.success(Unit)
        }
        val normalized = normalizeLaunchIntent(sourceIntent)
            ?: return Result.failure(IllegalArgumentException("App does not resolve to a launcher Activity"))
        val component = checkNotNull(normalized.component)
        val existing = findLaunchTask(component, normalized.targetUser())

        return runTransition("open main component=$component") {
            val currentMain = taskRepository.foregroundTask()
            // Reserve only a genuinely empty slot before promoting the target app.
            // A full sidebar must not turn this click into an exchange with an occupied slot.
            val minimizeSlot = if (autoMinimizeCurrent &&
                currentMain != null && currentMain.taskId != existing?.taskId &&
                isExchangeableMainTask(currentMain)
            ) {
                val tasks = taskRepository.runningTasks()
                slotRecords.indexOfFirst { record ->
                    val ready = record.state as? SlotState.Ready ?: return@indexOfFirst false
                    record.pendingComponent == null && record.retainedTaskId == null &&
                        !shouldRecoverMigratedTask(record) &&
                        tasks.none { it.displayId == ready.displayId }
                }
            } else -1

            fun minimizePreviousMain() {
                if (minimizeSlot < 0 || currentMain == null) return
                val ready = slotRecords[minimizeSlot].state as? SlotState.Ready ?: return
                val previous = taskRepository.findTask(currentMain.taskId)
                    ?.takeIf(::isExchangeableMainTask) ?: return
                runCatching {
                    parkMainTaskInSlot(minimizeSlot, ready, previous, leaveOverview = false)
                }.onFailure { error ->
                    // Parking performs its own rollback; keep the requested app switch usable.
                    NeXtepLog.warn("top_apps", "Unable to auto-minimize task=${currentMain.taskId}", error)
                }
            }

            if (existing != null && existing.windowingMode == WINDOWING_MODE_PINNED && openDockedPip(existing.taskId)) {
                minimizePreviousMain()
                onTasksChanged()
            } else if (existing != null && existing.windowingMode != WINDOWING_MODE_PINNED) {
                val sourceSlot = slotRecords.indexOfFirst { record ->
                    (record.state as? SlotState.Occupied)?.taskId == existing.taskId
                }
                val sourceLayout = sourceSlot.takeIf { it >= 0 }
                    ?.let { slotRecords[it].originalLayout }
                    ?: defaultMainLayout(existing.resizeMode)
                if (existing.displayId != Display.DEFAULT_DISPLAY) {
                    ActivityTaskManagerCompat.setTaskResizeable(
                        existing.taskId,
                        TASK_RESIZE_MODE_RESIZEABLE,
                    ).getOrThrow()
                    moveTaskToDisplayAndWait(
                        existing.taskId,
                        Display.DEFAULT_DISPLAY,
                    )
                    restoreTaskLayout(existing, sourceLayout, restoreResizeMode = false)
                }
                if (sourceSlot >= 0) {
                    slotRecords[sourceSlot].retainedTaskId = null
                    slotRecords[sourceSlot].pendingComponent = null
                    slotRecords[sourceSlot].pendingAttempts = 0
                    slotRecords[sourceSlot].originalLayout = null
                    slotRecords[sourceSlot].migrationRecoveryTask = null
                    slotRecords[sourceSlot].migrationRecoveryDeadline = 0L
                    slotRecords[sourceSlot].migrationRecoveryAttempts = 0
                    slotRecords[sourceSlot].mismatchSince = 0L
                    val displayId = slots[sourceSlot].displayId()
                    setState(
                        sourceSlot,
                        displayId?.let(SlotState::Ready) ?: SlotState.Empty,
                        "top app promoted from slot",
                    )
                }
                taskRepository.bringTaskToFront(existing.taskId).getOrThrow()
                minimizePreviousMain()
                mainTaskPresenter.presentTask(existing.taskId, geometryProvider()).getOrThrow()
            } else {
                UserTargetedActivityLauncher.start(applicationContext, normalized).getOrThrow()
                minimizePreviousMain()
                val generation = mainSelectionGeneration
                handler.postDelayed({
                    presentLaunchedMain(component, attempt = 1, generation = generation,
                        targetUser = normalized.targetUser())
                }, MAIN_LAUNCH_POLL_MS)
            }
        }
    }

    /** Select by task identity, never by package, so separate cards keep their back stacks. */
    fun openRecentInMain(selected: SelectedRecentTask, autoMinimizeCurrent: Boolean = false): Result<Unit> {
        ensureMainThread()
        if (!active || suspended) return Result.failure(IllegalStateException("Workspace is unavailable"))
        if (transitionInProgress || recentSelectionPending) {
            pendingSelection = { openRecentInMain(selected, autoMinimizeCurrent) }
            return Result.success(Unit)
        }
        return runTransition("recent task main=${selected.taskId}") {
            val retained = taskRepository.recentTasks(selected.userId).getOrThrow().firstOrNull {
                it.taskId == selected.taskId && it.baseComponent.packageName == selected.component.packageName
            } ?: error("Recent task was removed")
            val sourceSlot = slotRecords.indexOfFirst {
                (it.state as? SlotState.Occupied)?.taskId == retained.taskId
            }
            if (sourceSlot >= 0) {
                val live = checkNotNull(taskRepository.findTask(retained.taskId))
                check(live.userId == selected.userId && live.component.packageName == selected.component.packageName)
                swapWithMain(sourceSlot, slotRecords[sourceSlot].state as SlotState.Occupied)
                return@runTransition
            }
            val previous = taskRepository.foregroundTask()
            val live = taskRepository.findTask(retained.taskId) ?: run {
                taskRepository.restoreRecentTask(retained.taskId, Display.DEFAULT_DISPLAY).getOrThrow()
                checkNotNull(taskRepository.findTask(retained.taskId)) { "Restored task is not yet available" }
            }
            check(live.userId == selected.userId && live.component.packageName == selected.component.packageName)
            check(isExchangeableMainTask(live)) { "Recent task is no longer on the main display" }
            taskRepository.bringTaskToFront(live.taskId).getOrThrow()
            if (autoMinimizeCurrent && previous != null && previous.taskId != live.taskId &&
                isExchangeableMainTask(previous)) {
                val running = taskRepository.runningTasks()
                val index = slotRecords.indexOfFirst { record ->
                    val ready = record.state as? SlotState.Ready ?: return@indexOfFirst false
                    record.pendingComponent == null && record.retainedTaskId == null &&
                        !shouldRecoverMigratedTask(record) && running.none { it.displayId == ready.displayId }
                }
                if (index >= 0) runCatching {
                    val task = checkNotNull(taskRepository.findTask(previous.taskId))
                    parkMainTaskInSlot(index, slotRecords[index].state as SlotState.Ready, task, leaveOverview = false)
                }.onFailure { NeXtepLog.warn("recent_tasks", "Unable to minimize previous main task", it) }
            }
            mainTaskPresenter.presentTask(live.taskId, geometryProvider()).getOrThrow()
        }
    }

    fun onRecentTaskDropped(slotIndex: Int, selected: SelectedRecentTask): Boolean {
        ensureMainThread()
        if (!validActiveSlot(slotIndex) || recentSelectionPending || activeDrag != null) return false
        val ready = slotRecords[slotIndex].state as? SlotState.Ready ?: return false
        if (slotRecords[slotIndex].pendingComponent != null || slotRecords[slotIndex].retainedTaskId != null) return false
        return runTransition("drop recent task=${selected.taskId} slot=$slotIndex") {
            check(slotRecords[slotIndex].state == ready && slots[slotIndex].displayId() == ready.displayId)
            assignRecentTask(slotIndex, ready, selected)
        }.onFailure {
            showMessage(AppLanguage.string(applicationContext, R.string.recent_add_failed))
        }.isSuccess
    }

    internal fun openMediaInMain(session: android.media.session.MediaController): Result<Unit> {
        ensureMainThread()
        if (!active || suspended) {
            return Result.failure(IllegalStateException("Workspace transition is busy"))
        }
        if (transitionInProgress || recentSelectionPending) {
            pendingSelection = { openMediaInMain(session) }
            return Result.success(Unit)
        }
        return runCatching {
            val pendingIntent = session.sessionActivity
            val targetUser = pendingIntent?.creatorUserHandle ?: android.os.Process.myUserHandle()
            val userId = io.github.lujinxin.nextep.framework.TaskInfoCompat.userIdentifier(targetUser)
            val sourceSlot = slotRecords.indexOfFirst { record ->
                val occupied = record.state as? SlotState.Occupied ?: return@indexOfFirst false
                userId != null && occupied.component.packageName == session.packageName &&
                    taskRepository.findTask(occupied.taskId)?.userId == userId
            }
            if (sourceSlot >= 0) {
                val occupied = slotRecords[sourceSlot].state as SlotState.Occupied
                runTransition("media swap slot=$sourceSlot task=${occupied.taskId}", mainSlotIndex = sourceSlot) {
                    swapWithMain(sourceSlot, occupied)
                }.getOrThrow()
                return@runCatching
            }
            val launcherIntent = packageManager.getLaunchIntentForPackage(session.packageName)
                ?.putExtra(TriggerBroadcastContract.EXTRA_TARGET_USER, targetUser)
            if (launcherIntent != null) {
                openInMain(launcherIntent).getOrThrow()
                return@runCatching
            }
            // Some playback sessions expose a player activity without a launcher entry.
            checkNotNull(pendingIntent) { "Media app has no launch target" }
            check(pendingIntent.isActivity) { "Media session launch target is not an Activity" }
            runTransition("media session main package=${session.packageName}") {
                val options = android.app.ActivityOptions.makeBasic().apply { setLaunchDisplayId(Display.DEFAULT_DISPLAY) }
                pendingIntent.send(applicationContext, 0, null, null, null, null, options.toBundle())
                handler.postDelayed({ reconcileForeground("media session launched") }, MAIN_LAUNCH_POLL_MS)
            }.getOrThrow()
        }
    }

    fun openExternalInMain(sourceIntent: Intent): Result<Unit> {
        ensureMainThread()
        if (!active || suspended) {
            return Result.failure(IllegalStateException("Workspace transition is busy"))
        }
        if (transitionInProgress || recentSelectionPending) {
            val selected = Intent(sourceIntent)
            pendingSelection = { openExternalInMain(selected) }
            return Result.success(Unit)
        }
        val normalized = normalizeExternalIntent(sourceIntent)
            ?: return Result.failure(IllegalArgumentException("External content has no Activity"))
        val component = checkNotNull(normalized.component)
        return runTransition("open external component=$component") {
            UserTargetedActivityLauncher.start(applicationContext, normalized).getOrThrow()
            val generation = mainSelectionGeneration
            handler.postDelayed({
                presentLaunchedMain(component, attempt = 1, generation = generation,
                    targetUser = normalized.targetUser())
            }, MAIN_LAUNCH_POLL_MS)
        }
    }

    fun openFromLauncher(sourceIntent: Intent): Result<Unit> {
        ensureMainThread()
        if (!active) return Result.failure(IllegalStateException("Workspace is inactive"))
        val normalized = normalizeLaunchIntent(sourceIntent)
            ?: return Result.failure(IllegalArgumentException("App does not resolve to a launcher Activity"))
        val component = checkNotNull(normalized.component)
        val existing = findLaunchTask(component, normalized.targetUser())
        val sourceSlot = existing?.let { task ->
            slotRecords.indexOfFirst { record ->
                (record.state as? SlotState.Occupied)?.taskId == task.taskId
            }
        } ?: -1
        if (sourceSlot >= 0) {
            onSlotClicked(sourceSlot)
            NeXtepLog.info(
                "launcher_redirect",
                "Converted repeated launch into slot exchange slot=$sourceSlot taskId=${existing?.taskId}",
            )
            return Result.success(Unit)
        }
        return openInMain(normalized)
    }

    private fun presentLaunchedMain(component: ComponentName, attempt: Int, generation: Int,
        targetUser: android.os.UserHandle? = null) {
        if (!active || suspended || generation != mainSelectionGeneration) return
        val launched = findLaunchTask(component, targetUser)
            ?.takeIf { it.displayId == Display.DEFAULT_DISPLAY && it.windowingMode != WINDOWING_MODE_PINNED }
        if (launched == null) {
            if (attempt < MAX_MAIN_LAUNCH_POLLS) {
                handler.postDelayed(
                    { presentLaunchedMain(component, attempt + 1, generation, targetUser) },
                    MAIN_LAUNCH_POLL_MS,
                )
            } else {
                NeXtepLog.warn(
                    "top_apps",
                    "Main task did not appear component=$component attempts=$attempt",
                )
            }
            return
        }
        if (taskRepository.foregroundTask()?.taskId != launched.taskId) return
        mainTaskPresenter.presentTask(launched.taskId, geometryProvider())
            .onFailure { error ->
                NeXtepLog.error(
                    "top_apps",
                    "Main presentation failed taskId=${launched.taskId}",
                    error,
                )
            }
    }

    internal fun controlAreaAppCandidate(): TaskRepository.TaskSnapshot? {
        if (!active || suspended || transitionInProgress || recentSelectionPending || activeDrag != null) return null
        val task = taskRepository.foregroundTask()?.takeIf(::isExchangeableMainTask) ?: return null
        // Keep the game as the return/recovery target when its SDK opens a login activity.
        return if (task.component == task.baseComponent) task
        else task.copy(component = task.baseComponent).takeIf(::isExchangeableMainTask)
    }

    internal fun moveAppToControlArea(
        task: TaskRepository.TaskSnapshot,
        displayId: Int,
        geometry: SlotGeometry,
    ): Result<Unit> = runCatching {
        ensureMainThread()
        check(displayId > Display.DEFAULT_DISPLAY && controlAreaAppCandidate()?.taskId == task.taskId)
        checkNotNull(task.token)
        if (task.resizeMode != null && task.resizeMode != TASK_RESIZE_MODE_RESIZEABLE) {
            ActivityTaskManagerCompat.setTaskResizeable(task.taskId, TASK_RESIZE_MODE_RESIZEABLE).getOrThrow()
        }
        moveTaskToDisplayAndWait(task.taskId, displayId, allowTaskExit = true)
        mainTaskPresenter.restoreForMove(task.taskId).getOrThrow()
        // Fullscreen already inherits the destination display. A second layout transaction
        // can restart a game again while it is handling the display change.
        val moved = taskRepository.findTask(task.taskId)
        if (moved != null && moved.displayId == displayId &&
            (moved.densityDpi != geometry.densityDpi || moved.windowingMode != task.windowingMode)) {
            WindowContainerTransactionCompat.applyTaskLayout(
                checkNotNull(moved.token), Rect(), geometry.densityDpi, task.windowingMode,
            ).getOrThrow()
        }
        mainTaskPresenter.reconcileForeground(geometryProvider()).onFailure {
            NeXtepLog.warn("control_app", "Unable to reconcile the main window after moving the app", it)
        }
    }

    internal fun recoverControlAreaApp(task: TaskRepository.TaskSnapshot, displayId: Int): Result<Unit> = runCatching {
        ensureMainThread()
        check(active && !suspended && !transitionInProgress && displayId > Display.DEFAULT_DISPLAY)
        // Only after a confirmed migration loss. Never steal another copy or launch over a replacement.
        val running = taskRepository.queryRunningTasks().getOrThrow()
        if (running.any { it.displayId == displayId || it.taskId == task.taskId || it.sameBaseApp(task) }) {
            return@runCatching
        }
        val intent = checkNotNull(recoveryLaunchIntent(task, allowLauncherFallback = true))
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
        UserTargetedActivityLauncher.start(applicationContext, intent, options.toBundle()).getOrThrow()
        NeXtepLog.warn("control_app", "Relaunched lost app taskId=${task.taskId} on display=$displayId")
    }

    internal fun returnControlAreaApp(
        task: TaskRepository.TaskSnapshot,
        displayId: Int,
        foreground: Boolean,
    ): Result<Unit> = runCatching {
        ensureMainThread()
        check(displayId > Display.DEFAULT_DISPLAY)
        if (foreground) check(active && !suspended && !transitionInProgress && !recentSelectionPending && activeDrag == null)
        val tasks = taskRepository.queryRunningTasks().getOrThrow()
        val current = tasks.firstOrNull { it.taskId == task.taskId && it.userId == task.userId }
        if (foreground) check(current?.displayId == displayId || current?.displayId == Display.DEFAULT_DISPLAY) {
            "App task ${task.taskId} is unavailable for return"
        }
        // An app can launch a second task on its display. Park those before removing the display.
        tasks.filter { it.displayId == displayId && it.taskId != task.taskId }.forEach { other ->
            val layout = defaultMainLayout(other.resizeMode)
            WindowContainerTransactionCompat.parkInDefaultDisplay(
                checkNotNull(other.token), Rect(), layout.densityDpi, layout.windowingMode,
            ).getOrThrow()
        }
        if (current?.displayId == displayId) {
            if (foreground) {
                moveTaskToDisplayAndWait(task.taskId, Display.DEFAULT_DISPLAY, allowTaskExit = true) {
                    // A game can relaunch on every configuration change. Apply its
                    // main-display configuration in the same transaction as reparenting.
                    runCatching {
                        WindowContainerTransactionCompat.promoteToDefaultDisplay(
                            checkNotNull(current.token), task.densityDpi, task.windowingMode,
                        ).getOrThrow()
                    }.recoverCatching { error ->
                        val latest = taskRepository.findTask(task.taskId)
                        if (latest?.displayId == displayId && latest.userId == task.userId) {
                            NeXtepLog.warn("control_app", "Combined return unavailable; moving task directly", error)
                            ActivityTaskManagerCompat.moveTaskToDisplay(task.taskId, Display.DEFAULT_DISPLAY).getOrThrow()
                        } else if (latest != null && (latest.displayId != Display.DEFAULT_DISPLAY || latest.userId != task.userId)) {
                            throw error
                        }
                    }
                }
            } else {
                WindowContainerTransactionCompat.parkInDefaultDisplay(
                    checkNotNull(current.token), Rect(), task.densityDpi, task.windowingMode,
                ).getOrThrow()
            }
        }
        val remaining = taskRepository.queryRunningTasks().getOrThrow()
        check(remaining.none { it.displayId == displayId }) { "App tasks still on display $displayId" }
        val returned = remaining.firstOrNull { it.taskId == task.taskId &&
            it.displayId == Display.DEFAULT_DISPLAY && it.userId == task.userId }
        if (foreground) {
            clearPromotedTaskRecovery()
            promotedRecoveryTask = task
            promotedRecoveryDeadline = SystemClock.uptimeMillis() + MIGRATION_RECOVERY_WINDOW_MS
            schedulePromotedTaskRecovery(returningControlAreaApp = true)
        }
        if (returned != null) runCatching {
            if (!returned.vendorWindowed && returned.windowingMode == task.windowingMode &&
                returned.densityDpi != task.densityDpi) {
                WindowContainerTransactionCompat.applyTaskLayout(
                    checkNotNull(returned.token), Rect(), task.densityDpi, task.windowingMode,
                ).getOrThrow()
            }
            task.resizeMode?.takeIf { it != returned.resizeMode }?.let {
                ActivityTaskManagerCompat.setTaskResizeable(task.taskId, it).getOrThrow()
            }
            if (foreground) {
                if (taskRepository.foregroundTask()?.taskId != task.taskId) {
                    taskRepository.bringTaskToFront(task.taskId).getOrThrow()
                }
                mainTaskPresenter.presentTask(task.taskId, geometryProvider()).getOrThrow()
            }
        }.onFailure { error ->
            if (!foreground || taskRepository.findTask(task.taskId) != null) throw error
            NeXtepLog.warn("control_app", "App exited while its main window was being restored", error)
        }
    }

    fun slotStates(): List<SlotState> = slotRecords.map { it.state }

    override fun onDisplayReady(slotIndex: Int, displayId: Int) {
        ensureMainThread()
        if (!active) return
        validateExitedTasks()
        setState(slotIndex, SlotState.Ready(displayId), "display ready")
        val retainedTaskId = slotRecords[slotIndex].retainedTaskId
        if (retainedTaskId != null) {
            val exited = slotRecords[slotIndex].exitTask
            if (exited != null && taskRepository.findTask(retainedTaskId) == null) {
                taskRepository.restoreRecentTask(retainedTaskId, displayId).onFailure {
                    NeXtepLog.warn("slot_retention", "Recent task restore failed task=$retainedTaskId", it)
                }
            }
            slotRecords[slotIndex].exitTask = null
            val retained = taskRepository.findTask(retainedTaskId)
            if (retained == null) {
                slotRecords[slotIndex].retainedTaskId = null
                slotRecords[slotIndex].originalLayout = null
            } else {
                val wasPresented = mainTaskPresenter.currentTaskId() == retainedTaskId
                runCatching {
                    mainTaskPresenter.restoreForMove(retainedTaskId).getOrThrow()
                    ActivityTaskManagerCompat.setTaskResizeable(
                        retainedTaskId,
                        TASK_RESIZE_MODE_RESIZEABLE,
                    ).getOrThrow()
                    if (retained.displayId != displayId) moveTaskToDisplayAndWait(retainedTaskId, displayId)
                    ensureSlotLayout(slotIndex, retained)
                }
                    .onSuccess {
                        setState(
                            slotIndex,
                            SlotState.Occupied(displayId, retained.taskId, retained.component),
                            "retained task rebound",
                        )
                    }
                    .onFailure { error ->
                        if (wasPresented) {
                            mainTaskPresenter.presentTask(retainedTaskId, geometryProvider())
                                .onFailure(error::addSuppressed)
                        }
                        slotRecords[slotIndex].retainedTaskId = null
                        slotRecords[slotIndex].originalLayout = null
                        setState(
                            slotIndex,
                            SlotState.Failed("restore failed"),
                            "retained task rebind failed: ${error.message}",
                        )
                    }
            }
        }
        handler.postDelayed({ reconcile("display ready") }, SETTLE_DELAY_MS)
    }

    override fun onDisplayReleased(slotIndex: Int, displayId: Int?, reason: String) {
        ensureMainThread()
        setState(slotIndex, SlotState.Empty, "display released id=$displayId reason=$reason")
    }

    override fun onDisplayFailed(slotIndex: Int, message: String) {
        ensureMainThread()
        setState(slotIndex, SlotState.Failed(message), "display failed")
    }

    override fun onStaleOutput(slotIndex: Int, displayId: Int, taskId: Int) {
        ensureMainThread()
        if (!active || suspended || slots[slotIndex].displayId() != displayId) return
        val record = slotRecords[slotIndex]
        val owner = record.migrationRecoveryTask ?: return
        if (owner.taskId != taskId || record.retainedTaskId != taskId || !shouldRecoverMigratedTask(record)) return
        val tasks = taskRepository.queryRunningTasks().getOrNull() ?: return
        val current = tasks.firstOrNull { it.matchesTask(owner) && it.displayId == displayId } ?: return
        if (current.vendorWindowed || current.windowingMode != fullscreenWindowingMode()) return
        // A call activity can still cover the task after reparenting. Reorder
        // only the verified owner, within its own display, before rebinding.
        val covered = tasks.any {
            it.displayId == displayId && it.taskId != taskId && it.visible == true &&
                !it.vendorWindowed && it.windowingMode == current.windowingMode
        }
        if (current.visible == false || covered) {
            WindowContainerTransactionCompat.raiseSlotTask(current.token ?: return).onFailure {
                NeXtepLog.warn("slot_coordinator", "Unable to raise exchanged task slot=$slotIndex task=$taskId", it)
            }
        }
    }

    override fun onSlotClicked(slotIndex: Int) {
        if (!active || suspended || slotIndex !in slots.indices) return
        contentDrag.cancel()
        if (transitionInProgress || recentSelectionPending) {
            val selectedTaskId = (slotRecords[slotIndex].state as? SlotState.Occupied)?.taskId
            pendingSelection = {
                // Keep the tapped app if an in-flight move changes its slot.
                val selectedSlot = if (selectedTaskId == null) slotIndex else
                    slotRecords.indexOfFirst { (it.state as? SlotState.Occupied)?.taskId == selectedTaskId }
                if (selectedSlot >= 0) onSlotClicked(selectedSlot)
            }
            NeXtepLog.info("slot_coordinator", "Queued slot tap slot=$slotIndex")
            return
        }
        if (slotRecords[slotIndex].state is SlotState.Failed) {
            // A failed layout is not necessarily an empty display. Reconcile its
            // actual owner before accepting another task into the visible '+' slot.
            reconcile("retry failed slot tap")
        }
        if (slotRecords[slotIndex].state == SlotState.Empty) slots[slotIndex].activate()
        when (val state = slotRecords[slotIndex].state) {
            is SlotState.Occupied -> runTransition(
                "swap slot=$slotIndex taskId=${state.taskId}",
                mainSlotIndex = slotIndex,
            ) {
                swapWithMain(slotIndex, state)
            }
            is SlotState.Ready -> {
                if (slotRecords[slotIndex].pendingComponent != null) return
                val mainTask = taskRepository.foregroundTask()
                val homePackage = TriggerBroadcastContract.resolveHomePackage(applicationContext)
                // During overview, the app behind Launcher can still lead the running-task list.
                if (RecentTaskSelectionContract.supportsLauncher(homePackage) ||
                    (mainTask != null && mainTask.component.packageName == homePackage)
                ) {
                    requestRecentTask(slotIndex, state, mainTask?.taskId)
                } else {
                    parkForegroundTask(slotIndex, state, mainTask)
                }
            }
            SlotState.Empty, is SlotState.Failed ->
                showMessage(AppLanguage.string(applicationContext, R.string.window_layout_pending))
        }
    }

    private fun parkForegroundTask(
        slotIndex: Int,
        ready: SlotState.Ready,
        mainTask: TaskRepository.TaskSnapshot?,
    ) {
        if (mainTask == null || !isExchangeableMainTask(mainTask)) {
            showMessage(AppLanguage.string(applicationContext, R.string.window_add_to_slot_hint))
            return
        }
        runTransition(
            "park main taskId=${mainTask.taskId} slot=$slotIndex",
            mainSlotIndex = slotIndex,
        ) {
            parkMainTaskInSlot(slotIndex, ready, mainTask)
        }
    }

    private fun requestRecentTask(slotIndex: Int, ready: SlotState.Ready, foregroundTaskId: Int?) {
        pendingSelection = null
        recentSelectionPending = true
        val generation = ++recentSelectionGeneration
        slots.forEach { it.view.setBusy(true) }
        RecentTaskSelectionContract.query(applicationContext) { selection ->
            if (generation != recentSelectionGeneration) return@query
            recentSelectionPending = false
            dispatchPendingSelection()
            if (!active || suspended) return@query
            slots.forEach { it.view.setBusy(false) }
            // A more recent selection supersedes this asynchronous overview query.
            if (pendingSelection != null) return@query
            // Reject a delayed result after another app took the foreground or
            // this slot/display was repurposed by another workspace operation.
            val foregroundTask = taskRepository.foregroundTask()
            val record = slotRecords[slotIndex]
            if (record.state != ready || slots[slotIndex].displayId() != ready.displayId ||
                record.pendingComponent != null || foregroundTask?.taskId != foregroundTaskId || transitionInProgress
            ) return@query
            when (selection) {
                RecentTaskSelection.NotVisible -> parkForegroundTask(slotIndex, ready, foregroundTask)
                is RecentTaskSelection.Unavailable -> showMessage(selection.message)
                is RecentTaskSelection.Selected -> runTransition(
                    "center recent task=${selection.task.taskId} slot=$slotIndex",
                ) { assignRecentTask(slotIndex, ready, selection.task) }.onFailure {
                    showMessage(AppLanguage.string(applicationContext, R.string.recent_add_failed))
                }
            }
        }
    }

    private fun assignRecentTask(slotIndex: Int, ready: SlotState.Ready, selected: SelectedRecentTask) {
        val retained = taskRepository.recentTasks(selected.userId).getOrThrow()
            .firstOrNull { it.taskId == selected.taskId && it.baseComponent.packageName == selected.component.packageName }
            ?: error("Selected recent task changed or was removed")
        val live = taskRepository.findTask(retained.taskId)
        if (live != null) {
            check(live.userId == selected.userId) { "Selected task user changed" }
            // ColorOS includes tasks on our virtual displays in overview. Move
            // that exact task between slots instead of rejecting it or launching
            // a second instance. The destination is still the queried empty slot.
            val sourceSlot = slotRecords.indexOfFirst { record ->
                (record.state as? SlotState.Occupied)?.taskId == live.taskId
            }
            if (sourceSlot >= 0) {
                check(sourceSlot != slotIndex && slots[sourceSlot].displayId() == live.displayId) {
                    "Selected slot task changed"
                }
                swapSlots(sourceSlot, slotIndex)
                return
            }
            check(isExchangeableMainTask(live)) {
                "Selected task is no longer on the default display"
            }
            parkMainTaskInSlot(slotIndex, ready, live, leaveOverview = false)
            return
        }
        // Restore the exact retained task, including its user and back stack; do not
        // launch by package (that could open a different card or a fresh Activity).
        val record = slotRecords[slotIndex]
        var restored: TaskRepository.TaskSnapshot? = null
        var original = defaultMainLayout(null)
        try {
            taskRepository.restoreRecentTask(retained.taskId, ready.displayId).getOrThrow()
            val task = checkNotNull(taskRepository.findTask(retained.taskId)) { "Restored task is unavailable" }
            restored = task
            check(task.userId == selected.userId && task.component.packageName == selected.component.packageName)
            original = defaultMainLayout(task.resizeMode)
            ActivityTaskManagerCompat.setTaskResizeable(task.taskId, TASK_RESIZE_MODE_RESIZEABLE).getOrThrow()
            if (task.displayId != ready.displayId) moveTaskToDisplayAndWait(task.taskId, ready.displayId)
            record.originalLayout = original
            ensureSlotLayout(slotIndex, task, original)
            record.retainedTaskId = task.taskId
            setState(slotIndex, SlotState.Occupied(ready.displayId, task.taskId, task.component), "center recent restored")
        } catch (error: Throwable) {
            record.originalLayout = null
            record.retainedTaskId = null
            restored?.let { task ->
                runCatching {
                    WindowContainerTransactionCompat.parkInDefaultDisplay(
                        checkNotNull(task.token), original.defaultDisplayBounds(), original.densityDpi, original.windowingMode,
                    ).getOrThrow()
                    original.resizeMode?.let { mode ->
                        ActivityTaskManagerCompat.setTaskResizeable(task.taskId, mode).getOrThrow()
                    }
                }.onFailure(error::addSuppressed)
            }
            throw error
        }
    }

    private fun showMessage(message: String) {
        android.widget.Toast.makeText(applicationContext, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    override fun onIntentDropped(slotIndex: Int, intent: Intent): Boolean {
        if (!validActiveSlot(slotIndex)) return false
        return assignIntent(slotIndex, intent).isSuccess
    }

    override fun onSlotDragStarting(drag: SlotTaskDrag): Boolean {
        if (!active || suspended || transitionInProgress || recentSelectionPending || activeDrag != null ||
            !matchesDrag(drag)
        ) return false
        contentDrag.cancel()
        activeDrag = drag
        onDragActiveChanged(true)
        return true
    }

    override fun onSlotDragEnded() {
        activeDrag = null
        onDragActiveChanged(false)
    }

    override fun onSlotDragStarted(source: TaskSwitcherView, drag: SlotTaskDrag) = onInternalSlotDrag(source, drag)
    override fun onSlotDragTouch(source: android.view.View, event: android.view.MotionEvent) = onInternalDragTouch(source, event)

    override fun onContentDragEvent(slotIndex: Int, event: DragEvent): Boolean = contentDrag.onDragEvent(slotIndex, event)

    private fun exchangeContentDragTasks(
        slotIndex: Int,
        mainTaskId: Int,
        slotTaskId: Int,
        onFinished: (Boolean) -> Unit,
    ): Boolean {
        if (!validActiveSlot(slotIndex) || recentSelectionPending || activeDrag != null) return false
        val occupied = slotRecords[slotIndex].state as? SlotState.Occupied ?: return false
        if (occupied.taskId != slotTaskId || taskRepository.foregroundTask()?.taskId != mainTaskId) return false
        // The user has released the content on this slot. Reuse the native task
        // exchange, then open that app's ACTION_SEND page in this same task.
        runTransition("content drag slot=$slotIndex task=$slotTaskId", mainSlotIndex = slotIndex,
            onFinished = onFinished) {
            swapWithMain(slotIndex, occupied)
        }
        return true
    }

    override fun onSlotBackgroundSwiped(drag: SlotTaskDrag) = dismissDraggedSlot(drag)

    /** Return below existing tasks in one transaction, keeping the main app and
     * overview visible. This releases slot ownership without closing the task. */
    fun dismissDraggedSlot(drag: SlotTaskDrag): Boolean {
        if (activeDrag != drag || !matchesDrag(drag) || !active || suspended || recentSelectionPending) return false
        return runTransition("background slot=${drag.slotIndex} task=${drag.taskId}") {
            val task = checkNotNull(taskRepository.findTask(drag.taskId))
            val record = slotRecords[drag.slotIndex]
            val layout = record.originalLayout ?: defaultMainLayout(task.resizeMode)
            try {
                WindowContainerTransactionCompat.parkInDefaultDisplay(
                    checkNotNull(task.token), layout.defaultDisplayBounds(), layout.densityDpi, layout.windowingMode,
                ).getOrThrow()
                check(taskRepository.findTask(task.taskId)?.displayId == Display.DEFAULT_DISPLAY)
                layout.resizeMode?.let { ActivityTaskManagerCompat.setTaskResizeable(task.taskId, it).getOrThrow() }
                record.exitTask = null
                updateDraggedSlot(drag.slotIndex, SlotState.Ready(drag.displayId), null)
                showMessage(AppLanguage.string(applicationContext, R.string.window_backgrounded))
            } catch (error: Throwable) {
                runCatching {
                    moveTaskToDisplayAndWait(task.taskId, drag.displayId)
                    ensureSlotLayout(drag.slotIndex, task, layout)
                }.onFailure(error::addSuppressed)
                throw error
            }
        }.isSuccess
    }

    override fun onSlotDropped(slotIndex: Int, drag: SlotTaskDrag): Boolean {
        if (activeDrag != drag || !validActiveSlot(slotIndex) || !matchesDrag(drag)) return false
        if (slotIndex == drag.slotIndex) return true
        val target = slotRecords[slotIndex].state
        if (target !is SlotState.Ready && target !is SlotState.Occupied) return false
        return runTransition("drag slot=${drag.slotIndex} to slot=$slotIndex", drag to slotIndex) {
            check(matchesDrag(drag) && slotRecords[slotIndex].state == target) { "Drag target changed" }
            swapSlots(drag.slotIndex, slotIndex)
        }.isSuccess
    }

    fun dropSlotIntoMain(drag: SlotTaskDrag): Boolean {
        if (activeDrag != drag || !matchesDrag(drag) || !active || suspended || recentSelectionPending) return false
        val mainTaskId = taskRepository.foregroundTask()?.taskId
        return runTransition("drag slot=${drag.slotIndex} to main", drag to null) {
            check(matchesDrag(drag) && taskRepository.foregroundTask()?.taskId == mainTaskId) { "Main task changed during drag" }
            swapWithMain(drag.slotIndex, slotRecords[drag.slotIndex].state as SlotState.Occupied)
        }.isSuccess
    }

    private fun matchesDrag(drag: SlotTaskDrag): Boolean {
        val state = slotRecords.getOrNull(drag.slotIndex)?.state as? SlotState.Occupied ?: return false
        return state.taskId == drag.taskId && state.displayId == drag.displayId &&
            slots[drag.slotIndex].displayId() == drag.displayId &&
            taskRepository.findTask(drag.taskId)?.displayId == drag.displayId
    }

    fun cancelPendingExchange() {
        contentDrag.cancel()
        if (!visualTransitionPending) return
        transitionGeneration += 1
        visualTransitionPending = false
        transitionInProgress = false
        pendingSelection = null
        slots.forEach { it.view.setBusy(suspended || recentSelectionPending) }
    }

    private fun swapSlots(sourceIndex: Int, targetIndex: Int) {
        val sourceState = slotRecords[sourceIndex].state as SlotState.Occupied
        val targetState = slotRecords[targetIndex].state
        val sourceTask = checkNotNull(taskRepository.findTask(sourceState.taskId))
        val targetOccupied = targetState as? SlotState.Occupied
        val targetTask = targetOccupied?.let { checkNotNull(taskRepository.findTask(it.taskId)) }
        val targetDisplay = checkNotNull(slots[targetIndex].displayId())
        check(sourceTask.displayId == sourceState.displayId)
        check(targetTask == null || targetTask.displayId == targetDisplay)
        val sourceRecord = slotRecords[sourceIndex]
        val targetRecord = slotRecords[targetIndex]
        val sourceLayout = sourceRecord.originalLayout ?: defaultMainLayout(sourceTask.resizeMode)
        val targetLayout = targetTask?.let { targetRecord.originalLayout ?: defaultMainLayout(it.resizeMode) }
        try {
            // Both tasks stay on virtual displays; no temporary foreground app is
            // exposed on display 0. Preview frames cover the intermediate reparent.
            if (targetTask != null) moveTaskToDisplayAndWait(targetTask.taskId, sourceState.displayId)
            moveTaskToDisplayAndWait(sourceTask.taskId, targetDisplay)
            targetRecord.originalLayout = sourceLayout
            ensureSlotLayout(targetIndex, sourceTask, sourceLayout)
            if (targetTask != null) {
                sourceRecord.originalLayout = targetLayout
                ensureSlotLayout(sourceIndex, targetTask, targetLayout)
            }
            updateDraggedSlot(targetIndex, SlotState.Occupied(targetDisplay, sourceTask.taskId, sourceTask.component), sourceLayout)
            updateDraggedSlot(sourceIndex, if (targetTask != null) {
                SlotState.Occupied(sourceState.displayId, targetTask.taskId, targetTask.component)
            } else SlotState.Ready(sourceState.displayId), targetLayout)
        } catch (error: Throwable) {
            runCatching {
                moveTaskToDisplayAndWait(sourceTask.taskId, sourceState.displayId)
                sourceRecord.originalLayout = sourceLayout
                ensureSlotLayout(sourceIndex, sourceTask, sourceLayout)
            }.onFailure(error::addSuppressed)
            if (targetTask != null) runCatching {
                moveTaskToDisplayAndWait(targetTask.taskId, targetDisplay)
                targetRecord.originalLayout = targetLayout
                ensureSlotLayout(targetIndex, targetTask, targetLayout)
            }.onFailure(error::addSuppressed)
            updateDraggedSlot(sourceIndex, sourceState, sourceLayout)
            updateDraggedSlot(targetIndex, targetState, targetLayout)
            throw error
        }
    }

    private fun updateDraggedSlot(index: Int, state: SlotState, layout: TaskLayout?) {
        val record = slotRecords[index]
        record.retainedTaskId = (state as? SlotState.Occupied)?.taskId
        record.originalLayout = if (state is SlotState.Occupied) layout else null
        record.pendingComponent = null
        record.pendingAttempts = 0
        record.migrationRecoveryTask = null
        record.migrationRecoveryDeadline = 0L
        record.migrationRecoveryAttempts = 0
        record.mismatchSince = 0L
        setState(index, state, "drag exchange")
    }

    private fun assignIntent(slotIndex: Int, sourceIntent: Intent): Result<Unit> {
        if (!validActiveSlot(slotIndex)) {
            return Result.failure(IllegalStateException("Slot $slotIndex is unavailable"))
        }
        val normalized = normalizeLaunchIntent(sourceIntent)
            ?: return Result.failure(IllegalArgumentException("Drop does not resolve to an App"))
        val component = checkNotNull(normalized.component)
        if (slotRecords[slotIndex].pendingComponent != null) {
            return Result.failure(IllegalStateException("Slot $slotIndex launch is pending"))
        }
        val targetDisplayId = slots[slotIndex].displayId()
            ?: return Result.failure(IllegalStateException("Slot $slotIndex display is pending"))
        val existing = findLaunchTask(component, normalized.targetUser())
        val occupied = slotRecords[slotIndex].state as? SlotState.Occupied

        if (existing?.displayId == targetDisplayId) {
            val layoutResult = runCatching { ensureSlotLayout(slotIndex, existing) }
            if (layoutResult.isFailure) {
                return Result.failure(checkNotNull(layoutResult.exceptionOrNull()))
            }
            slotRecords[slotIndex].retainedTaskId = existing.taskId
            setState(
                slotIndex,
                SlotState.Occupied(targetDisplayId, existing.taskId, existing.component),
                "drop matched target task",
            )
            return Result.success(Unit)
        }

        if (occupied != null) {
            val foreground = taskRepository.foregroundTask()
            if (existing != null && foreground?.taskId == existing.taskId) {
                return runTransition("drop main into occupied slot=$slotIndex", mainSlotIndex = slotIndex) {
                    swapWithMain(slotIndex, occupied)
                }
            }
            slots[slotIndex].view.showState(occupied)
            return Result.failure(IllegalStateException("Slot $slotIndex is occupied"))
        }

        if (existing != null) {
            return runTransition("move dropped taskId=${existing.taskId} slot=$slotIndex") {
                val wasPresented = mainTaskPresenter.currentTaskId() == existing.taskId
                val sourceSlot = slotRecords.indexOfFirst { record ->
                    (record.state as? SlotState.Occupied)?.taskId == existing.taskId
                }
                var restoredTask = existing
                var originalLayout = sourceSlot.takeIf { it >= 0 }
                    ?.let { slotRecords[it].originalLayout }
                    ?: defaultMainLayout(existing.resizeMode)
                var moved = false
                try {
                    mainTaskPresenter.restoreForMove(existing.taskId).getOrThrow()
                    restoredTask = taskRepository.findTask(existing.taskId) ?: existing
                    originalLayout = if (sourceSlot >= 0) {
                        slotRecords[sourceSlot].originalLayout
                    } else {
                        restoredTask.toLayout()
                    } ?: defaultMainLayout(restoredTask.resizeMode)
                    ActivityTaskManagerCompat.setTaskResizeable(
                        existing.taskId,
                        TASK_RESIZE_MODE_RESIZEABLE,
                    ).getOrThrow()
                    moveTaskToDisplayAndWait(existing.taskId, targetDisplayId)
                    moved = true
                    slotRecords[slotIndex].originalLayout = originalLayout
                    ensureSlotLayout(slotIndex, restoredTask, originalLayout)
                } catch (error: Throwable) {
                    slotRecords[slotIndex].originalLayout = null
                    if (moved) {
                        runCatching {
                            moveTaskToDisplayAndWait(
                                existing.taskId,
                                existing.displayId,
                            )
                            if (sourceSlot >= 0) {
                                ensureSlotLayout(sourceSlot, restoredTask, originalLayout)
                            } else {
                                restoreTaskLayout(restoredTask, originalLayout)
                            }
                        }.onFailure(error::addSuppressed)
                    }
                    if (wasPresented) {
                        mainTaskPresenter.presentTask(existing.taskId, geometryProvider())
                            .onFailure(error::addSuppressed)
                    }
                    throw error
                }
                if (sourceSlot >= 0 && sourceSlot != slotIndex) {
                    clearSlotAssignment(sourceSlot)
                    val sourceDisplayId = slots[sourceSlot].displayId()
                    setState(
                        sourceSlot,
                        sourceDisplayId?.let { SlotState.Ready(it) } ?: SlotState.Empty,
                        "task moved to another slot",
                    )
                }
                slotRecords[slotIndex].retainedTaskId = existing.taskId
                setState(
                    slotIndex,
                    SlotState.Occupied(targetDisplayId, existing.taskId, existing.component),
                    "existing task assigned",
                )
            }
        }

        slotRecords[slotIndex].pendingComponent = component
        slotRecords[slotIndex].pendingAttempts = 0
        slots[slotIndex].view.showWaiting()
        return runTransition("launch component=$component slot=$slotIndex") {
            try {
                slots[slotIndex].launch(normalized).getOrThrow()
                handler.postDelayed({ reconcile("launch requested") }, SETTLE_DELAY_MS)
            } catch (error: Throwable) {
                slotRecords[slotIndex].pendingComponent = null
                setState(
                    slotIndex,
                    SlotState.Failed("launch failed"),
                    error.message ?: "launch failed",
                )
                throw error
            }
        }
    }

    private fun parkMainTaskInSlot(
        slotIndex: Int,
        ready: SlotState.Ready,
        mainTask: TaskRepository.TaskSnapshot,
        leaveOverview: Boolean = true,
    ) {
        val targetDisplayId = slots[slotIndex].displayId()
            ?: error("Slot $slotIndex display is unavailable")
        check(targetDisplayId == ready.displayId) {
            "Slot $slotIndex display changed ${ready.displayId}->$targetDisplayId"
        }
        val record = slotRecords[slotIndex]
        val wasPresented = mainTaskPresenter.currentTaskId() == mainTask.taskId
        var restoredMainTask = mainTask
        var mainOriginalLayout = mainTask.toLayout()
        var preparedForMove = false
        var movedToSlot = false
        try {
            preparedForMove = true
            restoredMainTask = taskRepository.findTask(mainTask.taskId) ?: mainTask
            mainOriginalLayout = restoredMainTask.toLayout()
            if (restoredMainTask.resizeMode != TASK_RESIZE_MODE_RESIZEABLE) {
                ActivityTaskManagerCompat.setTaskResizeable(
                    mainTask.taskId,
                    TASK_RESIZE_MODE_RESIZEABLE,
                ).getOrThrow()
            }
            record.migrationRecoveryTask = mainTask
            record.migrationRecoveryDeadline =
                SystemClock.uptimeMillis() + MIGRATION_RECOVERY_WINDOW_MS
            record.migrationRecoveryAttempts = 0
            moveTaskToDisplayAndWait(mainTask.taskId, targetDisplayId)
            movedToSlot = true
            // Never expose the identity-sized task on Display 0 between restore and move.
            // Its logical layout is unchanged by the presentation transform.
            mainTaskPresenter.restoreForMove(mainTask.taskId).getOrThrow()
            record.originalLayout = mainOriginalLayout
            ensureSlotLayout(slotIndex, restoredMainTask, mainOriginalLayout)
            if (leaveOverview) showHomeOnDefaultDisplay()

            slotRecords.forEachIndexed { index, otherRecord ->
                val occupiedTaskId = (otherRecord.state as? SlotState.Occupied)?.taskId
                if (index != slotIndex &&
                    (otherRecord.retainedTaskId == mainTask.taskId ||
                        occupiedTaskId == mainTask.taskId)
                ) {
                    clearSlotAssignment(index)
                    val displayId = slots[index].displayId()
                    setState(
                        index,
                        displayId?.let(SlotState::Ready) ?: SlotState.Empty,
                        "duplicate parked task ownership cleared",
                    )
                }
            }
            record.retainedTaskId = mainTask.taskId
            setState(
                slotIndex,
                SlotState.Occupied(targetDisplayId, mainTask.taskId, mainTask.component),
                "main task parked in empty slot",
            )
        } catch (error: Throwable) {
            val rollbackErrors = mutableListOf<Throwable>()
            record.retainedTaskId = null
            record.originalLayout = null
            record.migrationRecoveryTask = null
            record.migrationRecoveryDeadline = 0L
            record.migrationRecoveryAttempts = 0
            if (preparedForMove) {
                runCatching {
                    if (movedToSlot) {
                        moveTaskToDisplayAndWait(
                            mainTask.taskId,
                            Display.DEFAULT_DISPLAY,
                        )
                    }
                    restoreTaskLayout(restoredMainTask, mainOriginalLayout)
                }.onFailure(rollbackErrors::add)
            }
            if (wasPresented) {
                mainTaskPresenter.presentTask(mainTask.taskId, geometryProvider())
                    .onFailure(rollbackErrors::add)
            }
            if (rollbackErrors.isEmpty()) {
                setState(slotIndex, ready, "empty slot parking rolled back")
            } else {
                setState(
                    slotIndex,
                    SlotState.Failed("rollback failed"),
                    "empty slot parking rollback incomplete",
                )
                rollbackErrors.forEach(error::addSuppressed)
            }
            throw error
        }
    }

    private fun showHomeOnDefaultDisplay() {
        val homePackage = TriggerBroadcastContract.resolveHomePackage(applicationContext)
            ?: error("No resolved HOME package")
        // Moving the foreground task off display 0 normally resumes HOME already.
        // Starting it again can create a ColorOS whole-display change transition.
        if (taskRepository.foregroundTask()?.component?.packageName == homePackage) return
        val homeIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .setPackage(homePackage)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        applicationContext.startActivity(homeIntent)
    }

    private fun isExchangeableMainTask(task: TaskRepository.TaskSnapshot?): Boolean {
        val mainTask = task ?: return false
        val homePackage = TriggerBroadcastContract.resolveHomePackage(applicationContext)
            ?: return false
        val packageName = mainTask.component.packageName
        return mainTask.displayId == Display.DEFAULT_DISPLAY &&
            !mainTask.vendorWindowed && mainTask.windowingMode == fullscreenWindowingMode() &&
            packageName != homePackage &&
            packageName != TriggerBroadcastContract.SYSTEM_UI_PACKAGE
    }

    private fun promoteSlotTask(task: TaskRepository.TaskSnapshot, slotDisplayId: Int, layout: TaskLayout) {
        val token = task.token
        if (TaskSurfaceCompat.isHonorDevice && token != null && task.displayId == slotDisplayId &&
            !task.vendorWindowed && !layout.vendorWindowed && layout.windowingMode == fullscreenWindowingMode()
        ) {
            // Avoid an intermediate main-display frame with the slot's density and bounds.
            try {
                moveTaskToDisplayAndWait(task.taskId, Display.DEFAULT_DISPLAY) {
                    WindowContainerTransactionCompat.promoteToDefaultDisplay(token, layout.densityDpi, layout.windowingMode)
                }
                return
            } catch (error: Throwable) {
                // A failed or timed-out transaction may still have committed the reparent.
                TaskSurfaceCompat.cancelDisplayExchange(task.taskId)
                val live = taskRepository.findTask(task.taskId) ?: throw error
                if (live.token != token || live.userId != task.userId) throw error
                if (live.displayId == Display.DEFAULT_DISPLAY) return
                if (live.displayId != slotDisplayId || live.vendorWindowed) throw error
                NeXtepLog.warn("honor_task_organizer", "Direct promotion fallback taskId=${task.taskId}", error)
            }
        }
        moveTaskToDisplayAndWait(task.taskId, Display.DEFAULT_DISPLAY)
    }

    private fun TaskRepository.TaskSnapshot.matchesTask(other: TaskRepository.TaskSnapshot) =
        taskId == other.taskId && userId == other.userId && token == other.token

    private fun swapWithMain(slotIndex: Int, occupied: SlotState.Occupied) {
        val before = taskRepository.queryRunningTasks().getOrThrow()
        val slotTask = before.firstOrNull { it.taskId == occupied.taskId }
            ?: error("Slot task ${occupied.taskId} exited")
        check(slots[slotIndex].displayId() == occupied.displayId && slotTask.displayId == occupied.displayId) {
            "Slot task ${occupied.taskId} changed display before promotion"
        }
        check(!slotTask.vendorWindowed && slotTask.windowingMode != WINDOWING_MODE_PINNED) {
            "Slot task ${occupied.taskId} is in a native floating window"
        }
        val mainTask = before.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY }
        val record = slotRecords[slotIndex]
        val slotOriginalLayout = record.originalLayout
            ?: defaultMainLayout(slotTask.resizeMode)
        val mainIsExchangeable = mainTask != null &&
            isExchangeableMainTask(mainTask) &&
            mainTask.taskId != slotTask.taskId

        var slotMovedToMain = false
        var mainMovedToSlot = false
        var pairedMoveStarted = false
        var promotedOnTop = false
        var restoredMainTask: TaskRepository.TaskSnapshot? = null
        var mainOriginalLayout: TaskLayout? = null
        try {
            promotedRecoveryTask = slotTask
            promotedRecoveryDeadline =
                SystemClock.uptimeMillis() + MIGRATION_RECOVERY_WINDOW_MS
            promotedRecoveryAttempts = 0
            if (mainIsExchangeable) {
                restoredMainTask = mainTask
                mainOriginalLayout = restoredMainTask.toLayout()
                if (restoredMainTask.resizeMode != TASK_RESIZE_MODE_RESIZEABLE) {
                    ActivityTaskManagerCompat.setTaskResizeable(
                        mainTask.taskId,
                        TASK_RESIZE_MODE_RESIZEABLE,
                    ).getOrThrow()
                }
            }

            if (slotTask.resizeMode != TASK_RESIZE_MODE_RESIZEABLE) {
                ActivityTaskManagerCompat.setTaskResizeable(
                    slotTask.taskId,
                    TASK_RESIZE_MODE_RESIZEABLE,
                ).getOrThrow()
            }
            // A separate promotion followed by MOVE_TASK_WITH_HOME leaves the slot
            // empty while the old main app loses focus. Move both roots together
            // when Shell has supplied the two task-display areas.
            val slotGeometry = slots[slotIndex].geometry()
            if (mainIsExchangeable && mainTask.token != null && slotTask.token != null &&
                slotGeometry != null && !slotOriginalLayout.vendorWindowed &&
                slotTask.windowingMode == fullscreenWindowingMode() &&
                slotOriginalLayout.windowingMode == slotTask.windowingMode
            ) {
                val attempt = WindowContainerTransactionCompat.exchangeFullscreenTasks(
                    toSlot = mainTask.token, toMain = slotTask.token, slotDisplayId = occupied.displayId,
                    slotDensity = slotGeometry.densityDpi, mainDensity = slotOriginalLayout.densityDpi,
                ) {
                    prepareDisplayMove(slotTask.taskId, Display.DEFAULT_DISPLAY)
                    prepareDisplayMove(mainTask.taskId, occupied.displayId)
                    pairedMoveStarted = true
                }
                if (attempt != null) {
                    // A vendor transaction can throw after applying one or both
                    // operations. Never repeat a move that has already committed.
                    val after = taskRepository.queryRunningTasks().getOrThrow()
                    fun destinationOf(original: TaskRepository.TaskSnapshot): Int? =
                        after.firstOrNull { it.matchesTask(original) }?.displayId
                    val incomingDisplay = destinationOf(slotTask)
                    val outgoingDisplay = destinationOf(mainTask)
                    slotMovedToMain = incomingDisplay == Display.DEFAULT_DISPLAY
                    mainMovedToSlot = outgoingDisplay == occupied.displayId
                    promotedOnTop = after.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY }
                        ?.matchesTask(slotTask) == true
                    check((slotMovedToMain || incomingDisplay == occupied.displayId) &&
                        (mainMovedToSlot || outgoingDisplay == Display.DEFAULT_DISPLAY)) {
                        "Task identity or display changed during exchange slot=$slotIndex"
                    }
                    if (!slotMovedToMain || !mainMovedToSlot) {
                        NeXtepLog.warn("slot_coordinator", "Completing partial exchange slot=$slotIndex " +
                            "incoming=$incomingDisplay outgoing=$outgoingDisplay", attempt.exceptionOrNull())
                    }
                }
            }
            if (!slotMovedToMain) {
                promoteSlotTask(slotTask, occupied.displayId, slotOriginalLayout)
                slotMovedToMain = true
            }
            restoreTaskLayout(slotTask, slotOriginalLayout, restoreResizeMode = false)
            if (!promotedOnTop) taskRepository.bringTaskToFront(slotTask.taskId).getOrThrow()

            if (mainIsExchangeable) {
                record.migrationRecoveryTask = mainTask
                record.migrationRecoveryDeadline =
                    SystemClock.uptimeMillis() + MIGRATION_RECOVERY_WINDOW_MS
                record.migrationRecoveryAttempts = 0
                if (!mainMovedToSlot) {
                    moveTaskToDisplayAndWait(mainTask.taskId, occupied.displayId)
                    mainMovedToSlot = true
                }
                mainTaskPresenter.restoreForMove(mainTask.taskId).getOrThrow()
                record.originalLayout = mainOriginalLayout
                ensureSlotLayout(slotIndex, mainTask, mainOriginalLayout, promotedTask = slotTask)
                record.retainedTaskId = mainTask.taskId
                setState(
                    slotIndex,
                    SlotState.Occupied(
                        occupied.displayId,
                        mainTask.taskId,
                        mainTask.component,
                    ),
                    "main and slot exchanged",
                )
            } else {
                // Promotion intentionally emptied the slot. An old migration
                // recovery would otherwise relaunch this live task back into it,
                // leaving the visible '+' blocked by pendingComponent.
                clearSlotAssignment(slotIndex)
                setState(slotIndex, SlotState.Ready(occupied.displayId), "slot promoted to main")
            }
            val presentation = mainTaskPresenter.presentTask(slotTask.taskId, geometryProvider())
            if (presentation.isFailure && taskRepository.findTask(slotTask.taskId) != null) {
                presentation.getOrThrow()
            }
            schedulePromotedTaskRecovery()
        } catch (error: Throwable) {
            clearPromotedTaskRecovery()
            TaskSurfaceCompat.cancelDisplayExchange(slotTask.taskId)
            if (mainIsExchangeable) TaskSurfaceCompat.cancelDisplayExchange(mainTask.taskId)
            val rollbackErrors = mutableListOf<Throwable>()
            if (pairedMoveStarted && mainTask != null) {
                // Even a failed read immediately after apply can leave both tasks
                // on their destinations. Never roll back by a recycled ID alone.
                val live = taskRepository.queryRunningTasks().onFailure(rollbackErrors::add).getOrNull()
                val incoming = live?.firstOrNull { it.matchesTask(slotTask) }
                val outgoing = live?.firstOrNull { it.matchesTask(mainTask) }
                slotMovedToMain = incoming?.displayId == Display.DEFAULT_DISPLAY
                mainMovedToSlot = outgoing?.displayId == occupied.displayId
                if ((!slotMovedToMain && incoming?.displayId != occupied.displayId) ||
                    (!mainMovedToSlot && outgoing?.displayId != Display.DEFAULT_DISPLAY)
                ) {
                    rollbackErrors.add(IllegalStateException("Exchange owners changed before rollback"))
                }
            }
            if (slotMovedToMain) {
                mainTaskPresenter.restoreForMove(slotTask.taskId)
                    .onFailure(rollbackErrors::add)
                runCatching {
                    moveTaskToDisplayAndWait(slotTask.taskId, occupied.displayId)
                    record.originalLayout = slotOriginalLayout
                    ensureSlotLayout(slotIndex, slotTask, slotOriginalLayout)
                }.onFailure(rollbackErrors::add)
            }
            val rollbackMainTask = restoredMainTask
            if (mainMovedToSlot && mainTask != null && rollbackMainTask != null) {
                runCatching {
                    moveTaskToDisplayAndWait(
                        mainTask.taskId,
                        Display.DEFAULT_DISPLAY,
                    )
                    restoreTaskLayout(
                        rollbackMainTask,
                        checkNotNull(mainOriginalLayout),
                    )
                }.onFailure(rollbackErrors::add)
            }
            if (mainTask != null && rollbackMainTask != null && rollbackErrors.isEmpty()) {
                mainTaskPresenter.presentTask(mainTask.taskId, geometryProvider())
                    .onFailure(rollbackErrors::add)
            }
            record.retainedTaskId = occupied.taskId
            record.originalLayout = slotOriginalLayout
            record.migrationRecoveryTask = null
            record.migrationRecoveryDeadline = 0L
            record.migrationRecoveryAttempts = 0
            if (rollbackErrors.isEmpty()) {
                setState(slotIndex, occupied, "swap rolled back")
            } else {
                slotRecords[slotIndex].retainedTaskId = null
                slotRecords[slotIndex].originalLayout = null
                setState(slotIndex, SlotState.Failed("rollback failed"), "swap rollback incomplete")
                rollbackErrors.forEach(error::addSuppressed)
            }
            throw error
        }
    }

    private fun runTransition(
        label: String,
        animation: Pair<SlotTaskDrag, Int?>? = null,
        mainSlotIndex: Int? = null,
        onFinished: ((Boolean) -> Unit)? = null,
        operation: () -> Unit,
    ): Result<Unit> {
        if (transitionInProgress || recentSelectionPending) {
            NeXtepLog.warn("slot_coordinator", "Ignored concurrent transition $label")
            return Result.failure(IllegalStateException("Another slot transition is settling"))
        }
        val animated = animation != null || mainSlotIndex != null
        val expectedSlotState = mainSlotIndex?.let { slotRecords[it].state }
        val expectedMainTaskId = if (mainSlotIndex != null) taskRepository.foregroundTask()?.taskId else null
        val token = ++transitionGeneration
        var movePerformed = false
        var moveResult: Result<Unit>? = null
        transitionInProgress = true
        refreshPolicy.onTaskChanged(SystemClock.uptimeMillis())
        pendingSelection = null
        mainSelectionGeneration += 1
        clearPromotedTaskRecovery()
        slots.forEach { it.view.setBusy(true) }
        NeXtepLog.info("slot_coordinator", "Transition started $label")
        fun performMove(): Result<Unit> {
            if (token != transitionGeneration) {
                return Result.failure(IllegalStateException("Workspace transition was cancelled"))
            }
            if (movePerformed) {
                return moveResult ?: Result.failure(IllegalStateException("Workspace move is already running"))
            }
            movePerformed = true
            val result = runCatching {
                check(active && !suspended) { "Workspace is no longer interactive" }
                if (mainSlotIndex != null) {
                    check(slotRecords[mainSlotIndex].state == expectedSlotState &&
                        taskRepository.foregroundTask()?.taskId == expectedMainTaskId
                    ) { "Main task or slot changed during the exchange preview" }
                }
                operation()
            }.onFailure { error ->
                NeXtepLog.error("slot_coordinator", "Transition failed $label", error)
                if (animated) showMessage(AppLanguage.string(applicationContext, R.string.window_swap_incomplete))
            }
            moveResult = result
            NeXtepLog.info("slot_coordinator", "Transition move completed $label")
            return result
        }
        fun finishTransition() {
            if (token != transitionGeneration || !transitionInProgress) return
            visualTransitionPending = false
            transitionInProgress = false
            slots.forEach { it.view.setBusy(suspended || recentSelectionPending) }
            onFinished?.invoke(moveResult?.isSuccess == true)
            // Taps keep their task identity while the preview is visible. Start
            // the last selection only after the previous overlay has gone away.
            dispatchPendingSelection()
            if (movePerformed) {
                handler.postDelayed({
                    if (active && token == transitionGeneration) {
                        reconcile("settled $label")
                        NeXtepLog.info("slot_coordinator", "Transition settled $label")
                    }
                }, SETTLE_DELAY_MS)
            }
        }
        if (!animated) {
            val result = performMove()
            finishTransition()
            return result
        }
        visualTransitionPending = true
        val move = {
            if (visualTransitionPending && token == transitionGeneration) performMove().isSuccess else false
        }
        return runCatching {
            if (animation != null) {
                onSwapAnimation(animation.first, animation.second, move, ::finishTransition)
            } else {
                onMainSlotAnimation(checkNotNull(mainSlotIndex), move, ::finishTransition)
            }
        }.fold(
            onSuccess = { moveResult ?: Result.success(Unit) },
            onFailure = { error ->
                NeXtepLog.error("slot_coordinator", "Unable to start exchange preview $label", error)
                finishTransition()
                Result.failure(error)
            },
        )
    }

    private fun dispatchPendingSelection() {
        handler.post {
            if (!active || suspended || transitionInProgress || recentSelectionPending) return@post
            val selected = pendingSelection ?: return@post
            pendingSelection = null
            selected()
        }
    }

    private fun reconcile(reason: String) {
        ensureMainThread()
        if (!active || suspended || transitionInProgress) return
        val tasks = taskRepository.queryRunningTasks().getOrElse {
            NeXtepLog.warn("slot_state", "Skipping failed task snapshot reason=$reason", it)
            return
        }
        val assignedTaskIds = mutableSetOf<Int>()
        var mainReconciled = false

        slots.forEachIndexed { index, slot ->
            if (slot.isSuspended()) {
                runCatching { slot.setSuspended(false) }.onFailure {
                    NeXtepLog.warn("virtual_display", "Output reattachment pending slot=$index", it)
                }
            }
            val displayId = slot.displayId() ?: run {
                setState(index, SlotState.Empty, "$reason: no display")
                return@forEachIndexed
            }
            val displayTasks = tasks.filter { it.displayId == displayId }
            val record = slotRecords[index]
            val retainedTask = record.retainedTaskId?.let { taskId -> tasks.firstOrNull { it.taskId == taskId } }
            // A call or a secondary activity can leave a hidden task on the display.
            // Prefer a visible owner, then the known task while visibility settles.
            val candidates = displayTasks.filter { !it.vendorWindowed && it.windowingMode != WINDOWING_MODE_PINNED }
            val recovery = record.migrationRecoveryTask
            val exchanging = recovery?.takeIf {
                it.taskId == record.retainedTaskId && slot.view.awaitingFrame &&
                    TaskSurfaceCompat.isDisplayExchanging(it.taskId)
            }
            val displayTask = candidates.firstOrNull { exchanging != null && it.matchesTask(exchanging) }
                ?: candidates.firstOrNull { it.visible == true && it.taskId == record.retainedTaskId }
                ?: candidates.firstOrNull { it.visible == true }
                ?: candidates.firstOrNull { it.taskId == record.retainedTaskId }
                ?: candidates.firstOrNull { it.visible == null }
            val recoveringSameComponent = recovery != null && displayTask != null &&
                recovery.component.packageName == displayTask.component.packageName &&
                recovery.userId == displayTask.userId &&
                SystemClock.uptimeMillis() <= record.migrationRecoveryDeadline
            if (recovery != null && (!shouldRecoverMigratedTask(record) ||
                (displayTask != null && displayTask.taskId != recovery.taskId))
            ) {
                record.migrationRecoveryTask = null
            }

            when {
                displayTask != null && assignedTaskIds.add(displayTask.taskId) -> {
                    slotRecords[index].mismatchSince = 0L
                    if (record.retainedTaskId != null &&
                        record.retainedTaskId != displayTask.taskId &&
                        !recoveringSameComponent
                    ) {
                        record.originalLayout = null
                    }
                    runCatching { ensureSlotLayout(index, displayTask, reconciling = true) }.onFailure {
                        // A live task must stay selectable even if a layout correction is rejected.
                        NeXtepLog.warn("slot_layout", "Correction failed slot=$index task=${displayTask.taskId}", it)
                    }
                    record.retainedTaskId = displayTask.taskId
                    record.pendingComponent = null
                    record.pendingAttempts = 0
                    setState(
                        index,
                        SlotState.Occupied(displayId, displayTask.taskId, displayTask.component),
                        "$reason: adopted display task",
                    )
                }
                displayTask != null -> {
                    slotRecords[index].retainedTaskId = null
                    slotRecords[index].originalLayout = null
                    setState(index, SlotState.Failed("duplicate task"), "$reason: duplicate record")
                }
                retainedTask != null && retainedTask.displayId == displayId -> {
                    // Leave a temporary native window under WM ownership, without
                    // treating its display as an empty destination.
                    record.mismatchSince = 0L
                }
                retainedTask != null && slots.any { it.displayId() == retainedTask.displayId } -> {
                    // The real destination owns this task even if the old slot is visited first.
                    clearSlotAssignment(index)
                    setState(index, SlotState.Ready(displayId), "$reason: task moved to another slot")
                }
                retainedTask != null -> {
                    val foregroundTaskId = tasks.firstOrNull {
                        it.displayId == Display.DEFAULT_DISPLAY
                    }?.taskId
                    if (retainedTask.displayId == Display.DEFAULT_DISPLAY &&
                        retainedTask.taskId == foregroundTaskId
                    ) {
                        val originalLayout = slotRecords[index].originalLayout
                            ?: defaultMainLayout(retainedTask.resizeMode)
                        runCatching {
                            restoreExternalFullscreenLayout(retainedTask, originalLayout)
                            clearSlotAssignment(index)
                            setState(
                                index,
                                SlotState.Ready(displayId),
                                "$reason: task externally promoted to main",
                            )
                            mainTaskPresenter.reconcileForeground(geometryProvider()).getOrThrow()
                            mainReconciled = true
                        }.onFailure { error ->
                            setState(
                                index,
                                SlotState.Failed("main promotion failed"),
                                "$reason: ${error.message}",
                            )
                        }
                        return@forEachIndexed
                    }
                    val now = SystemClock.uptimeMillis()
                    if (record.mismatchSince == 0L) record.mismatchSince = now
                    if (now - record.mismatchSince >= SLOT_MISMATCH_GRACE_MS) {
                        clearSlotAssignment(index)
                        setState(
                            index,
                            SlotState.Ready(displayId),
                            "$reason: stale slot ownership cleared",
                        )
                    }
                }
                displayTasks.isEmpty() && shouldRecoverMigratedTask(record) -> {
                    recoverMigratedTask(index, record)
                }
                slotRecords[index].pendingComponent != null &&
                    slotRecords[index].pendingAttempts < MAX_PENDING_POLLS -> {
                    slotRecords[index].pendingAttempts += 1
                    slot.view.showWaiting()
                }
                else -> {
                    slotRecords[index].retainedTaskId = null
                    slotRecords[index].originalLayout = null
                    val launchTimedOut = slotRecords[index].pendingComponent != null
                    slotRecords[index].pendingComponent = null
                    slotRecords[index].pendingAttempts = 0
                    setState(
                        index,
                        if (launchTimedOut) SlotState.Failed("launch timed out")
                        else SlotState.Ready(displayId),
                        "$reason: empty",
                    )
                }
            }
        }
        // The steady pass already owns a complete snapshot. Only the branch
        // above that changes a main task's native layout needs a fresh query.
        if (!mainReconciled) mainTaskPresenter.reconcileForeground(geometryProvider(), tasks)
            .onFailure { error ->
                NeXtepLog.warn(
                    "main_task_presenter",
                    "Foreground reconciliation failed reason=$reason",
                    error,
                )
            }
    }

    private fun shouldRecoverMigratedTask(record: SlotRecord): Boolean =
        record.migrationRecoveryTask != null &&
            record.migrationRecoveryAttempts < MAX_MIGRATION_RECOVERY_ATTEMPTS &&
            SystemClock.uptimeMillis() <= record.migrationRecoveryDeadline

    private fun schedulePromotedTaskRecovery(returningControlAreaApp: Boolean = false) {
        postPromotedRecovery(PROMOTED_RECOVERY_DELAY_MS, returningControlAreaApp)
    }

    private fun postPromotedRecovery(delayMillis: Long, returningControlAreaApp: Boolean) {
        val generation = promotedRecoveryGeneration
        handler.postDelayed({
            if (generation == promotedRecoveryGeneration) recoverPromotedTaskIfNeeded(returningControlAreaApp)
        }, delayMillis)
    }

    private fun recoverPromotedTaskIfNeeded(returningControlAreaApp: Boolean) {
        val target = promotedRecoveryTask ?: return
        val component = target.component
        if (!active || SystemClock.uptimeMillis() > promotedRecoveryDeadline) {
            clearPromotedTaskRecovery()
            return
        }
        val promotedTask = TaskRecoveryIdentity(target.taskId, target.userId, component.packageName)
            .find(taskRepository.runningTasks(), { it.taskId }, { it.userId }, {
                if (returningControlAreaApp) it.baseComponent.packageName else it.component.packageName
            })
        if (promotedTask != null) {
            if (promotedTask.displayId != Display.DEFAULT_DISPLAY ||
                taskRepository.foregroundTask()?.taskId != promotedTask.taskId) {
                clearPromotedTaskRecovery()
                return
            }
            mainTaskPresenter.presentTask(promotedTask.taskId, geometryProvider())
                .onSuccess {
                    NeXtepLog.info(
                        "slot_coordinator",
                        "Promoted task settled taskId=${promotedTask.taskId} component=$component",
                    )
                    clearPromotedTaskRecovery()
                }
                .onFailure { error ->
                    NeXtepLog.warn(
                        "slot_coordinator",
                        "Promoted task presentation still settling taskId=${promotedTask.taskId}",
                        error,
                    )
                    postPromotedRecovery(PROMOTED_RECOVERY_POLL_MS, returningControlAreaApp)
                }
            return
        }
        if (promotedRecoveryAttempts >= MAX_MIGRATION_RECOVERY_ATTEMPTS) {
            NeXtepLog.warn(
                "slot_coordinator",
                "Promoted task recovery exhausted component=$component",
            )
            clearPromotedTaskRecovery()
            return
        }
        if (returningControlAreaApp) {
            val home = TriggerBroadcastContract.resolveHomePackage(applicationContext)
            if (home == null || taskRepository.foregroundTask()?.component?.packageName != home) {
                clearPromotedTaskRecovery()
                return
            }
        }
        val intent = recoveryLaunchIntent(target, allowLauncherFallback = returningControlAreaApp)
        if (intent == null) {
            NeXtepLog.warn(
                "slot_coordinator",
                "Promoted task recovery has no launcher Activity component=$component",
            )
            clearPromotedTaskRecovery()
            return
        }
        promotedRecoveryAttempts += 1
        UserTargetedActivityLauncher.start(applicationContext, intent)
            .onSuccess {
                NeXtepLog.warn(
                    "slot_coordinator",
                    "Relaunched promoted task after process death component=$component user=${target.userId}",
                )
                postPromotedRecovery(PROMOTED_RECOVERY_POLL_MS, returningControlAreaApp)
            }
            .onFailure { error ->
                NeXtepLog.error(
                    "slot_coordinator",
                    "Promoted task recovery launch failed component=$component",
                    error,
                )
                clearPromotedTaskRecovery()
            }
    }

    private fun clearPromotedTaskRecovery() {
        promotedRecoveryGeneration += 1
        promotedRecoveryTask = null
        promotedRecoveryDeadline = 0L
        promotedRecoveryAttempts = 0
    }

    private fun recoverMigratedTask(slotIndex: Int, record: SlotRecord) {
        val target = checkNotNull(record.migrationRecoveryTask)
        val component = target.component
        val intent = recoveryLaunchIntent(target)
        if (intent == null) {
            record.migrationRecoveryTask = null
            record.migrationRecoveryDeadline = 0L
            setState(
                slotIndex,
                SlotState.Failed("migration recovery unavailable"),
                "No launcher Activity for $component",
            )
            return
        }
        record.migrationRecoveryAttempts += 1
        record.retainedTaskId = null
        record.pendingComponent = component
        record.pendingAttempts = 0
        slots[slotIndex].view.showWaiting()
        slots[slotIndex].launch(intent)
            .onSuccess {
                NeXtepLog.warn(
                    "slot_coordinator",
                    "Relaunched migrated task after process death slot=$slotIndex " +
                        "component=$component user=${target.userId} attempt=${record.migrationRecoveryAttempts}",
                )
            }
            .onFailure { error ->
                record.pendingComponent = null
                NeXtepLog.error(
                    "slot_coordinator",
                    "Migration recovery launch failed slot=$slotIndex component=$component",
                    error,
                )
            }
    }

    private fun reconcileForeground(reason: String) {
        val tasks = taskRepository.runningTasks()
        val foreground = tasks.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY } ?: return
        val promotedSlot = slotRecords.indexOfFirst { record ->
            record.retainedTaskId == foreground.taskId &&
                foreground.displayId == Display.DEFAULT_DISPLAY
        }
        if (promotedSlot >= 0) {
            val record = slotRecords[promotedSlot]
            val originalLayout = record.originalLayout
                ?: defaultMainLayout(foreground.resizeMode)
            runCatching {
                restoreExternalFullscreenLayout(foreground, originalLayout)
                clearSlotAssignment(promotedSlot)
                val displayId = slots[promotedSlot].displayId()
                setState(
                    promotedSlot,
                    displayId?.let(SlotState::Ready) ?: SlotState.Empty,
                    "$reason: foreground task left slot",
                )
            }.onFailure { error ->
                NeXtepLog.warn(
                    "slot_state",
                    "Unable to adopt externally promoted taskId=${foreground.taskId}",
                    error,
                )
                return
            }
        }
        // Reuse this pass's snapshot. A fullscreen promotion restores layout, so that path
        // needs a fresh query before the presenter reads windowing mode/bounds.
        val presentationTasks = if (promotedSlot >= 0) taskRepository.runningTasks() else tasks
        mainTaskPresenter.reconcileForeground(geometryProvider(), presentationTasks)
            .onFailure { error ->
                NeXtepLog.warn(
                    "main_task_presenter",
                    "Fast foreground reconciliation failed reason=$reason",
                    error,
                )
            }
    }

    private fun findLaunchTask(
        component: ComponentName,
        targetUser: android.os.UserHandle? = null,
    ): TaskRepository.TaskSnapshot? = taskRepository.findTaskForComponent(
        component,
        targetUser,
        // The icon entry is a separate, no-display task; never promote it as settings.
        allowPackageFallback = component != settingsComponent,
    )

    private fun normalizeLaunchIntent(source: Intent): Intent? {
        val requestedComponent = source.component ?: packageManager.resolveActivity(source, 0)
            ?.activityInfo
            ?.let { ComponentName(it.packageName, it.name) }
            ?: return null
        // Seasonal launcher aliases lead through a no-display entry activity. Workspace
        // task reuse and presentation must target the real settings activity instead.
        val component = if (requestedComponent.packageName == TriggerBroadcastContract.MODULE_PACKAGE) {
            settingsComponent
        } else requestedComponent
        val info = runCatching { packageManager.getActivityInfo(component, 0) }.getOrNull()
            ?: return null
        if (!info.exported || !info.enabled) return null
        return Intent(source)
            .setComponent(component)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @android.annotation.SuppressLint("BlockedPrivateApi")
    private fun recoveryLaunchIntent(
        target: TaskRepository.TaskSnapshot,
        allowLauncherFallback: Boolean = false,
    ): Intent? = runCatching {
        val userId = checkNotNull(target.userId) { "Unknown recovery user" }
        check(userId >= 0) { "Invalid recovery user" }
        val user = android.os.UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType)
            .invoke(null, userId) as android.os.UserHandle
        val intent = normalizeLaunchIntent(Intent(Intent.ACTION_MAIN).setComponent(target.component))
            ?: if (allowLauncherFallback) packageManager.getLaunchIntentForPackage(target.component.packageName) else null
        intent?.putExtra(TriggerBroadcastContract.EXTRA_TARGET_USER, user)
    }.onFailure { NeXtepLog.warn("slot_coordinator", "Cannot preserve recovery user", it) }.getOrNull()

    private fun restoreExternalFullscreenLayout(task: TaskRepository.TaskSnapshot, layout: TaskLayout) {
        // A notification or native window gesture may promote a slot task into
        // freeform/PiP. Shell already chose its bounds, density and windowing mode.
        // Relinquish the slot without restoring the former fullscreen layout.
        if (task.vendorWindowed || task.windowingMode != fullscreenWindowingMode()) return
        restoreTaskLayout(task, layout, restoreResizeMode = false)
    }

    private fun normalizeExternalIntent(source: Intent): Intent? {
        val component = source.component ?: packageManager.resolveActivity(source, 0)
            ?.activityInfo
            ?.let { ComponentName(it.packageName, it.name) }
            ?: return null
        val info = runCatching { packageManager.getActivityInfo(component, 0) }.getOrNull()
            ?: return null
        if (!info.exported || !info.enabled) return null
        return Intent(source)
            .setComponent(component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun Intent.targetUser() = getParcelableExtra(
        TriggerBroadcastContract.EXTRA_TARGET_USER,
        android.os.UserHandle::class.java,
    )

    private fun ensureSlotLayout(
        slotIndex: Int,
        task: TaskRepository.TaskSnapshot,
        originalLayout: TaskLayout? = null,
        reconciling: Boolean = false,
        promotedTask: TaskRepository.TaskSnapshot? = null,
    ) {
        val slotGeometry = slots[slotIndex].geometry()
            ?: error("Slot $slotIndex geometry is unavailable")
        val fullscreenMode = fullscreenWindowingMode()
        val targetBounds = Rect(0, 0, slotGeometry.width, slotGeometry.height)
        val record = slotRecords[slotIndex]
        if (record.originalLayout == null) {
            record.originalLayout = originalLayout ?: if (task.displayId == Display.DEFAULT_DISPLAY) {
                task.toLayout()
            } else {
                defaultMainLayout(task.resizeMode)
            }
        }
        // Callers may hold the snapshot from before reparenting. Compare against
        // the destination task, otherwise every exchange forces another relayout.
        val displayId = checkNotNull(slots[slotIndex].displayId())
        val current = if (!reconciling) {
            val tasks = taskRepository.queryRunningTasks().getOrThrow()
            if (promotedTask != null) {
                check(tasks.any {
                    it.matchesTask(promotedTask) && it.displayId == Display.DEFAULT_DISPLAY
                }) { "Promoted task ${promotedTask.taskId} did not reach main" }
            }
            val moved = tasks.firstOrNull { it.matchesTask(task) && it.displayId == displayId }
                ?: error("Task ${task.taskId} left slot $slotIndex")
            // Only correct stacking on an explicit move. A later user-opened
            // activity must be allowed to take over normally.
            val stacked = tasks.any {
                it.displayId == displayId && it.taskId != task.taskId &&
                    !it.vendorWindowed && it.windowingMode == fullscreenMode
            }
            if (stacked) {
                WindowContainerTransactionCompat.raiseSlotTask(checkNotNull(moved.token)).getOrThrow()
            }
            moved
        } else task
        val resizeModeMismatch = current.resizeMode != TASK_RESIZE_MODE_RESIZEABLE
        val layoutMismatch = current.bounds != targetBounds ||
            current.densityDpi != slotGeometry.densityDpi ||
            current.windowingMode != fullscreenMode
        // Periodic reconciliation runs on SystemUI's main thread. Let the next
        // snapshot confirm the transaction and back off if the ROM rejects it.
        val now = SystemClock.uptimeMillis()
        val deferred = reconciling && record.layoutRetryTaskId == task.taskId && now < record.layoutRetryAfter
        if (!reconciling || (!layoutMismatch && !resizeModeMismatch)) {
            record.layoutRetryTaskId = null
        } else if (!deferred) {
            record.layoutRetryTaskId = task.taskId
            record.layoutRetryAfter = now + LAYOUT_RETRY_DELAY_MS
        }
        if (resizeModeMismatch && !deferred) {
            ActivityTaskManagerCompat.setTaskResizeable(
                task.taskId,
                TASK_RESIZE_MODE_RESIZEABLE,
            ).getOrThrow()
        }
        if (layoutMismatch && !deferred) {
            val token = current.token ?: error("Task ${task.taskId} has no slot layout token")
            WindowContainerTransactionCompat.applyTaskLayout(
                token = token,
                // Fullscreen inherits this virtual display's canvas. An explicit
                // slot-sized override survives promotion and forces a second resize.
                bounds = Rect(),
                densityDpi = slotGeometry.densityDpi,
                windowingMode = fullscreenMode,
            ).getOrThrow()
            if (!reconciling) {
                waitForTaskLayout(
                    taskId = task.taskId,
                    bounds = targetBounds,
                    densityDpi = slotGeometry.densityDpi,
                    windowingMode = fullscreenMode,
                )
            }
            NeXtepLog.info(
                "slot_layout",
                "Applied slot=$slotIndex taskId=${task.taskId} bounds=$targetBounds " +
                    "density=${slotGeometry.densityDpi}",
            )
        }
        val source = slots[slotIndex].sourceBounds()
        TaskSurfaceCompat.fitSlotSurface(task.taskId, displayId,
            Rect(source.left, source.top, source.right, source.bottom)).getOrThrow()
    }

    private fun restoreTaskLayout(
        task: TaskRepository.TaskSnapshot,
        layout: TaskLayout,
        restoreResizeMode: Boolean = true,
    ) {
        val token = task.token ?: error("Task ${task.taskId} has no restore token")
        val current = taskRepository.findTask(task.taskId)
        val mainFullscreen = current?.displayId == Display.DEFAULT_DISPLAY &&
            layout.windowingMode == fullscreenWindowingMode()
        val expectedBounds = if (mainFullscreen) geometryProvider().let {
            Rect(0, 0, it.screenWidth, it.screenHeight)
        } else layout.bounds
        if (mainFullscreen &&
            current?.bounds == expectedBounds && current.densityDpi == layout.densityDpi &&
            current.windowingMode == layout.windowingMode) {
            if (restoreResizeMode) layout.resizeMode?.let {
                ActivityTaskManagerCompat.setTaskResizeable(task.taskId, it).getOrThrow()
            }
            return
        }
        // Fullscreen tasks inherit display bounds. Clear the slot override once;
        // restoring a saved resolved Rect and clearing it again adds another layout.
        WindowContainerTransactionCompat.applyTaskLayout(
            token = token,
            bounds = if (mainFullscreen) Rect() else layout.bounds,
            densityDpi = layout.densityDpi,
            windowingMode = layout.windowingMode,
        ).getOrThrow()
        waitForTaskLayout(
            taskId = task.taskId,
            bounds = expectedBounds,
            densityDpi = layout.densityDpi,
            windowingMode = layout.windowingMode,
        )
        if (restoreResizeMode) {
            layout.resizeMode?.let { resizeMode ->
                ActivityTaskManagerCompat.setTaskResizeable(task.taskId, resizeMode).getOrThrow()
            }
        }
        NeXtepLog.info(
            "slot_layout",
            "Restored taskId=${task.taskId} bounds=${layout.bounds} density=${layout.densityDpi} " +
                "restoreResizeMode=$restoreResizeMode",
        )
    }

    private fun TaskRepository.TaskSnapshot.toLayout() = TaskLayout(
        bounds = Rect(bounds),
        densityDpi = densityDpi,
        windowingMode = windowingMode,
        resizeMode = resizeMode,
        vendorWindowed = vendorWindowed,
    )

    private fun TaskLayout.defaultDisplayBounds(): Rect {
        // Match foreground restoration in the same reparent transaction: fullscreen
        // inherits the destination's current rotation/size, not a saved landscape Rect.
        // ColorOS floating tasks can report fullscreen; retain their native bounds.
        return if (!vendorWindowed && windowingMode == fullscreenWindowingMode()) Rect() else Rect(bounds)
    }

    private fun defaultMainLayout(resizeMode: Int?): TaskLayout {
        val geometry = geometryProvider()
        return TaskLayout(
            bounds = Rect(0, 0, geometry.screenWidth, geometry.screenHeight),
            densityDpi = applicationContext.resources.displayMetrics.densityDpi,
            windowingMode = fullscreenWindowingMode(),
            resizeMode = resizeMode,
        )
    }

    private fun fullscreenWindowingMode(): Int = ActivityTaskManagerCompat
        .resolveWindowingMode("WINDOWING_MODE_FULLSCREEN")
        ?: WINDOWING_MODE_FULLSCREEN_FALLBACK

    private fun prepareDisplayMove(taskId: Int, displayId: Int) {
        TaskSurfaceCompat.markDisplayExchange(taskId, displayId)
        if (displayId == Display.DEFAULT_DISPLAY) {
            TaskSurfaceCompat.preparePromotion(taskId, geometryProvider()).onFailure {
                NeXtepLog.warn("task_surface", "Early promotion fitting unavailable taskId=$taskId", it)
            }
        } else {
            TaskSurfaceCompat.cancelPreparedPromotion(taskId)
        }
    }

    private fun moveTaskToDisplayAndWait(
        taskId: Int,
        displayId: Int,
        allowTaskExit: Boolean = false,
        move: () -> Result<Unit> = { ActivityTaskManagerCompat.moveTaskToDisplay(taskId, displayId) },
    ) {
        prepareDisplayMove(taskId, displayId)
        try {
            move().getOrThrow()
        } catch (error: Throwable) {
            TaskSurfaceCompat.cancelDisplayExchange(taskId)
            throw error
        }
        val deadline = SystemClock.uptimeMillis() + DISPLAY_MOVE_TIMEOUT_MS
        var observedDisplayId = taskRepository.findTask(taskId)?.displayId
        while (observedDisplayId != displayId && !(allowTaskExit && observedDisplayId == null) &&
            SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(DISPLAY_MOVE_POLL_MS)
            observedDisplayId = taskRepository.findTask(taskId)?.displayId
        }
        if (allowTaskExit && observedDisplayId == null) {
            TaskSurfaceCompat.cancelDisplayExchange(taskId)
            return
        }
        check(observedDisplayId == displayId) {
            "Task $taskId display move did not settle: expected=$displayId " +
                "actual=$observedDisplayId"
        }
    }

    private fun waitForTaskLayout(
        taskId: Int,
        bounds: Rect,
        densityDpi: Int,
        windowingMode: Int,
    ) {
        val deadline = SystemClock.uptimeMillis() + TASK_LAYOUT_TIMEOUT_MS
        var snapshot = taskRepository.findTask(taskId)
        while (snapshot != null &&
            (snapshot.bounds != bounds ||
                snapshot.densityDpi != densityDpi ||
                snapshot.windowingMode != windowingMode) &&
            SystemClock.uptimeMillis() < deadline
        ) {
            SystemClock.sleep(TASK_LAYOUT_POLL_MS)
            snapshot = taskRepository.findTask(taskId)
        }
        check(snapshot != null &&
            snapshot.bounds == bounds &&
            snapshot.densityDpi == densityDpi &&
            snapshot.windowingMode == windowingMode
        ) {
            "Task $taskId layout did not settle: expected=$bounds/$densityDpi/$windowingMode " +
                "actual=${snapshot?.bounds}/${snapshot?.densityDpi}/${snapshot?.windowingMode}"
        }
    }

    private fun clearSlotAssignment(index: Int) {
        val record = slotRecords[index]
        record.retainedTaskId = null
        record.originalLayout = null
        record.pendingComponent = null
        record.pendingAttempts = 0
        record.migrationRecoveryTask = null
        record.migrationRecoveryDeadline = 0L
        record.migrationRecoveryAttempts = 0
        record.mismatchSince = 0L
    }

    private fun setState(index: Int, state: SlotState, reason: String) {
        val previous = slotRecords[index].state
        slotRecords[index].state = state
        if (state !is SlotState.Occupied) slotRecords[index].mismatchSince = 0L
        slots[index].showState(state)
        if (state is SlotState.Occupied && (previous as? SlotState.Occupied)?.taskId != state.taskId) {
            // Only a confirmed slot owner supersedes a main-window preview. A tap,
            // a cancelled drag or a failed move must leave the old handoff intact.
            onTaskEnteredSlot(state.taskId)
        }
        if (previous != state) {
            NeXtepLog.info(
                "slot_state",
                "slot=$index previous=$previous current=$state reason=$reason",
            )
        }
    }

    private fun validActiveSlot(index: Int): Boolean =
        active && !suspended && index in slots.indices && !transitionInProgress

    private fun retainedTaskDescription(): String =
        slotRecords.map { it.retainedTaskId }.toString()

    private fun ensureMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Slot state changes must run on the main thread"
        }
    }

    private companion object {
        const val SETTLE_DELAY_MS = 700L
        const val MAIN_LAUNCH_POLL_MS = 200L
        const val MAX_MAIN_LAUNCH_POLLS = 3
        const val FULL_RECONCILE_INTERVAL_MS = 1_000L
        const val LAYOUT_RETRY_DELAY_MS = 5_000L
        const val TASK_CHANGE_COALESCE_MS = 80L
        const val MAX_PENDING_POLLS = 4
        const val TASK_RESIZE_MODE_RESIZEABLE = 2
        const val WINDOWING_MODE_FULLSCREEN_FALLBACK = 1
        const val WINDOWING_MODE_PINNED = 2
        const val DISPLAY_MOVE_TIMEOUT_MS = 700L
        const val DISPLAY_MOVE_POLL_MS = 30L
        const val TASK_LAYOUT_TIMEOUT_MS = 900L
        const val TASK_LAYOUT_POLL_MS = 30L
        const val SLOT_MISMATCH_GRACE_MS = 2_400L
        const val MIGRATION_RECOVERY_WINDOW_MS = 5_000L
        const val MAX_MIGRATION_RECOVERY_ATTEMPTS = 1
        const val PROMOTED_RECOVERY_DELAY_MS = 900L
        const val PROMOTED_RECOVERY_POLL_MS = 350L
    }
}
