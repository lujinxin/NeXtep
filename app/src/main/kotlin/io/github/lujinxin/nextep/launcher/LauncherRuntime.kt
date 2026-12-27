package io.github.lujinxin.nextep.launcher

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.framework.TaskInfoCompat
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.trigger.TriggerBroadcastContract
import io.github.lujinxin.nextep.trigger.WorkspaceRecoveryPolicy
import io.github.lujinxin.nextep.workspace.RecentTaskSelection
import io.github.lujinxin.nextep.workspace.RecentTaskSelectionContract
import io.github.lujinxin.nextep.workspace.SystemServerWorkspaceBridge
import java.util.concurrent.atomic.AtomicBoolean

object LauncherRuntime {
    internal var recentTaskLocks: ColorOsRecentTaskLocks? = null
    private val receiverRegistered = AtomicBoolean(false)
    private val systemUiReceiverRegistered = AtomicBoolean(false)

    fun onHomeResumed(activity: Activity) {
        if (!LauncherPackageResolver.isWorkspaceActivity(activity)) return
        if (LauncherPackageResolver.usesFrameworkHooks(activity.packageName)) {
            NeXtepLog.info("framework_launcher_lifecycle", "Workspace surface resumed ${activity.componentName}")
        } else {
            LauncherNightIconHook.observe(activity)
        }
        LauncherTransformController.attach(activity)
        LauncherTransformController.setActive(
            SystemServerWorkspaceBridge.isWorkspaceActive(activity),
        )
        // A ROM can host standalone Recents in a second process. The HOME
        // process remains the authority for ordered workspace control requests.
        if (LauncherPackageResolver.isWorkspaceControlProcess(activity)) {
            registerControlReceiver(activity.applicationContext)
        }
        registerSystemUiReceiver(activity.applicationContext)
    }

    fun onWorkspaceSurfaceAttached(context: Context) {
        if (!LauncherPackageResolver.isWorkspaceSurface(context)) return
        registerSystemUiReceiver(context.applicationContext)
    }

    private fun registerSystemUiReceiver(context: Context) {
        runCatching { recentTaskLocks?.register(context) }
            .onFailure { NeXtepLog.warn("recent_task_lock", "Unable to register native lock bridge", it) }
        if (!systemUiReceiverRegistered.compareAndSet(false, true)) return
        try {
            context.registerReceiver(
                systemUiControlReceiver,
                IntentFilter(TriggerBroadcastContract.ACTION_SYSTEMUI_SET_WORKSPACE).apply {
                    addAction(RecentTaskSelectionContract.ACTION_QUERY)
                },
                null,
                Handler(Looper.getMainLooper()),
                Context.RECEIVER_EXPORTED,
            )
            NeXtepLog.info("launcher_runtime", "SystemUI recovery receiver ready")
        } catch (error: Throwable) {
            systemUiReceiverRegistered.set(false)
            NeXtepLog.error("launcher_runtime", "SystemUI recovery receiver failed", error)
        }
    }

    fun redirectActivityLaunch(
        context: Context,
        intent: Intent,
        targetUser: UserHandle,
    ): Boolean {
        if (!LauncherTransformController.isActive() ||
            !LauncherPackageResolver.isCurrentHome(context)
        ) {
            return false
        }
        if (LauncherPackageResolver.usesFrameworkHooks(context.packageName) &&
            (context !is Activity || !LauncherPackageResolver.isWorkspaceActivity(context))
        ) return false
        val component = intent.component ?: context.packageManager.resolveActivity(intent, 0)
            ?.activityInfo
            ?.let { android.content.ComponentName(it.packageName, it.name) }
            ?: return false
        val redirect = LauncherAnimationPolicy.isRedirectTarget(
            context.packageName, component.packageName, component.className,
        )
        if (!redirect) return false
        val userId = TaskInfoCompat.userIdentifier(targetUser)?.takeIf { it >= 0 } ?: return false

        return runCatching {
            context.sendBroadcast(
                TriggerBroadcastContract.launcherAppRequestIntent(
                    context,
                    Intent(intent)
                        .setComponent(component)
                        .putExtra(TriggerBroadcastContract.EXTRA_TARGET_USER, targetUser)
                        .putExtra(
                            TriggerBroadcastContract.EXTRA_TARGET_USER_ID,
                            userId,
                        )
                        .putExtra(
                            TriggerBroadcastContract.EXTRA_BYPASS_MULTI_APP_CHOOSER,
                            true,
                        ),
                ),
            )
            NeXtepLog.info(
                "launcher_redirect",
                "Redirected component=$component user=$userId to SystemUI workspace",
            )
            true
        }.getOrElse { error ->
            NeXtepLog.warn("launcher_redirect", "Redirect failed component=$component", error)
            false
        }
    }

