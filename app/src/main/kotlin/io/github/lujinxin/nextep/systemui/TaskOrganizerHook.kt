package io.github.lujinxin.nextep.systemui

import android.app.ActivityManager.RunningTaskInfo
import android.view.SurfaceControl
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.lujinxin.nextep.framework.TaskSurfaceCompat
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.xposed.HookGuard
import java.lang.reflect.Method

internal object TaskOrganizerHook {
    private val installed = mutableSetOf<Method>()
    private val callbacks = setOf("onTaskAppeared", "onTaskInfoChanged", "onTaskVanished")

    fun install(module: XposedModule, loader: ClassLoader) {
        if (TaskSurfaceCompat.isHonorDevice) HookGuard.run("honor_task_organizer") {
            // Observe SystemUI's own registration, even if the OEM renamed or
            // subclassed ShellTaskOrganizer. Do not register a competing organizer.
            val register = honorOrganizerRegistration(loader)
            module.hook(register).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val organizer = chain.thisObject ?: return chain.proceed()
                    HookGuard.run("honor_task_callbacks") { observe(module, organizer.javaClass) }
                    val result = chain.proceed()
                    // Tasks already running at registration may never emit onTaskAppeared.
                    HookGuard.run("honor_task_snapshot") snapshot@{
                        val tasks = result as? List<*> ?: return@snapshot
                        for (entry in tasks.filterNotNull()) {
                            val info = entry.javaClass.getMethod("getTaskInfo").invoke(entry) as? RunningTaskInfo
                                ?: continue
                            val leash = entry.javaClass.getMethod("getLeash").invoke(entry) as? SurfaceControl
                                ?: continue
                            if (leash.isValid) TaskSurfaceCompat.observeTaskInfo(info, leash)
                        }
                        NeXtepLog.info("honor_task_organizer", "Observed ${organizer.javaClass.name} tasks=${tasks.size}")
                    }
                    return result
                }
            })
        }
        HookGuard.run("task_surface_ownership") {
            observe(module, loader.loadClass("com.android.wm.shell.ShellTaskOrganizer"))
        }
    }

    // Resolved only in Honor SystemUI under HookGuard, never called by the settings APK.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private fun honorOrganizerRegistration(loader: ClassLoader): Method =
        loader.loadClass("android.window.TaskOrganizer").getDeclaredMethod("registerOrganizer")

    @Synchronized
    private fun observe(module: XposedModule, type: Class<*>) {
        val methods = if (TaskSurfaceCompat.isHonorDevice) type.methods else type.declaredMethods
        val candidates = methods.filter {
            it.name in callbacks && it.parameterTypes.firstOrNull() == RunningTaskInfo::class.java
        }
        check(candidates.map { it.name }.toSet().containsAll(callbacks)) { "Incomplete task ownership callbacks" }
        for (method in candidates) {
            if (method in installed) continue
            method.isAccessible = true
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val info = chain.args.firstOrNull() as? RunningTaskInfo
                    if (info != null) HookGuard.run("task_surface_ownership_update") {
                        if (method.name == "onTaskVanished") {
                            TaskSurfaceCompat.forgetTaskSurface(info.taskId)
                        } else {
                            val leash = if (method.name == "onTaskAppeared") {
                                chain.args.getOrNull(1) as? SurfaceControl
                            } else null
                            TaskSurfaceCompat.observeTaskInfo(info, leash)
                        }
                    }
                    val result = chain.proceed()
                    if (info != null) HookGuard.run("workspace_task_refresh") { SystemUiRuntime.onTasksChanged() }
                    return result
                }
            })
            installed.add(method)
        }
    }
}
