package io.github.lujinxin.nextep.launcher

import android.app.Activity
import android.app.Instrumentation
import android.appwidget.AppWidgetHostView
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.os.Process
import android.os.UserHandle
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.systemui.SystemDialogLayoutController
import io.github.lujinxin.nextep.workspace.SystemServerWorkspaceBridge
import io.github.lujinxin.nextep.xposed.HookGuard
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

object ColorOsLauncherHook {
    fun install(module: XposedModule, packageName: String, classLoader: ClassLoader) {
        if (packageName == "com.android.launcher" || packageName == "com.oplus.launcher") {
            HookGuard.run("launcher_night_icon") { LauncherNightIconHook.install(module) }
            HookGuard.run("launcher_live_recents_card") { ColorOsRecentsCardHook.install(module, classLoader) }
            HookGuard.run("launcher_recents_card_touch") { ColorOsRecentsTouchHook.install(module, classLoader) }
            HookGuard.run("launcher_main_activity") { installMainActivityHook(module) }
        }
        HookGuard.run("launcher_menu_geometry") { LauncherMenuGeometryController.install(module, classLoader) }
        HookGuard.run("launcher_shortcut_menu") {
            LauncherShortcutMenuController.install(module)
        }
        HookGuard.run("launcher_dialog_layout") {
            Class.forName("android.view.WindowManagerGlobal").declaredMethods
                .filter { method ->
                    method.name in setOf("addView", "updateViewLayout") &&
                        method.parameterTypes.firstOrNull() == View::class.java
                }
                .forEach { method ->
                    method.isAccessible = true
                    module.hook(method).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val view = chain.getArg(0) as? View
                            val params = chain.args.getOrNull(1) as? WindowManager.LayoutParams
                            if (view != null && params != null &&
                                LauncherPackageResolver.isCurrentHome(view.context)
                            ) {
                                HookGuard.run("launcher_dialog_layout_apply") {
                                    LauncherShortcutMenuController.beforeLayout(params)
                                    // Dialogs have their own windows and do not inherit the
                                    // Activity decor transform. Resize the actual window so
                                    // its text, buttons and native input share the same bounds.
                                    SystemDialogLayoutController.beforeLayout(
                                        view, params, includeApplicationDialogs = true,
                                    )
                                }
                            }
                            return chain.proceed()
                        }
                    })
                }
        }
        if (packageName == "com.android.launcher") {
            val iconAnchor = LauncherAnimationPolicy.iconAnchorResolver(View::class.java, classLoader::loadClass)
            HookGuard.run("launcher_workspace_icon_prestart") {
                val preStart = classLoader.loadClass("com.android.launcher3.BaseQuickstepLauncher")
                    .getDeclaredMethod("preStartActivity", View::class.java, Intent::class.java)
                check(preStart.returnType == Void.TYPE && !java.lang.reflect.Modifier.isStatic(preStart.modifiers))
                preStart.isAccessible = true
                module.hook(preStart).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val source = chain.getArg(0) as? View ?: return chain.proceed()
                        val intent = chain.getArg(1) as? Intent ?: return chain.proceed()
                        val target = intent.component ?: return chain.proceed()
                        val anchor = iconAnchor(source) ?: return chain.proceed()
                        // Both icon DOWN and click can request OplusPreStartingContent before
                        // execStartActivity. SystemUI launches the real task with its own snapshot.
                        // The extra fullscreen preview can still be behind it during a quick HOME.
                        val skip = LauncherAnimationPolicy.skipIconPreStart(
                            workspace = anchor.isAttachedToWindow &&
                                LauncherTransformController.canUseWorkspaceAnimations(anchor.rootView),
                            widget = source is AppWidgetHostView,
                            action = intent.action,
                            homePackage = anchor.context.packageName,
                            targetPackage = target.packageName,
                            targetClass = target.className,
                        )
                        return if (skip) null else chain.proceed()
                    }
                })
            }
            HookGuard.run("launcher_recent_task_locks") {
                val locks = ColorOsRecentTaskLocks(classLoader)
                LauncherRuntime.recentTaskLocks = locks
                HookGuard.run("launcher_recent_task_lock_observer") { locks.installObserver(module) }
            }
            HookGuard.run("launcher_recent_task_selection") {
                val recents = classLoader.loadClass("com.android.quickstep.views.RecentsView")
                listOf(
                    recents.getDeclaredMethod("onAttachedToWindow"),
                    recents.getDeclaredMethod("setOverviewStateEnabled", Boolean::class.javaPrimitiveType),
                ).forEach { method ->
                    method.isAccessible = true
                    module.hook(method).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val result = chain.proceed()
                            (chain.thisObject as? View)?.let(LauncherRecentTaskSelection::observe)
                            return result
                        }
                    })
                }
            }
            ColorOsHomeReturnTargetHook.install(module, classLoader, iconAnchor)
            HookGuard.run("launcher_workspace_home_gesture_animation") {
                // Gesture HOME uses OplusLauncherSwipeHandlerV2Impl, not liteAppCloseAnim.
                // Its native light-animation branch disables the floating-icon spring while
                // retaining the OEM gesture factory, completion callbacks and surface cleanup.
                // The spring's icon coordinates assume an unscaled Launcher root.
                val features = classLoader.loadClass("com.android.common.util.AppFeatureUtils")
                val method = features.getDeclaredMethod("isHomeGestureLightAnimation")
                check(method.returnType == Boolean::class.javaPrimitiveType) {
                    "Unexpected ColorOS home-gesture animation signature"
                }
                method.isAccessible = true
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (!LauncherTransformController.canUseWorkspaceAnimations()) return chain.proceed()
                        return true
                    }
                })
                NeXtepLog.info(
                    "launcher_workspace_home_gesture_animation",
                    "Native light HOME gesture hook installed",
                )
            }
            HookGuard.run("launcher_workspace_close_animation") {
                // ColorOS already provides an icon-free animated return for special surfaces.
                // Its icon spring assumes an unscaled Launcher and is invalid in our workspace.
                val manager = classLoader.loadClass(
                    "com.android.launcher3.OplusQuickstepTransitionManagerImpl",
                )
                val method = manager.declaredMethods.single {
                    it.name == "liteAppCloseAnim" && it.returnType == Boolean::class.javaPrimitiveType &&
                        it.parameterTypes.size == 1 && it.parameterTypes[0].isArray
                }
                method.isAccessible = true
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (!LauncherTransformController.canUseWorkspaceAnimations() ||
                            !LauncherAnimationPolicy.canOverrideClose(chain.args.firstOrNull())
                        ) return chain.proceed()
                        NeXtepLog.info("launcher_workspace_close_animation", "Using native light return animation")
                        return true
                    }
                })
            }
        }
        if (packageName != ASSISTANT_SCREEN_PACKAGE) {
            HookGuard.run("launcher_home_touch") {
                val decor = Class.forName("com.android.internal.policy.DecorView")
                val dispatchTouchEvent = decor.getDeclaredMethod(
                    "dispatchTouchEvent",
                    MotionEvent::class.java,
                )
                dispatchTouchEvent.isAccessible = true
                module.hook(dispatchTouchEvent).intercept(LauncherTouchHooker())
            }
            HookGuard.run("launcher_home_proxy_touch") {
                val dragLayer = classLoader.loadClass("com.android.launcher3.views.BaseDragLayer")
                val proxyTouchEvent = dragLayer.getDeclaredMethod(
                    "proxyTouchEvent",
                    MotionEvent::class.java,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
                proxyTouchEvent.isAccessible = true
                module.hook(proxyTouchEvent).intercept(LauncherTouchHooker(fromGestureProxy = true))
            }
        }
        HookGuard.run("launcher_hooks") {
            val onPostResume = Activity::class.java.getDeclaredMethod("onPostResume")
            onPostResume.isAccessible = true
            module.hook(onPostResume).intercept(LauncherLifecycleHooker(module))
            if (packageName == ASSISTANT_SCREEN_PACKAGE) {
                installAssistantWindowHooks(module)
            }
            Instrumentation::class.java.declaredMethods
                .filter { method ->
                    method.name == "execStartActivity" &&
                        method.parameterTypes.any { it == Intent::class.java }
                }
                .forEach { method ->
                    method.isAccessible = true
                    module.hook(method).intercept(LauncherStartActivityHooker())
                }
            NeXtepLog.info("launcher_hooks", "Public Activity hooks installed for $packageName")
        }
    }

    private fun installMainActivityHook(module: XposedModule) {
        val contextField = LauncherApps::class.java.getDeclaredField("mContext").apply { isAccessible = true }
        val method = LauncherApps::class.java.getMethod(
            "startMainActivity", ComponentName::class.java, UserHandle::class.java,
            Rect::class.java, Bundle::class.java,
        )
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val context = runCatching { contextField.get(chain.thisObject) as? Context }.getOrNull()
                    ?: return chain.proceed()
                val component = chain.args.getOrNull(0) as? ComponentName ?: return chain.proceed()
                val user = chain.args.getOrNull(1) as? UserHandle ?: return chain.proceed()
                // ColorOS can use LauncherApps directly, outside Instrumentation.execStartActivity.
                val intent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    .apply { sourceBounds = chain.args.getOrNull(2) as? Rect }
                return if (LauncherRuntime.redirectActivityLaunch(context, intent, user)) null else chain.proceed()
            }
        })
    }

    private fun installAssistantWindowHooks(module: XposedModule) {
        HookGuard.run("assistant_attach_hook") {
            val onAttachedToWindow = View::class.java.getDeclaredMethod("onAttachedToWindow")
            onAttachedToWindow.isAccessible = true
            module.hook(onAttachedToWindow).intercept(WorkspaceSurfaceAttachHooker())
        }
        HookGuard.run("assistant_touch_hook") {
            val rootDispatchTouch = ViewGroup::class.java.getDeclaredMethod(
                "dispatchTouchEvent",
                MotionEvent::class.java,
            )
            rootDispatchTouch.isAccessible = true
            module.hook(rootDispatchTouch).intercept(WorkspaceSurfaceTouchHooker())
        }
        HookGuard.run("assistant_window_add_hook") {
            Class.forName("android.view.WindowManagerGlobal").declaredMethods
                .filter { method ->
                    method.name == "addView" &&
                        method.parameterTypes.firstOrNull() == View::class.java
                }
                .forEach { method ->
                    method.isAccessible = true
                    module.hook(method).intercept(AssistantWindowAddHooker())
                }
        }
        HookGuard.run("assistant_view_root_hook") {
            Class.forName("android.view.ViewRootImpl").declaredMethods
                .filter { method ->
                    method.name == "setView" &&
                        method.parameterTypes.firstOrNull() == View::class.java
                }
                .forEach { method ->
                    method.isAccessible = true
                    module.hook(method).intercept(AssistantViewRootHooker())
                }
        }
    }
}

class AssistantWindowAddHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val view = chain.getArg(0) as? View
        val result = chain.proceed()
        view?.post {
            LauncherRuntime.onWorkspaceSurfaceAttached(view.context)
            LauncherTransformController.attach(view)
            LauncherTransformController.setActive(
                SystemServerWorkspaceBridge.isWorkspaceActive(view.context),
            )
        }
        return result
    }
}

class AssistantViewRootHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val view = chain.getArg(0) as? View
        val result = chain.proceed()
        if (view != null) {
            view.post {
                NeXtepLog.info(
                    "assistant_root",
                    "Attached ${view.javaClass.name} size=${view.width}x${view.height}",
                )
                LauncherRuntime.onWorkspaceSurfaceAttached(view.context)
                LauncherTransformController.attach(view)
                LauncherTransformController.setActive(
                    SystemServerWorkspaceBridge.isWorkspaceActive(view.context),
                )
            }
        }
        return result
    }
}

private const val ASSISTANT_SCREEN_PACKAGE = "com.coloros.assistantscreen"

class LauncherStartActivityHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val intent = chain.args.firstOrNull { it is Intent } as? Intent
        val context = chain.args.firstOrNull { it is Context } as? Context
        val targetUser = chain.args.firstOrNull { it is UserHandle } as? UserHandle
            ?: Process.myUserHandle()
        if (intent != null && context != null &&
            LauncherRuntime.redirectActivityLaunch(context, intent, targetUser)
        ) {
            return null
        }
        return chain.proceed()
    }
}

