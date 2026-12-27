package io.github.lujinxin.nextep.task

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.Display
import android.os.UserHandle
import io.github.lujinxin.nextep.framework.TaskInfoCompat
import io.github.lujinxin.nextep.framework.TaskSurfaceCompat
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.monitoring.WorkspaceEnergyDiagnostics

class TaskRepository(context: Context) {
    data class RetainedTask(
        val taskId: Int,
        val userId: Int,
        val baseComponent: ComponentName,
        val lastActiveTime: Long,
        val baseIntent: Intent,
    )

    /** Includes recent tasks whose app process was reclaimed; a failed query is not an empty list. */
    // Runs in LSPosed-injected SystemUI, where privileged task APIs are required.
    // Keep the exemption local; ordinary APK code must not use this hidden API.
    @SuppressLint("BlockedPrivateApi")
    fun recentTasks(userId: Int): Result<List<RetainedTask>> = runCatching {
        val service = Class.forName("android.app.ActivityTaskManager")
            .getDeclaredMethod("getService").invoke(null)
        val result = service.javaClass.getMethod(
            "getRecentTasks", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        ).invoke(service, 256, 0, userId)
        val list = result.javaClass.getMethod("getList").invoke(result) as List<*>
        list.filterIsInstance<ActivityManager.RecentTaskInfo>().mapNotNull { info ->
            val base = info.baseIntent.component ?: info.baseActivity ?: return@mapNotNull null
            RetainedTask(
                info.taskId,
                info.javaClass.getField("userId").getInt(info),
                base,
                info.javaClass.getField("lastActiveTime").getLong(info),
                info.baseIntent,
            )
        }
    }

    // Same injected SystemUI context as recentTasks; failures remain explicit Results.
    @SuppressLint("BlockedPrivateApi")
    fun restoreRecentTask(taskId: Int, displayId: Int): Result<Unit> = runCatching {
        val service = Class.forName("android.app.ActivityTaskManager")
            .getDeclaredMethod("getService").invoke(null)
        val options = android.app.ActivityOptions.makeBasic().apply { setLaunchDisplayId(displayId) }
        service.javaClass.getMethod(
            "startActivityFromRecents", Int::class.javaPrimitiveType, android.os.Bundle::class.java,
        ).invoke(service, taskId, options.toBundle())
    }

    data class TaskSnapshot(
        val taskId: Int,
        val displayId: Int,
        val component: ComponentName,
        val bounds: Rect,
        val windowingMode: Int,
        val resizeMode: Int?,
        val densityDpi: Int,
        val token: Any?,
        val userId: Int?,
        val vendorWindowed: Boolean = false,
        val visible: Boolean? = null,
        internal val letterboxBounds: Rect? = null,
        // Login and resolver activities can temporarily belong to a different package.
        internal val baseComponent: ComponentName = component,
    ) {
        internal fun sameBaseApp(other: TaskSnapshot): Boolean =
            userId != null && userId >= 0 && userId == other.userId &&
                baseComponent.packageName == other.baseComponent.packageName
    }

    private val activityManager = context.getSystemService(ActivityManager::class.java)

    fun foregroundTask(): TaskSnapshot? = try {
        runningTasks().firstOrNull { snapshot ->
            snapshot.displayId == Display.DEFAULT_DISPLAY
        }
    } catch (error: Throwable) {
        NeXtepLog.error("task_repository", "Foreground task query failed", error)
        null
    }

    fun findTask(taskId: Int): TaskSnapshot? = try {
        runningTasks().firstOrNull { it.taskId == taskId }
    } catch (error: Throwable) {
        NeXtepLog.error("task_repository", "Task lookup failed taskId=$taskId", error)
        null
    }

    fun findTaskForComponent(
        component: ComponentName,
        userHandle: UserHandle? = null,
        allowPackageFallback: Boolean = true,
    ): TaskSnapshot? {
        val tasks = runningTasks().let { snapshots ->
            val userId = userHandle?.let(TaskInfoCompat::userIdentifier) ?: return@let snapshots
            snapshots.filter { it.userId == userId }
        }
        return tasks.firstOrNull { it.component == component }
            ?: if (allowPackageFallback) {
                tasks.firstOrNull { it.component.packageName == component.packageName }
            } else null
    }

    fun bringTaskToFront(taskId: Int): Result<Unit> = runCatching {
        val manager = checkNotNull(activityManager) { "ActivityManager unavailable" }
        manager.moveTaskToFront(taskId, ActivityManager.MOVE_TASK_WITH_HOME)
        NeXtepLog.info("task_repository", "Brought taskId=$taskId to front")
    }

    fun runningTasks(): List<TaskSnapshot> = queryRunningTasks().onFailure {
        NeXtepLog.error("task_repository", "Running task query failed", it)
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION")
    internal fun queryRunningTasks(letterboxDisplayId: Int? = null): Result<List<TaskSnapshot>> = runCatching {
        WorkspaceEnergyDiagnostics.taskQueries.incrementAndGet()
        checkNotNull(activityManager) { "ActivityManager unavailable" }
            .getRunningTasks(MAX_TASK_QUERY).mapNotNull { snapshot(it, letterboxDisplayId) }
    }

    private fun snapshot(info: ActivityManager.RunningTaskInfo, letterboxDisplayId: Int?): TaskSnapshot? {
        val component = info.topActivity ?: info.baseActivity ?: return null
        val windowState = TaskInfoCompat.readWindowState(info) ?: return null
        TaskSurfaceCompat.observeTaskState(info.taskId, windowState)
        return TaskSnapshot(
            taskId = info.taskId,
            displayId = windowState.displayId,
            component = component,
            bounds = windowState.bounds,
            windowingMode = windowState.windowingMode,
            resizeMode = windowState.resizeMode,
            densityDpi = windowState.densityDpi,
            token = windowState.token,
            userId = TaskInfoCompat.readUserId(info),
            vendorWindowed = windowState.vendorWindowed,
            visible = TaskInfoCompat.isVisible(info),
            letterboxBounds = if (windowState.displayId == letterboxDisplayId) {
                TaskInfoCompat.readLetterboxBounds(info, windowState.bounds)
            } else null,
            baseComponent = info.baseActivity ?: info.baseIntent.component ?: component,
        )
    }

    private companion object {
        const val MAX_TASK_QUERY = 64
    }
}
