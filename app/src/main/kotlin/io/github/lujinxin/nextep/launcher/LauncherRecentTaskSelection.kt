package io.github.lujinxin.nextep.launcher

import android.content.ComponentName
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.RecentTaskSelection
import io.github.lujinxin.nextep.workspace.SelectedRecentTask
import java.lang.ref.WeakReference

internal object LauncherRecentTaskSelection {
    private var overviewType: Class<*>? = null
    private var attachedOverview = WeakReference<View>(null)

    fun install(module: XposedModule, loader: ClassLoader) {
        // ColorOS Launcher 17.6.3 obfuscates the RecentsView base class. The
        // concrete LauncherRecentsView and the centered-card accessor are named.
        val type = sequenceOf(
            "com.android.quickstep.views.RecentsView",
            "com.android.quickstep.views.LauncherRecentsView",
        ).firstNotNullOfOrNull { name ->
            try {
                loader.loadClass(name).asSubclass(View::class.java)
            } catch (_: ClassNotFoundException) {
                null
            }
        } ?: error("ColorOS overview view is unavailable")
        overviewType = type

        val attach = checkNotNull(findMethod(type, "onAttachedToWindow"))
        module.hook(attach).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return result
                if (type.isInstance(view)) {
                    attachedOverview = WeakReference(view)
                    LauncherRuntime.onWorkspaceSurfaceAttached(view.context)
                }
                return result
            }
        })
        NeXtepLog.info("launcher_recent_task_selection", "Bound overview ${type.name}")
    }

    fun selection(): RecentTaskSelection {
        val type = overviewType ?: return RecentTaskSelection.NotVisible
        val root = LauncherTransformController.homeDecor()
        val view = root?.let { findVisibleOverview(it, type) }
            ?: attachedOverview.get()?.takeIf { root == null && isVisibleOverview(it) }
            ?: return RecentTaskSelection.NotVisible
        return runCatching {
            val card = centeredCard(view)
                ?: return@runCatching RecentTaskSelection.Unavailable(
                    AppLanguage.string(view.context, R.string.recent_center_task),
                )
            val grouped = call(card, "containsMultipleTasks") as? Boolean ?: run {
                val taskIds = checkNotNull(call(card, "getTaskIds") as? IntArray) { "Card has no task IDs" }
                taskIds.count { it >= 0 } > 1
            }
            if (grouped) {
                return@runCatching RecentTaskSelection.Unavailable(
                    AppLanguage.string(view.context, R.string.recent_exit_split),
                )
            }
            val task = checkNotNull(call(card, "getTask"))
            val taskId = call(task, "getId") as Int
            val userId = call(task, "getUserId") as Int
            val component = call(task, "getTopComponent") as? ComponentName
                ?: error("Card has no component")
            check(taskId >= 0 && userId >= 0)
            RecentTaskSelection.Selected(SelectedRecentTask(taskId, userId, component))
        }.getOrElse { error ->
            NeXtepLog.warn("launcher_recent_task_selection", "Unable to read the centered card", error)
            RecentTaskSelection.Unavailable(AppLanguage.string(view.context, R.string.recent_unrecognized))
        }
    }

    private fun findVisibleOverview(view: View, type: Class<*>): View? {
        if (!view.isShown) return null
        if (type.isInstance(view)) return view.takeIf(::isVisibleOverview)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findVisibleOverview(view.getChildAt(index), type)?.let { return it }
            }
        }
        return null
    }

    private fun isVisibleOverview(view: View): Boolean {
        if (!view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE ||
            !view.getGlobalVisibleRect(Rect())
        ) return false

        // Quickstep can retain the deck while HOME is showing. Its rendered content
        // alpha distinguishes that hidden deck from cards the user actually sees.
        val contentAlpha = runCatching { call(view, "getContentAlpha") as? Float }.getOrNull()
        return (contentAlpha ?: view.alpha) > 0f
    }

    private fun centeredCard(view: View): View? {
        val nearest = method(view, "getTaskViewNearestToCenterOfScreen")
        if (nearest != null) return nearest.invoke(view) as? View

        // On builds without the named getter, compare actual card positions in the
        // transformed Recent Apps viewport. The task-list order can differ from it.
        val group = view as? ViewGroup ?: return null
        val taskAt = method(view, "getTaskViewAt", Integer.TYPE) ?: return null
        val viewport = screenBounds(group)
        val centerX = viewport.centerX()
        val centerY = viewport.centerY()
        return (0 until group.childCount).asSequence()
            .mapNotNull { taskAt.invoke(group, it) as? View }
            .filter { it.isShown && it.getGlobalVisibleRect(Rect()) }
            .map { it to screenBounds(it) }
            .filter { (_, bounds) -> bounds.contains(centerX, centerY) }
            .minByOrNull { (_, bounds) ->
                val dx = bounds.centerX() - centerX
                val dy = bounds.centerY() - centerY
                dx * dx + dy * dy
            }
            ?.first
    }

    private fun screenBounds(view: View): RectF {
        val matrix = Matrix().also(view::transformMatrixToGlobal)
        return RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()).also { matrix.mapRect(it) }
    }

    private fun call(target: Any, name: String): Any? = method(target, name)?.invoke(target)

    private fun method(target: Any, name: String, vararg parameters: Class<*>) =
        findMethod(target.javaClass, name, *parameters)

    private fun findMethod(root: Class<*>, name: String, vararg parameters: Class<*>) =
        generateSequence(root) { it.superclass }
            .firstNotNullOfOrNull { type ->
                type.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.contentEquals(parameters) }
            }?.apply { isAccessible = true }
}
