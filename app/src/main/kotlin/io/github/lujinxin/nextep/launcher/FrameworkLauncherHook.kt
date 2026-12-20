package io.github.lujinxin.nextep.launcher

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.view.MotionEvent
import io.github.libxposed.api.XposedModule
import io.github.lujinxin.nextep.xposed.HookGuard

/** Fit supported launchers at their Android window boundary. */
internal object FrameworkLauncherHook {
    fun install(module: XposedModule) {
        HookGuard.run("framework_launcher_lifecycle") {
            val method = Activity::class.java.getDeclaredMethod("onPostResume")
            method.isAccessible = true
            module.hook(method).intercept(LauncherLifecycleHooker(module))
        }
        HookGuard.run("framework_launcher_touch") {
            val method = Class.forName("com.android.internal.policy.DecorView")
                .getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
            method.isAccessible = true
            module.hook(method).intercept(LauncherTouchHooker(trackColorOsRecents = false))
        }
        HookGuard.run("framework_launcher_start_activity") {
            Instrumentation::class.java.declaredMethods
                .filter { method ->
                    method.name == "execStartActivity" &&
                        method.parameterTypes.any { it == Intent::class.java }
                }
                .forEach { method ->
                    method.isAccessible = true
                    module.hook(method).intercept(LauncherStartActivityHooker())
                }
        }
    }
}
