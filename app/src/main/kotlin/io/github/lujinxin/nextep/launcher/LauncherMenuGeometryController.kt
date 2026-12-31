package io.github.lujinxin.nextep.launcher

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.provider.Settings
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.xposed.HookGuard
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.math.abs

/** COUI's detached menu uses the display origin, not HOME's translated decor origin. */
internal object LauncherMenuGeometryController {
    private val menuAnchor = ThreadLocal<View?>()

    fun install(module: XposedModule, loader: ClassLoader, placement: Method?) {
        // Older launchers without the container accessor expose the original COUI helper.
        val locate = placement ?: loader.loadClass("com.coui.appcompat.poplist.i").getDeclaredMethod(
            "j", View::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        module.hook(locate).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val anchor = chain.getArg(0) as? View ?: return chain.proceed()
                if (!LauncherTransformController.isActive() ||
                    !Settings.canDrawOverlays(anchor.context) ||
                    !LauncherPackageResolver.isCurrentHome(anchor.context)) return chain.proceed()
                val previous = menuAnchor.get()
                menuAnchor.set(anchor)
                return try {
                    chain.proceed()
                } finally {
                    if (previous == null) menuAnchor.remove() else menuAnchor.set(previous)
                }
            }
        })
        module.hook(View::class.java.getDeclaredMethod("getLocationOnScreen", IntArray::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    if (menuAnchor.get()?.rootView === chain.thisObject) {
                        val location = chain.getArg(0) as IntArray
                        // COUI subtracts this origin from the physical visible display frame.
                        // Subtracting HOME's workspace translation invents a bottom inset,
                        // squeezing folder shortcut rows into a fraction of their height.
                        location[0] = 0
                        location[1] = 0
                    }
                    return result
                }
            })
        HookGuard.run("launcher_menu_anchor") {
            installAnchorMapping(module, loader, LauncherMenuBinding.locationHelper(locate))
        }
        NeXtepLog.info("launcher_menu_geometry", "Bound menu placement ${locate.declaringClass.name}.${locate.name}")
    }

    private fun installAnchorMapping(module: XposedModule, loader: ClassLoader, helper: Class<*>) {
        val rectangles = helper.declaredFields.filter {
            it.type == Rect::class.java && !Modifier.isStatic(it.modifiers)
        }.onEach { it.isAccessible = true }
        val iconType = loader.loadClass("com.android.launcher3.BubbleTextView")
        val iconBounds = runCatching {
            iconType.getMethod("getIconBounds", Rect::class.java).apply { isAccessible = true }
        }.getOrNull()

        // COUI finalizes the anchor before computing available space and choosing
        // a menu edge. Its other single-View callback receives the root instead.
        val callbacks = helper.declaredMethods.filter {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(View::class.java))
        }
        check(callbacks.isNotEmpty() && rectangles.isNotEmpty())
        val mapAnchor = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val anchor = menuAnchor.get() ?: return chain.proceed()
                if (chain.getArg(0) === anchor && iconType.isInstance(anchor) && anchor.isAttachedToWindow &&
                    anchor.rootView === LauncherTransformController.homeDecor()
                ) {
                    HookGuard.run("launcher_menu_anchor") {
                        val bounds = rectangles.mapNotNull { it.get(chain.thisObject) as? Rect }
                        mapAnchorBounds(anchor, bounds, iconBounds)
                    }
                }
                return chain.proceed()
            }
        }
        callbacks.forEach { module.hook(it).intercept(mapAnchor) }
    }

    private fun mapAnchorBounds(anchor: View, bounds: List<Rect>, iconBounds: Method?) {
        val rootToScreen = Matrix().also(anchor.rootView::transformMatrixToGlobal)
        if (rootToScreen.isIdentity || !rootToScreen.rectStaysRect()) return
        // RotatingPopupLocate maps the center to the display, then undoes the
        // root matrix and builds a layout-sized box. Identify only that box.
        val center = floatArrayOf(anchor.width / 2f, anchor.height / 2f)
        Matrix().also(anchor::transformMatrixToGlobal).mapPoints(center)
        val point = FloatArray(2)
        val box = bounds.singleOrNull {
            if (it.isEmpty || it.width() != anchor.width || it.height() != anchor.height) return@singleOrNull false
            point[0] = it.exactCenterX()
            point[1] = it.exactCenterY()
            rootToScreen.mapPoints(point)
            abs(point[0] - center[0]) <= 1f && abs(point[1] - center[1]) <= 1f
        } ?: return

        // Launcher adds the icon's local insets and the menu gap later. Map
        // the icon edges, then leave those same insets for Launcher to apply.
        val icon = Rect()
        iconBounds?.invoke(anchor, icon)
        if (icon.isEmpty) icon.set(0, 0, anchor.width, anchor.height)
        icon.offset(box.left, box.top)
        val display = RectF(icon)
        if (!rootToScreen.mapRect(display) || display.isEmpty) return
        val mapped = Rect().also(display::round)
        box.set(
            box.left + mapped.left - icon.left, box.top + mapped.top - icon.top,
            box.right + mapped.right - icon.right, box.bottom + mapped.bottom - icon.bottom,
        )
        NeXtepLog.debug("launcher_menu_anchor", "Icon bounds $icon -> $mapped")
    }
}
