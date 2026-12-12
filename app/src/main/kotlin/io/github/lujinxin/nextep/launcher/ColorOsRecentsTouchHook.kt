package io.github.lujinxin.nextep.launcher

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.lujinxin.nextep.xposed.HookGuard
import java.lang.reflect.Modifier

/** Keep the OEM's front-to-back search, but test the visible, translated thumbnail. */
internal object ColorOsRecentsTouchHook {
    private val screenDown = ThreadLocal<MotionEvent>()

    fun withScreenDown(event: MotionEvent, dispatch: () -> Any?): Any? {
        // A nested gesture proxy may already have received Launcher-local coordinates.
        if (screenDown.get() != null) return dispatch()
        screenDown.set(event)
        return try { dispatch() } finally { screenDown.remove() }
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        val controller = loader.loadClass("com.android.launcher3.uioverrides.touchcontrollers.TaskViewTouchController")
        val task = controller.getDeclaredField("mTaskBeingDragged").type
        val layer = loader.loadClass("com.android.launcher3.views.BaseDragLayer")
        val thumbnail = task.getDeclaredMethod("getThumbnail").apply { isAccessible = true }
        check(View::class.java.isAssignableFrom(thumbnail.returnType))
        fun bounds(card: View, event: MotionEvent): RectF? {
            if (!task.isInstance(card) || !card.isAttachedToWindow ||
                !LauncherTransformController.canUseWorkspaceAnimations(card.rootView)
            ) return null
            return runCatching {
                val preview = thumbnail.invoke(card) as? View ?: return null
                if (!preview.isShown || preview.width <= 0 || preview.height <= 0 ||
                    preview.rootView !== card.rootView
                ) return null
                val rect = RectF(0f, 0f, preview.width.toFloat(), preview.height.toFloat())
                preview.clipBounds?.let { if (!rect.intersect(RectF(it))) return null }
                val matrix = Matrix().also(preview::transformMatrixToGlobal)
                if (!matrix.mapRect(rect) || rect.isEmpty || event.rawY < rect.top) return null
                rect
            }.getOrNull()
        }

        // The settled deck compares the controller's private Rect with getX/Y.
        // Translate just that Rect into the current event space, leaving drag distances,
        // title controls, desktop gestures and all other geometry queries unchanged.
        val intercept = controller.getDeclaredMethod("onControllerInterceptTouchEvent", MotionEvent::class.java)
        val hitRect = controller.getDeclaredField("mTaskViewHitRect").apply { isAccessible = true }
        val active = ThreadLocal<Pair<Rect, MotionEvent>>()
        module.deoptimize(intercept)
        module.hook(intercept).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val event = chain.getArg(0) as? MotionEvent ?: return chain.proceed()
                if (screenDown.get() == null || event.actionMasked != MotionEvent.ACTION_DOWN) return chain.proceed()
                val rect = hitRect.get(chain.thisObject) as? Rect ?: return chain.proceed()
                active.set(rect to event)
                return try { chain.proceed() } finally { active.remove() }
            }
        })
        val measure = layer.getDeclaredMethod("getDescendantRectRelativeToSelf",
            View::class.java, Rect::class.java, Boolean::class.javaPrimitiveType)
        module.hook(measure).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val (rect, local) = active.get() ?: return result
                if (rect !== chain.getArg(1)) return result
                val down = screenDown.get() ?: return result
                val card = chain.getArg(0) as? View ?: return result
                val visible = bounds(card, down) ?: return result
                val dragLayer = chain.thisObject as? View ?: return result
                val inverse = Matrix()
                if (!Matrix().also(dragLayer::transformMatrixToGlobal).invert(inverse)) return result
                val point = floatArrayOf(down.rawX, down.rawY)
                inverse.mapPoints(point)
                if (inverse.mapRect(visible)) {
                    visible.offset(local.x - point[0], local.y - point[1])
                    visible.round(rect)
                }
                return result
            }
        })

        // The tap controller and the drag controller's fallback ask for a boolean directly.
        val directHit = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val down = screenDown.get() ?: return chain.proceed()
                val card = chain.getArg(0) as? View ?: return chain.proceed()
                val visible = bounds(card, down) ?: return chain.proceed()
                return visible.contains(down.rawX, down.rawY)
            }
        }
        HookGuard.run("launcher_card_tap") {
            module.hook(layer.getDeclaredMethod("isEventOverView", View::class.java, MotionEvent::class.java))
                .intercept(directHit)
        }
        // While the deck is moving 17.6.3 instead subtracts translations in a
        // dedicated helper shared by the tap and drag controllers.
        HookGuard.run("launcher_moving_card_touch") {
            val hit = loader.loadClass("o19").declaredMethods.single {
                Modifier.isStatic(it.modifiers) && it.returnType == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes.contentEquals(arrayOf(task, layer, MotionEvent::class.java, Integer.TYPE))
            }
            module.hook(hit).intercept(directHit)
        }
    }
}
