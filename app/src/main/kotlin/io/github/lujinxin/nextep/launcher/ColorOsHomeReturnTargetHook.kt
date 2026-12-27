package io.github.lujinxin.nextep.launcher

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.xposed.HookGuard
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/** Convert ColorOS return-to-launcher targets to the visible workspace coordinates. */
internal object ColorOsHomeReturnTargetHook {
    private val mappedHomeFactories = Collections.synchronizedMap(WeakHashMap<Any, LauncherHomeIconTransform>())

    private class IconTarget(val view: View, val anchor: View) {
        var bounds: RectF? = null
    }

    private class FloatingIconTarget(anchor: View, val launcherBounds: RectF) {
        val anchor = WeakReference(anchor)
        val displayBounds = RectF()
    }

    fun install(module: XposedModule, classLoader: ClassLoader, iconAnchor: (View) -> View?) {
        HookGuard.run("launcher_workspace_swipe_home_target") { installSwipeHome(module, classLoader, iconAnchor) }
        HookGuard.run("launcher_workspace_floating_home_target") {
            installFloatingIconSwipeHome(module, classLoader, iconAnchor)
        }
        HookGuard.run("launcher_workspace_app_close_target") { installAppClose(module, classLoader, iconAnchor) }
        HookGuard.run("launcher_workspace_swipe_home_start") { installSwipeHomeStart(module, classLoader) }
    }