class LauncherLifecycleHooker(private val module: XposedModule) : XposedInterface.Hooker {
    private val configurationMethods = mutableSetOf<Method>()

    override fun intercept(chain: XposedInterface.Chain): Any? {
        val activity = chain.thisObject as? Activity
        val result = chain.proceed()
        if (activity != null) {
            HookGuard.run("launcher_configuration_install") {
                installConfigurationHook(activity)
            }
            HookGuard.run("launcher_lifecycle") {
                LauncherRuntime.onHomeResumed(activity)
            }
        }
        return result
    }

    private fun installConfigurationHook(activity: Activity) {
        if (!LauncherPackageResolver.isWorkspaceActivity(activity)) return
        // ColorOS changes its grid/device profile before calling Activity.super.
        // Resolve the actual override, including inherited OEM implementations,
        // before onHomeResumed can apply our first transform to this Activity.
        val method = activity.javaClass.getMethod("onConfigurationChanged", Configuration::class.java)
        if (method in configurationMethods) return
        method.isAccessible = true
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                (chain.thisObject as? Activity)?.let { target ->
                    HookGuard.run("launcher_configuration") {
                        LauncherTransformController.prepareForConfigurationChange(target)
                    }
                }
                return chain.proceed()
            }
        })
        configurationMethods += method
    }
}