    private fun registerControlReceiver(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return

        val filter = IntentFilter().apply {
            addAction(TriggerBroadcastContract.ACTION_TOGGLE_WORKSPACE)
            addAction(TriggerBroadcastContract.ACTION_SET_WORKSPACE)
            addAction(TriggerBroadcastContract.ACTION_QUERY_WORKSPACE)
        }
        try {
            context.registerReceiver(
                controlReceiver,
                filter,
                TriggerBroadcastContract.CONTROL_PERMISSION,
                Handler(Looper.getMainLooper()),
                Context.RECEIVER_EXPORTED,
            )
            NeXtepLog.info("launcher_runtime", "Control receiver ready package=${context.packageName}")
        } catch (error: Throwable) {
            receiverRegistered.set(false)
            NeXtepLog.error("launcher_runtime", "Control receiver registration failed", error)
        }
    }

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!isOrderedBroadcast) return
            if (!SystemServerWorkspaceBridge.isWorkspaceActive(context) &&
                LauncherTransformController.isActive()
            ) {
                LauncherTransformController.setActive(false)
            }
            val handled = when (intent.action) {
                TriggerBroadcastContract.ACTION_TOGGLE_WORKSPACE ->
                    LauncherTransformController.toggle()
                TriggerBroadcastContract.ACTION_SET_WORKSPACE -> {
                    val active = intent.getBooleanExtra(TriggerBroadcastContract.EXTRA_REQUESTED_ACTIVE, false)
                    val systemActive = SystemServerWorkspaceBridge.isWorkspaceActive(context)
                    if (!WorkspaceRecoveryPolicy.shouldApply(active,
                            intent.getBooleanExtra(TriggerBroadcastContract.EXTRA_ONLY_IF_INACTIVE, false),
                            systemActive)) true
                    else LauncherTransformController.setActive(active && systemActive)
                }
                TriggerBroadcastContract.ACTION_QUERY_WORKSPACE -> true
                else -> false
            }
            if (!handled) return

            resultCode = TriggerBroadcastContract.RESULT_HANDLED
            val response = getResultExtras(true) ?: Bundle()
            response.apply {
                putBoolean(
                    TriggerBroadcastContract.EXTRA_ACTIVE,
                    LauncherTransformController.isActive(),
                )
                putString(TriggerBroadcastContract.EXTRA_HOME_PACKAGE, context.packageName)
                putInt(
                    TriggerBroadcastContract.EXTRA_RUNTIME_PROTOCOL_VERSION,
                    TriggerBroadcastContract.RUNTIME_PROTOCOL_VERSION,
                )
            }
            setResultExtras(response)
        }
    }

    private val systemUiControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == RecentTaskSelectionContract.ACTION_QUERY) {
                if (!isOrderedBroadcast || !LauncherPackageResolver.isCurrentHome(context)) return
                val identity = intent.getParcelableExtra(
                    RecentTaskSelectionContract.EXTRA_IDENTITY, PendingIntent::class.java,
                )
                if (identity?.creatorPackage != TriggerBroadcastContract.SYSTEM_UI_PACKAGE) return
                AppLanguage.updateHostLanguage(intent.getStringExtra(RecentTaskSelectionContract.EXTRA_LANGUAGE_TAG).orEmpty())
                val extras = Bundle()
                resultCode = when (val selection = LauncherRecentTaskSelection.selection()) {
                    RecentTaskSelection.NotVisible -> {
                        // The same package can have a second receiver outside the overview process.
                        if (resultCode == RecentTaskSelectionContract.RESULT_SELECTED ||
                            resultCode == RecentTaskSelectionContract.RESULT_UNAVAILABLE
                        ) return
                        RecentTaskSelectionContract.RESULT_NOT_VISIBLE
                    }
                    is RecentTaskSelection.Selected -> {
                        extras.putInt(RecentTaskSelectionContract.EXTRA_TASK_ID, selection.task.taskId)
                        extras.putInt(RecentTaskSelectionContract.EXTRA_USER_ID, selection.task.userId)
                        extras.putString(RecentTaskSelectionContract.EXTRA_COMPONENT, selection.task.component.flattenToString())
                        RecentTaskSelectionContract.RESULT_SELECTED
                    }
                    is RecentTaskSelection.Unavailable -> {
                        extras.putString(RecentTaskSelectionContract.EXTRA_ERROR, selection.message)
                        RecentTaskSelectionContract.RESULT_UNAVAILABLE
                    }
                }
                setResultExtras(extras)
                return
            }
            if (intent.action != TriggerBroadcastContract.ACTION_SYSTEMUI_SET_WORKSPACE) return
            val identity = intent.getParcelableExtra(
                TriggerBroadcastContract.EXTRA_SYSTEMUI_IDENTITY,
                PendingIntent::class.java,
            )
            if (identity?.creatorPackage != TriggerBroadcastContract.SYSTEM_UI_PACKAGE) {
                NeXtepLog.warn(
                    "launcher_runtime",
                    "Rejected SystemUI recovery sender=${identity?.creatorPackage}",
                )
                return
            }
            LauncherTransformController.attachExistingAssistantWindows(context)
            LauncherTransformController.setActive(
                intent.getBooleanExtra(
                    TriggerBroadcastContract.EXTRA_REQUESTED_ACTIVE,
                    false,
                ) && SystemServerWorkspaceBridge.isWorkspaceActive(context),
            )
        }
    }
}