    private fun installSwipeHomeStart(module: XposedModule, loader: ClassLoader) {
        val params = loader.loadClass("com.android.launcher3.anim.engine.factory.SwipeToHomeAnimRunner\$Params")
        val callbacks = params.getDeclaredMethod("getCallbacks").returnType
        val signature = arrayOf(
            RectF::class.java, Matrix::class.java, Matrix::class.java, Float::class.javaPrimitiveType!!,
            params.getDeclaredMethod("getTransformParams").returnType,
            params.getDeclaredMethod("getTaskViewSimulator").returnType,
            params.getDeclaredMethod("getHomeAnimationFactory").returnType,
        )
        val start = callbacks.declaredFields.map { it.type }.distinct()
            .filter { it.name.startsWith("com.oplus.quickstep.gesture.") }
            .flatMap { it.declaredMethods.asList() }.single {
                it.returnType == Boolean::class.javaPrimitiveType && it.parameterTypes.contentEquals(signature)
            }
        val creator = loader.loadClass("com.android.launcher3.anim.engine.creator.SwipeToHomeAnimCreator\$Companion")
        creator.declaredMethods.filter {
            it.name.startsWith("buildSpringAnimation") && it.parameterTypes.firstOrNull() == params
        }.forEach { module.deoptimize(it) }
        module.hook(start).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val factory = chain.getArg(6) ?: return result
                val transform = mappedHomeFactories.remove(factory) ?: return result
                val bounds = chain.getArg(0) as? RectF ?: return result
                // The simulator retains its native matrix for gesture math. Its output rect
                // becomes the fresh HOME spring's start, beside our display-space icon end.
                // A connected spring already starts at the preceding on-screen frame.
                // The return flag describes Recents visibility. Both branches fill the rect.
                if (!bounds.isEmpty && LauncherTransformController.canUseWorkspaceAnimations() &&
                    (chain.getArg(1) as? Matrix)?.isIdentity == true
                ) {
                    bounds.set(transform.toDisplayX(bounds.left), transform.toDisplayY(bounds.top),
                        transform.toDisplayX(bounds.right), transform.toDisplayY(bounds.bottom))
                }
                return result
            }
        })
    }

    private fun installSwipeHome(module: XposedModule, classLoader: ClassLoader, iconAnchor: (View) -> View?) {
        val factory = resolveHomeFactory(
            classLoader, LauncherAnimationPolicy.HomeIconFactory.SURFACE, "launcher_workspace_swipe_home_target",
        ) ?: return

        val targetBounds = factory.getDeclaredMethod("m").apply {
            if (returnType != RectF::class.java) return
            isAccessible = true
        }
        val targetView = factory.getDeclaredMethod("n").apply {
            if (returnType != View::class.java) return
            isAccessible = true
        }
        val dragLayerType = classLoader.loadClass("com.android.launcher3.views.BaseDragLayer")

        module.hook(targetBounds).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val bounds = chain.proceed() as? RectF ?: return null
                if (bounds.isEmpty || !LauncherTransformController.isActive()) return bounds

                return runCatching {
                    val source = targetView.invoke(chain.thisObject) as? View ?: return@runCatching null
                    val anchor = iconAnchor(source) ?: return@runCatching null
                    toDisplayBounds(anchor, bounds, dragLayerType, chain.thisObject)
                }.getOrNull() ?: bounds
            }
        })
        NeXtepLog.info("launcher_workspace_swipe_home_target", "HOME spring target hook installed: ${factory.name}")
    }

    private fun installFloatingIconSwipeHome(module: XposedModule, classLoader: ClassLoader, iconAnchor: (View) -> View?) {
        // The view-backed factory shares its bounds with FloatingIconView,
        // which refreshes the layout bounds in onGlobalLayout.
        val factory = resolveHomeFactory(
            classLoader, LauncherAnimationPolicy.HomeIconFactory.FLOATING_VIEW, "launcher_workspace_floating_home_target",
        ) ?: return
        val dragLayerType = classLoader.loadClass("com.android.launcher3.views.BaseDragLayer")
        val targetBounds = factory.getDeclaredMethod("m").apply {
            if (returnType != RectF::class.java) return
            isAccessible = true
        }
        val targetView = factory.getDeclaredMethod("O").apply {
            if (returnType != View::class.java) return
            isAccessible = true
        }
        val connectSpring = factory.declaredMethods.single {
            it.name == "G" && it.parameterCount == 1 && it.returnType == Void.TYPE
        }.apply { isAccessible = true }
        val spring = connectSpring.parameterTypes.single()
        val updateFloatingIcon = factory.getDeclaredMethod(
            "M", RectF::class.java, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val updateSpringTarget = spring.getDeclaredMethod("k").apply { isAccessible = true }
        val springBounds = spring.superclass?.getDeclaredField("e")?.apply {
            if (type != RectF::class.java) return
            isAccessible = true
        } ?: return
        check(updateFloatingIcon.returnType == Void.TYPE && updateSpringTarget.returnType == Void.TYPE) {
            "Unexpected floating HOME animation signature on ${factory.name}"
        }

        val factoryTargets = Collections.synchronizedMap(WeakHashMap<Any, FloatingIconTarget>())
        val springTargets = Collections.synchronizedMap(WeakHashMap<Any, FloatingIconTarget>())

        module.hook(connectSpring).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val factoryInstance = chain.thisObject ?: return chain.proceed()
                val springInstance = chain.getArg(0) ?: return chain.proceed()
                val target = factoryTargets[factoryInstance]
                // The native constructor retains the endpoint rectangle by reference.
                // Bind only springs that actually received our display-space rectangle.
                val endpoint = runCatching { springBounds.get(springInstance) }.getOrNull()
                if (target != null && endpoint === target.displayBounds) {
                    springTargets[springInstance] = target
                } else {
                    springTargets.remove(springInstance)
                }
                return chain.proceed()
            }
        })
        module.hook(updateSpringTarget).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val springInstance = chain.thisObject ?: return chain.proceed()
                val target = springTargets[springInstance] ?: return chain.proceed()
                val anchor = target.anchor.get() ?: return chain.proceed()
                // The layout callback updates the original rectangle before notifying the spring.
                runCatching { toDisplayBounds(anchor, target.launcherBounds, dragLayerType) }
                    .getOrNull()?.let { target.displayBounds.set(it) }
                return chain.proceed()
            }
        })
        module.hook(updateFloatingIcon).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val factoryInstance = chain.thisObject ?: return chain.proceed()
                val anchor = factoryTargets[factoryInstance]?.anchor?.get() ?: return chain.proceed()
                val frame = chain.getArg(0) as? RectF ?: return chain.proceed()
                // The surface spring runs in display space, while this floating View is
                // drawn inside the already transformed Launcher window.
                val localFrame = runCatching {
                    val transform = iconTransform(anchor, dragLayerType) ?: return@runCatching null
                    RectF(
                        transform.toLauncherX(frame.left), transform.toLauncherY(frame.top),
                        transform.toLauncherX(frame.right), transform.toLauncherY(frame.bottom),
                    )
                }.getOrNull() ?: return chain.proceed()
                val args = chain.args.toTypedArray()
                args[0] = localFrame
                return chain.proceed(args)
            }
        })
        module.hook(targetBounds).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val bounds = chain.proceed() as? RectF ?: return null
                val factoryInstance = chain.thisObject ?: return bounds
                val target = runCatching {
                    val view = targetView.invoke(factoryInstance) as? View ?: return@runCatching null
                    val anchor = iconAnchor(view) ?: return@runCatching null
                    val displayBounds = toDisplayBounds(anchor, bounds, dragLayerType, factoryInstance)
                        ?: return@runCatching null
                    val binding = factoryTargets[factoryInstance]?.takeIf {
                        it.anchor.get() === anchor && it.launcherBounds === bounds
                    } ?: FloatingIconTarget(anchor, bounds)
                    binding.displayBounds.set(displayBounds)
                    binding
                }.getOrNull()
                if (target == null) {
                    factoryTargets.remove(factoryInstance)
                    return bounds
                }
                factoryTargets[factoryInstance] = target
                return target.displayBounds
            }
        })
        NeXtepLog.info("launcher_workspace_floating_home_target", "Floating icon HOME target hooks installed: ${factory.name}")
    }

    private fun resolveHomeFactory(
        classLoader: ClassLoader,
        kind: LauncherAnimationPolicy.HomeIconFactory,
        feature: String,
    ): Class<*>? {
        val factoryType = classLoader.loadClass(
            "com.android.launcher3.anim.engine.factory.SwipeToHomeAnimRunner\$Params",
        ).getDeclaredMethod("getHomeAnimationFactory").returnType
        return kind.resolve(factoryType, classLoader::loadClass).also { factory ->
            if (factory == null) NeXtepLog.warn(feature, "No compatible HOME icon factory for ${factoryType.name}")
        }
    }

    private fun installAppClose(module: XposedModule, classLoader: ClassLoader, iconAnchor: (View) -> View?) {
        val helper = try {
            classLoader.loadClass("com.android.launcher3.anim.OplusLauncherAppTransitionHelper")
        } catch (_: ClassNotFoundException) {
            return
        }
        // Both predictive Back and the regular close animator use this helper.
        val close = helper.declaredMethods.singleOrNull {
            it.name == "startAppCloseWindowAnim" && it.parameterTypes.size == 6 &&
                it.parameterTypes[1] == RectF::class.java && it.parameterTypes[2] == View::class.java &&
                it.returnType.name == "com.android.quickstep.util.animation.a"
        }?.apply { isAccessible = true } ?: return
        val launcherType = classLoader.loadClass("com.android.launcher3.Launcher")
        val dragLayerType = classLoader.loadClass("com.android.launcher3.views.BaseDragLayer")
        val floatingIcon = classLoader.loadClass("com.android.launcher3.views.FloatingIconView")
        val getBounds = floatingIcon.getDeclaredMethod(
            "getLocationBoundsForView", launcherType, View::class.java,
            Boolean::class.javaPrimitiveType, RectF::class.java, Rect::class.java,
        ).apply { isAccessible = true }

        val booleanType = Boolean::class.javaPrimitiveType
        val floatingIconWrapper = helper.getDeclaredMethod(
            "getFloatingIconViewWrapper", booleanType, View::class.java, booleanType,
            RectF::class.java, booleanType, booleanType,
        ).apply { isAccessible = true }

        // Capture the rectangle owned by the close helper. Other bounds reads
        // still supply launcher-local coordinates for ordinary view layout.
        val activeTarget = ThreadLocal<IconTarget>()
        module.hook(getBounds).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val target = activeTarget.get() ?: return chain.proceed()
                val bounds = chain.getArg(3) as? RectF ?: return chain.proceed()
                if (target.bounds != null || chain.getArg(1) !== target.view) return chain.proceed()
                target.bounds = bounds
                val result = chain.proceed()
                updateIconTarget(target.anchor, bounds, dragLayerType)
                return result
            }
        })
        module.hook(floatingIconWrapper).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val target = activeTarget.get() ?: return chain.proceed()
                val bounds = target.bounds ?: return chain.proceed()
                if (chain.getArg(1) !== target.view || chain.getArg(3) !== bounds) return chain.proceed()
                val previous = RectF(bounds)
                val result = chain.proceed()
                // Icon creation can refill the same rectangle with local coordinates.
                // Convert only a rewritten rectangle before the helper starts the spring.
                if (bounds != previous) updateIconTarget(target.anchor, bounds, dragLayerType)
                return result
            }
        })
        fun hookTransition(method: Method, viewIndex: Int, previewsOnly: Boolean) {
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val source = chain.getArg(viewIndex) as? View ?: return chain.proceed()
                    val anchor = iconAnchor(source) ?: return chain.proceed()
                    if (!LauncherTransformController.isActive()) return chain.proceed()
                    if (previewsOnly && (anchor === source ||
                            !LauncherTransformController.canUseWorkspaceAnimations(anchor.rootView))
                    ) return chain.proceed()

                    val previous = activeTarget.get()
                    activeTarget.set(IconTarget(source, anchor))
                    return try {
                        chain.proceed()
                    } finally {
                        if (previous == null) activeTarget.remove() else activeTarget.set(previous)
                    }
                }
            })
        }
        hookTransition(close, 2, previewsOnly = false)
        helper.declaredMethods.singleOrNull {
            it.name == "startAppLaunchWindowAnim" && it.parameterTypes.size == 8 &&
                it.parameterTypes[0] == View::class.java && it.returnType == close.returnType
        }?.let { hookTransition(it, 0, previewsOnly = true) }
        NeXtepLog.info("launcher_workspace_app_close_target", "Native icon target hooks installed")
    }

    private fun updateIconTarget(source: View, bounds: RectF, dragLayerType: Class<*>) {
        runCatching { toDisplayBounds(source, bounds, dragLayerType) }
            .getOrNull()?.let { bounds.set(it) }
    }

    private fun toDisplayBounds(
        source: View, bounds: RectF, dragLayerType: Class<*>, swipeFactory: Any? = null,
    ): RectF? {
        if (bounds.isEmpty) return null
        if (swipeFactory != null) mappedHomeFactories.remove(swipeFactory)
        val stableViewport = LauncherTransformController.canUseWorkspaceAnimations(source.rootView)
        val transform = iconTransform(source, dragLayerType, stableViewport) ?: return null
        return RectF(
            transform.toDisplayX(bounds.left), transform.toDisplayY(bounds.top),
            transform.toDisplayX(bounds.right), transform.toDisplayY(bounds.bottom),
        ).takeUnless { it.isEmpty }?.also {
            // A rotating app's gesture starts in different axes from its HOME icon.
            if (swipeFactory != null && stableViewport) mappedHomeFactories[swipeFactory] = transform
        }
    }

    private fun iconTransform(
        source: View,
        dragLayerType: Class<*>,
        stableViewport: Boolean = LauncherTransformController.canUseWorkspaceAnimations(source.rootView),
    ): LauncherHomeIconTransform? {
        val decor = source.rootView
        if (!source.isAttachedToWindow) return null
        val portrait = if (stableViewport) null else {
            LauncherTransformController.portraitHomeReturnGeometry(decor) ?: return null
        }

        // ColorOS has already resolved the icon (including a folder preview slot)
        // in the launcher's outer drag layer. Keep that native rectangle intact.
        var dragLayer: View? = null
        var ancestor = source.parent
        while (ancestor is View && ancestor !== decor) {
            if (dragLayerType.isInstance(ancestor)) dragLayer = ancestor
            ancestor = ancestor.parent
        }
        var layer = dragLayer ?: return null
        var offsetX = 0f
        var offsetY = 0f
        while (layer !== decor) {
            val parent = layer.parent as? View ?: return null
            offsetX += layer.left - parent.scrollX
            offsetY += layer.top - parent.scrollY
            layer = parent
        }
        // The drag layer itself is scaled around a pivot during return. Sampling
        // its live matrix bakes that intermediate scale and pivot into the spring's
        // endpoint. Only the workspace transform on the decor survives the handoff.
        if (portrait != null) return LauncherHomeIconTransform.fromWorkspace(portrait, offsetX, offsetY)
        val toDisplay = Matrix()
        decor.transformMatrixToGlobal(toDisplay)
        toDisplay.preTranslate(offsetX, offsetY)
        val values = FloatArray(9)
        toDisplay.getValues(values)
        if (!toDisplay.isAffine || values[Matrix.MSKEW_X] != 0f || values[Matrix.MSKEW_Y] != 0f) return null
        return LauncherHomeIconTransform(
            values[Matrix.MSCALE_X], values[Matrix.MSCALE_Y],
            values[Matrix.MTRANS_X], values[Matrix.MTRANS_Y],
        ).takeIf { it.isValid }
    }
}