internal class LauncherTouchHooker(
    private val fromGestureProxy: Boolean = false,
    private val trackColorOsRecents: Boolean = true,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        val event = chain.getArg(0) as? MotionEvent ?: return chain.proceed()
        val inverse = if (fromGestureProxy) {
            LauncherTransformController.proxyHomeTouchTransform(view, event)
        } else {
            LauncherTransformController.homeTouchTransform(view)
        } ?: return chain.proceed()
        val mappedEvent = MotionEvent.obtain(event)
        return try {
            mappedEvent.transform(inverse)
            val args = chain.args.toTypedArray()
            args[0] = mappedEvent
            if (trackColorOsRecents && event.actionMasked == MotionEvent.ACTION_DOWN) {
                ColorOsRecentsTouchHook.withScreenDown(event) { chain.proceed(args) }
            } else chain.proceed(args)
        } finally {
            mappedEvent.recycle()
        }
    }
}

class WorkspaceSurfaceAttachHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val view = chain.thisObject as? View
        val result = chain.proceed()
        if (view != null && view.rootView === view) {
            view.post {
                LauncherRuntime.onWorkspaceSurfaceAttached(view.context)
                LauncherTransformController.attach(view)
                LauncherTransformController.setActive(
                    SystemServerWorkspaceBridge.isWorkspaceActive(view.context),
                )
            }
        }
        return result
    }
}

class WorkspaceSurfaceTouchHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val view = chain.thisObject as? ViewGroup ?: return chain.proceed()
        if (view.rootView !== view) return chain.proceed()
        val event = chain.getArg(0) as? MotionEvent
        val transform = LauncherTransformController.mapToContent(view, event)
        return try {
            chain.proceed()
        } finally {
            LauncherTransformController.mapToScreen(event, transform)
        }
    }
}
