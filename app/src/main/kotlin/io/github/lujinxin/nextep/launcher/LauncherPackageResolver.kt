package io.github.lujinxin.nextep.launcher

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import io.github.lujinxin.nextep.trigger.TriggerBroadcastContract

object LauncherPackageResolver {
    internal fun usesFrameworkHooks(packageName: String?): Boolean = when (packageName) {
        "com.miui.home", "com.mi.android.globallauncher", "com.hihonor.android.launcher" -> true
        else -> false
    }

    internal fun isWorkspaceControlProcess(context: Context): Boolean =
        !usesFrameworkHooks(context.packageName) ||
            TriggerBroadcastContract.resolveHomeActivity(context)?.processName == Application.getProcessName()

    internal fun isWorkspaceActivity(activity: Activity): Boolean {
        if (!usesFrameworkHooks(activity.packageName)) return isWorkspaceSurface(activity)
        val home = TriggerBroadcastContract.resolveHomeActivity(activity) ?: return false
        if (home.packageName != activity.packageName) return false
        return activity.componentName.className == home.name ||
            activity.javaClass.name == (home.targetActivity ?: home.name) ||
            isRecentsActivity(activity)
    }

    private fun isRecentsActivity(activity: Activity): Boolean {
        val configured = runCatching {
            val resources = activity.resources
            val resourceId = resources.getIdentifier("config_recentsComponentName", "string", "android")
            if (resourceId == 0) null else ComponentName.unflattenFromString(resources.getString(resourceId))
        }.getOrNull()
        if (configured != null && configured.packageName == activity.packageName &&
            (configured.className == activity.componentName.className ||
                configured.className == activity.javaClass.name)
        ) return true

        // Xiaomi also uses this standalone Activity on builds with OEM recents routing.
        return (activity.packageName == "com.miui.home" || activity.packageName == "com.mi.android.globallauncher") &&
            activity.javaClass.name == "com.miui.home.recents.RecentsActivity"
    }

    fun isCurrentHome(context: Context): Boolean =
        TriggerBroadcastContract.resolveHomePackage(context) == context.packageName

    fun isWorkspaceSurface(context: Context): Boolean =
        isCurrentHome(context) || context.packageName == ASSISTANT_SCREEN_PACKAGE

    fun isAssistantScreen(context: Context): Boolean =
        context.packageName == ASSISTANT_SCREEN_PACKAGE

    private const val ASSISTANT_SCREEN_PACKAGE = "com.coloros.assistantscreen"
}
