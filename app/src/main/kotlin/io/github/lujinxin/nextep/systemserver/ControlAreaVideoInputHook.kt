package io.github.lujinxin.nextep.systemserver

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.util.Size
import android.view.SurfaceControl
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Configure only borrowed video windows; SurfaceFlinger maps their native input with the dock. */
internal object ControlAreaVideoInputHook {
    private const val LOG_FEATURE = "control_area_video_input"
    private const val PIP_INPUT_CONSUMER = "pip_input_consumer"

    private data class InputAccess(
        val newHandle: Constructor<*>,
        val copyApplicationHandle: Constructor<*>,
        val inputApplicationHandle: Field,
        val displayId: Field,
        val scalarFields: List<Field>,
        val frame: Field?,
        val transform: Field,
        val contentSize: Field?,
        val touchableRegionSurfaceControl: Field,
        val wrapperHandle: Field,
        val inputConfig: Field,
        val replaceTouchableRegionWithCrop: Field,
        val touchableRegion: Field,
        val touchOcclusionMode: Field,
        val setTouchableRegionCrop: Method,
        val setInputWindowInfo: Method,
        val consumerName: Field,
        val consumerHandle: Field,
        val consumerSurface: Field,
        val notTouchable: Int,
        val allowOcclusion: Int,
        val isSameSurface: Method?,
    )

    private data class TrackedInput(val original: Any, val pipConsumer: Boolean)
    private data class LayerOrder(val anchor: SurfaceControl?, val layer: Int)
    private data class PipConsumerOrder(val surface: SurfaceControl, val order: LayerOrder)
    private var nativePipConsumerOrder: PipConsumerOrder? = null
    private var pipConsumerWasRaised = false
    @Volatile private var floatingPipOrder: LayerOrder? = null
    private val setRelativeLayer by lazy {
        findMethod(SurfaceControl.Transaction::class.java, "setRelativeLayer", SurfaceControl::class.java,
            SurfaceControl::class.java, Int::class.javaPrimitiveType!!)
    }

    // A pending display transaction can outlive restoration and still contain a suppressed
    // copy. Retain the live native original until its surface dies, so every eventual apply
    // can replace stale metadata with the state required at submission time.
    private val savedInputs = IdentityHashMap<SurfaceControl, TrackedInput>()
    private val savedInputLock = Any()
    private val composingApply = ThreadLocal.withInitial { false }
    private val fields = ConcurrentHashMap<String, Field>()
    private val methods = ConcurrentHashMap<String, Method>()
    private val reportedFailure = AtomicBoolean(false)
    @Volatile private var ready = false
    @Volatile private var access: InputAccess? = null
    private var installAttempted = false

    @Synchronized
    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        if (installAttempted) return ready
        installAttempted = true
        return runCatching {
            val monitorClass = loader.loadClass("com.android.server.wm.InputMonitor")
            val wrapperClass = loader.loadClass("com.android.server.wm.InputWindowHandleWrapper")
            val consumerClass = loader.loadClass("com.android.server.wm.InputConsumerImpl")
            val containerClass = loader.loadClass("com.android.server.wm.WindowContainer")
            val handleClass = loader.loadClass("android.view.InputWindowHandle")
            val applicationHandleClass = loader.loadClass("android.view.InputApplicationHandle")
            val inputConfigClass = loader.loadClass("android.os.InputConfig")
            val occlusionClass = loader.loadClass("android.gui.TouchOcclusionMode")
            val transactionClass = SurfaceControl.Transaction::class.java
            val surfaceClass = SurfaceControl::class.java
            val olderPlatform = Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA
            val frame = if (olderPlatform) findField(handleClass, "frame")
                else requireField(handleClass, "frame")
            val scalarFields = listOf("token", "windowToken", "name", "layoutParamsFlags",
                "layoutParamsType", "dispatchingTimeoutMillis", "surfaceInset", "scaleFactor",
                "inputConfig", "touchOcclusionMode", "ownerPid", "ownerUid", "packageName",
                "displayId", "replaceTouchableRegionWithCrop", "focusTransferTarget")
                .map { requireField(handleClass, it) }.toMutableList()
            // Android 14 copies four frame coordinates and an IWindow reference.
            // The newer framework copies a Rect and also carries content size and alpha metadata.
            if (olderPlatform) {
                if (frame == null) {
                    scalarFields += listOf("frameLeft", "frameTop", "frameRight", "frameBottom")
                        .map { requireField(handleClass, it) }
                }
                scalarFields += listOf("window", "alpha", "canOccludePresentation")
                    .mapNotNull { findField(handleClass, it) }
            } else {
                scalarFields += listOf("alpha", "canOccludePresentation")
                    .map { requireField(handleClass, it) }
            }
            val resolved = InputAccess(
                newHandle = handleClass.getDeclaredConstructor(applicationHandleClass,
                    Int::class.javaPrimitiveType!!).apply { isAccessible = true },
                copyApplicationHandle = applicationHandleClass.getDeclaredConstructor(applicationHandleClass)
                    .apply { isAccessible = true },
                inputApplicationHandle = requireField(handleClass, "inputApplicationHandle"),
                displayId = requireField(handleClass, "displayId"),
                // Match the scalar/reference fields copied by the framework on this platform.
                // Binder tokens and Strings intentionally retain their identity; ptr never does.
                scalarFields = scalarFields,
                frame = frame,
                transform = requireField(handleClass, "transform"),
                contentSize = if (olderPlatform) findField(handleClass, "contentSize")
                    else requireField(handleClass, "contentSize"),
                touchableRegionSurfaceControl = requireField(handleClass, "touchableRegionSurfaceControl"),
                wrapperHandle = requireField(wrapperClass, "mHandle"),
                inputConfig = requireField(handleClass, "inputConfig"),
                replaceTouchableRegionWithCrop = requireField(handleClass, "replaceTouchableRegionWithCrop"),
                touchableRegion = requireField(handleClass, "touchableRegion"),
                touchOcclusionMode = requireField(handleClass, "touchOcclusionMode"),
                setTouchableRegionCrop = requireMethod(handleClass, "setTouchableRegionCrop", surfaceClass),
                setInputWindowInfo = requireMethod(transactionClass, "setInputWindowInfo", surfaceClass, handleClass),
                consumerName = requireField(consumerClass, "mName"),
                consumerHandle = requireField(consumerClass, "mWindowHandle"),
                consumerSurface = findField(consumerClass, "mInputSurface")
                    ?: requireField(consumerClass, "mSurfaceControl"),
                notTouchable = requireField(inputConfigClass, "NOT_TOUCHABLE").getInt(null),
                allowOcclusion = requireField(occlusionClass, "ALLOW").getInt(null),
                isSameSurface = findMethod(surfaceClass, "isSameSurface", surfaceClass),
            )
            val windowInfoMethod = requireMethod(monitorClass, "setInputWindowInfoIfNeeded",
                transactionClass, surfaceClass, wrapperClass)
            check(Modifier.isStatic(windowInfoMethod.modifiers))
            // Both overloads can submit input metadata independently. ROMs may use either.
            val consumerShows = listOfNotNull(
                findMethod(consumerClass, "show", transactionClass, Int::class.javaPrimitiveType!!),
                findMethod(consumerClass, "show", transactionClass, containerClass),
            )
            check(consumerShows.isNotEmpty()) { "No compatible PiP input consumer show method" }
            val transactionApplies = transactionClass.declaredMethods.filter {
                it.name == "apply" && !Modifier.isNative(it.modifiers) && !Modifier.isStatic(it.modifiers)
            }
            check(transactionApplies.isNotEmpty()) { "No compatible SurfaceControl.Transaction.apply overload" }

            module.hook(windowInfoMethod).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    // Preserve the original result and original exception behavior, even when off.
                    val result = chain.proceed()
                    if (access == null) return result
                    var transaction: SurfaceControl.Transaction? = null
                    runCatching {
                        val currentAccess = access ?: return@runCatching
                        val currentTransaction = chain.getArg(0) as? SurfaceControl.Transaction
                            ?: return@runCatching
                        transaction = currentTransaction
                        val surface = chain.getArg(1) as? SurfaceControl ?: return@runCatching
                        val wrapper = chain.getArg(2) ?: return@runCatching
                        val handle = currentAccess.wrapperHandle.get(wrapper) ?: return@runCatching
                        if (ready && ControlAreaVideoController.ownsInputHandle(handle)) {
                            suppress(currentTransaction, surface, handle, currentAccess)
                        } else {
                            restoreIfTracked(currentTransaction, surface, handle, currentAccess)
                        }
                    }.onFailure { failOpen(transaction, it) }
                    return result
                }
            })
            val consumerHook = object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    if (access == null) return result
                    var transaction: SurfaceControl.Transaction? = null
                    runCatching {
                        val currentAccess = access ?: return@runCatching
                        val consumer = chain.thisObject ?: return@runCatching
                        if (currentAccess.consumerName.get(consumer) != PIP_INPUT_CONSUMER) {
                            return@runCatching
                        }
                        val currentTransaction = chain.getArg(0) as? SurfaceControl.Transaction
                            ?: return@runCatching
                        transaction = currentTransaction
                        val surface = currentAccess.consumerSurface.get(consumer) as? SurfaceControl
                            ?: return@runCatching
                        val handle = currentAccess.consumerHandle.get(consumer) ?: return@runCatching
                        runCatching { rememberNativePipOrder(surface, chain.getArg(1), currentAccess) }
                        if (ready && ControlAreaVideoController.isPipEmbedded()) {
                            suppress(currentTransaction, surface, handle, currentAccess, pipConsumer = true)
                        } else {
                            restoreIfTracked(currentTransaction, surface, handle, currentAccess, pipConsumer = true)
                        }
                    }.onFailure { failOpen(transaction, it) }
                    return result
                }
            }
            for (consumerShow in consumerShows) module.hook(consumerShow).intercept(consumerHook)
            val applyHook = object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val transaction = chain.thisObject as? SurfaceControl.Transaction ?: return chain.proceed()
                    if (composingApply.get() == true || access == null) return chain.proceed()
                    var compositionFailure: Throwable? = null
                    composingApply.set(true)
                    try {
                        // Serialize sampling and submission with restoration. An older pending
                        // transaction must not submit an already sampled suppression after a
                        // newer restore has committed. Controller ownership reads are volatile;
                        // never acquire the WM global lock while holding savedInputLock.
                        return synchronized(savedInputLock) {
                            val currentAccess = access
                            if (currentAccess != null) {
                                runCatching { appendCurrentInputsLocked(transaction, currentAccess) }
                                    .onFailure {
                                        ready = false
                                        compositionFailure = it
                                        // Discard any partial suppression in this transaction.
                                        // Recovery that takes the WM lock runs after submission.
                                        runCatching { appendCurrentInputsLocked(transaction, currentAccess) }
                                    }
                            }
                            // Preserve native return values and exception behavior. Nested Java
                            // overloads pass through the ThreadLocal without recomposing.
                            chain.proceed()
                        }
                    } finally {
                        try {
                            compositionFailure?.let { error ->
                                // Acquiring the WM lock here is safe: savedInputLock is released,
                                // including when native apply itself threw an exception. Keep
                                // the guard set while recovery applies its own transaction.
                                runCatching { failOpen(null, error) }
                            }
                        } finally {
                            composingApply.set(false)
                        }
                    }
                }
            }
            for (apply in transactionApplies) module.hook(apply).intercept(applyHook)
            // Partly installed hooks remain inert. Every available show overload must be hooked
            // before publishing ready; the shared accessors are published first.
            access = resolved
            ready = true
            runCatching {
                NeXtepLog.info(LOG_FEATURE, "Installed borrowed-window input routing and PiP input suppression")
            }
            true
        }.getOrElse {
            ready = false
            reportFailure("Video input hooks unavailable; keeping native input", it)
            false
        }
    }

    fun isReady(): Boolean = ready

    fun setFloatingPipInputAnchor(
        anchor: SurfaceControl?,
        layer: Int = 0,
        display: Any? = null,
        transaction: SurfaceControl.Transaction? = null,
    ) {
        val order = anchor?.takeIf { it.isValid }?.let { LayerOrder(it, layer) }
        synchronized(savedInputLock) {
            if (floatingPipOrder == null && order == null) return
            floatingPipOrder = order
            if (order != null && display != null) runCatching {
                // InputMonitor can call the native show method without passing through the hook.
                val currentAccess = access ?: return@runCatching
                val monitor = callOptional(display, "getInputMonitor")
                    ?: fieldValue(display, "mInputMonitor") ?: return@runCatching
                val consumer = findPipInputConsumer(monitor, currentAccess) ?: return@runCatching
                val surface = currentAccess.consumerSurface.get(consumer) as? SurfaceControl ?: return@runCatching
                if (nativePipConsumerOrder?.surface?.let { sameSurface(it, surface, currentAccess) } != true) {
                    nativePipConsumerOrder = PipConsumerOrder(surface, LayerOrder(null, Int.MAX_VALUE - 1))
                    pipConsumerWasRaised = false
                }
            }
            if (transaction != null) runCatching { appendPipConsumerOrderLocked(transaction) }
        }
    }

    fun canInteract(handles: List<Any>): Boolean {
        val currentAccess = access ?: return false
        val token = currentAccess.scalarFields.first { it.name == "token" }
        return ready && handles.any { handle ->
            token.get(handle) != null &&
                (currentAccess.inputConfig.getInt(handle) and currentAccess.notTouchable) == 0
        }
    }

    /** Called before reparenting, using the same transaction as the visual change. */
    fun suppressCurrent(
        transaction: SurfaceControl.Transaction,
        windows: List<Any>,
        display: Any,
    ): Boolean {
        if (!ready) return false
        val currentAccess = access ?: return false
        val success = runCatching {
            var visibleWindowCount = 0
            for (window in windows) {
                val visible = callOptional(window, "isVisible") as? Boolean
                    ?: callOptional(window, "isVisibleRequested") as? Boolean ?: true
                if (!visible) continue
                val wrapper = fieldValue(window, "mInputWindowHandle") ?: return@runCatching false
                val handle = currentAccess.wrapperHandle.get(wrapper) ?: return@runCatching false
                if (!ControlAreaVideoController.ownsInputHandle(handle)) return@runCatching false
                val animator = fieldValue(window, "mWinAnimator") ?: return@runCatching false
                val surface = windowInputSurface(animator) ?: return@runCatching false
                if (!surface.isValid) return@runCatching false
                suppress(transaction, surface, handle, currentAccess)
                visibleWindowCount++
            }
            // Do not move an apparently visible player without configuring its input atomically.
            if (visibleWindowCount == 0) return@runCatching false
            if (ControlAreaVideoController.isPipEmbedded()) {
                val monitor = callOptional(display, "getInputMonitor")
                    ?: fieldValue(display, "mInputMonitor") ?: return@runCatching false
                val consumer = findPipInputConsumer(monitor, currentAccess)
                // A consumer created later is covered by its show() hook before submission.
                if (consumer != null) {
                    val surface = currentAccess.consumerSurface.get(consumer) as? SurfaceControl
                        ?: return@runCatching false
                    val handle = currentAccess.consumerHandle.get(consumer) ?: return@runCatching false
                    if (!surface.isValid) return@runCatching false
                    suppress(transaction, surface, handle, currentAccess, pipConsumer = true)
                }
            }
            true
        }.getOrElse {
            reportFailure("Current player input unavailable; leaving the player undocked", it)
            false
        }
        if (!success) restoreAll(transaction)
        return success
    }

    private fun findPipInputConsumer(monitor: Any, currentAccess: InputAccess): Any? {
        val getter = findMethod(monitor.javaClass, "getInputConsumer", String::class.java)
        if (getter != null) return getter.invoke(monitor, PIP_INPUT_CONSUMER)
        return when (val consumers = fieldValue(monitor, "mInputConsumers")) {
            is List<*> -> consumers.lastOrNull { it != null && currentAccess.consumerName.get(it) == PIP_INPUT_CONSUMER }
            is Map<*, *> -> consumers[PIP_INPUT_CONSUMER]
            else -> error("PiP input consumer lookup unavailable")
        }
    }

    /** The controller must clear its ownership gate and request a fresh input update as well. */
    fun restoreAll(transaction: SurfaceControl.Transaction) {
        val currentAccess = access ?: return
        synchronized(savedInputLock) {
            pruneInvalidInputsLocked()
            // Keep tracking valid surfaces after queuing clean metadata: an older display
            // transaction may still apply later and must also be rewritten by the guard.
            for ((surface, tracked) in savedInputs) {
                runCatching {
                    currentAccess.setInputWindowInfo.invoke(transaction, surface, tracked.original)
                }.onFailure { reportFailure("Original video input metadata could not be restored", it) }
            }
        }
    }

    private fun suppress(
        transaction: SurfaceControl.Transaction,
        surface: SurfaceControl,
        original: Any,
        currentAccess: InputAccess,
        pipConsumer: Boolean = false,
    ) {
        check(surface.isValid)
        synchronized(savedInputLock) {
            trackInputLocked(surface, original, pipConsumer, currentAccess)
            currentAccess.setInputWindowInfo.invoke(transaction, surface,
                borrowedHandle(original, currentAccess, pipConsumer))
        }
    }

    private fun borrowedHandle(original: Any, currentAccess: InputAccess, pipConsumer: Boolean): Any {
        val crop = if (pipConsumer) null else ControlAreaVideoController.inputCrop(original)
        if (crop?.isValid != true) return suppressedHandle(original, currentAccess)
        return copyHandle(original, currentAccess).also { copy ->
            // Preserve the native token, flags and local touch region. SurfaceFlinger
            // derives the inverse input transform from the reparented surface tree,
            // including fit/fill, SurfaceView scaling and the upright video canvas.
            // Replace the old native parent crop with the owned video dock so this
            // window cannot receive touches outside the displayed player.
            currentAccess.replaceTouchableRegionWithCrop.setBoolean(copy, false)
            currentAccess.setTouchableRegionCrop.invoke(copy, crop)
        }
    }

    private fun suppressedHandle(original: Any, currentAccess: InputAccess): Any {
        val copy = copyHandle(original, currentAccess)
        currentAccess.inputConfig.setInt(copy,
            currentAccess.inputConfig.getInt(copy) or currentAccess.notTouchable)
        // PiP normally replaces even an empty region with the Task's surface bounds.
        currentAccess.replaceTouchableRegionWithCrop.setBoolean(copy, false)
        currentAccess.setTouchableRegionCrop.invoke(copy, *arrayOf<Any?>(null))
        (currentAccess.touchableRegion.get(copy) as Region).setEmpty()
        // A visible, non-touchable external overlay can otherwise block SystemUI touches.
        // This applies only to the copy of an explicitly embedded window, never WM's model.
        currentAccess.touchOcclusionMode.setInt(copy, currentAccess.allowOcclusion)
        // InputWindowHandle has no Java dispose API. The temporary copy is left to its finalizer.
        return copy
    }

    private fun trackInputLocked(
        surface: SurfaceControl,
        original: Any,
        pipConsumer: Boolean,
        currentAccess: InputAccess,
    ) {
        val iterator = savedInputs.entries.iterator()
        while (iterator.hasNext()) {
            val saved = iterator.next()
            if (!saved.key.isValid || sameSurface(saved.key, surface, currentAccess)) iterator.remove()
        }
        // Keep a native model reference, never one of our suppressed copies. Both native
        // wrapper replacement and normal WM updates refresh this reference via the hooks.
        savedInputs[surface] = TrackedInput(original, pipConsumer)
    }

    private fun pruneInvalidInputsLocked() {
        val iterator = savedInputs.entries.iterator()
        while (iterator.hasNext()) if (!iterator.next().key.isValid) iterator.remove()
    }

    private fun appendCurrentInputsLocked(transaction: SurfaceControl.Transaction, currentAccess: InputAccess) {
        pruneInvalidInputsLocked()
        for ((surface, tracked) in savedInputs) {
            val suppress = ready && if (tracked.pipConsumer) ControlAreaVideoController.isPipEmbedded()
                else ControlAreaVideoController.ownsInputHandle(tracked.original)
            val handle = if (suppress) borrowedHandle(tracked.original, currentAccess, tracked.pipConsumer)
                else tracked.original
            currentAccess.setInputWindowInfo.invoke(transaction, surface, handle)
        }
        runCatching { appendPipConsumerOrderLocked(transaction) }
    }

    private fun rememberNativePipOrder(surface: SurfaceControl, target: Any?, currentAccess: InputAccess) {
        val order = when (target) {
            is Int -> LayerOrder(null, target)
            null -> return
            else -> {
                val anchor = callOptional(target, "getSurfaceControl") as? SurfaceControl ?: return
                val children = callOptional(target, "getChildCount") as? Int ?: return
                LayerOrder(anchor, 1 + children)
            }
        }
        synchronized(savedInputLock) {
            if (nativePipConsumerOrder?.surface?.let { sameSurface(it, surface, currentAccess) } != true) {
                pipConsumerWasRaised = false
            }
            nativePipConsumerOrder = PipConsumerOrder(surface, order)
        }
    }

    private fun appendPipConsumerOrderLocked(transaction: SurfaceControl.Transaction) {
        val native = nativePipConsumerOrder ?: return
        if (!native.surface.isValid) {
            nativePipConsumerOrder = null
            pipConsumerWasRaised = false
            return
        }
        val floating = floatingPipOrder?.takeIf { ready && it.anchor?.isValid == true }
        if (floating == null && !pipConsumerWasRaised) return
        // The workspace lifts the Task above normal system-window layers.
        // Match InputConsumerImpl's relative ordering so Shell still gets PiP touch first.
        val desired = floating ?: native.order
        val anchor = desired.anchor
        if (anchor == null) {
            transaction.setLayer(native.surface, desired.layer)
        } else if (anchor.isValid) {
            val apply = setRelativeLayer ?: return
            apply.invoke(transaction, native.surface, anchor, desired.layer)
        } else return
        if (floating != null) pipConsumerWasRaised = true
    }

    private fun copyHandle(original: Any, currentAccess: InputAccess): Any {
        // AOSP InputWindowHandle(other) unconditionally copies its application handle. Ordinary
        // overlays have no ActivityRecord and therefore a null application handle, so construct
        // a new native-uninitialized handle instead of invoking that null-unsafe constructor.
        val copy = currentAccess.newHandle.newInstance(null, currentAccess.displayId.getInt(original))
        val application = currentAccess.inputApplicationHandle.get(original)
        currentAccess.inputApplicationHandle.set(copy,
            application?.let { currentAccess.copyApplicationHandle.newInstance(it) })
        for (field in currentAccess.scalarFields) field.set(copy, field.get(original))
        // Keep the constructor-created final Rect/Region objects; never alias WM's mutable data.
        currentAccess.frame?.let { frame ->
            (frame.get(copy) as Rect).set(frame.get(original) as Rect)
        }
        (currentAccess.touchableRegion.get(copy) as Region)
            .set(currentAccess.touchableRegion.get(original) as Region)
        currentAccess.transform.set(copy,
            (currentAccess.transform.get(original) as? Matrix)?.let(::Matrix))
        currentAccess.contentSize?.let { field ->
            val size = field.get(original) as Size
            field.set(copy, Size(size.width, size.height))
        }
        val crop = currentAccess.touchableRegionSurfaceControl.get(original) as? WeakReference<*>
        currentAccess.touchableRegionSurfaceControl.set(copy, WeakReference(crop?.get()))
        return copy
    }

    private fun restoreIfTracked(
        transaction: SurfaceControl.Transaction,
        surface: SurfaceControl,
        original: Any,
        currentAccess: InputAccess,
        pipConsumer: Boolean = false,
    ) {
        synchronized(savedInputLock) {
            pruneInvalidInputsLocked()
            if (surface.isValid && savedInputs.keys.any { sameSurface(it, surface, currentAccess) }) {
                trackInputLocked(surface, original, pipConsumer, currentAccess)
                // The original method may skip output because its wrapper was not dirty.
                // Always emit the current native model for a previously borrowed surface.
                currentAccess.setInputWindowInfo.invoke(transaction, surface, original)
            }
        }
    }

    private fun windowInputSurface(animator: Any): SurfaceControl? {
        (fieldValue(animator, "mSurfaceControl") as? SurfaceControl)?.let { return it }
        val controller = fieldValue(animator, "mSurfaceController")
        if (controller != null) {
            (fieldValue(controller, "mSurfaceControl") as? SurfaceControl)?.let { return it }
            surfaceFromGetter(controller)?.let { return it }
        }
        return surfaceFromGetter(animator)
    }

    private fun surfaceFromGetter(target: Any): SurfaceControl? {
        val getter = findMethod(target.javaClass, "getSurfaceControl")
        if (getter != null) return getter.invoke(target) as? SurfaceControl
        val copyGetter = findMethod(target.javaClass, "getSurfaceControl", SurfaceControl::class.java)
            ?: return null
        val output = SurfaceControl::class.java.getDeclaredConstructor()
            .apply { isAccessible = true }.newInstance()
        try {
            copyGetter.invoke(target, output)
        } catch (error: Throwable) {
            output.release()
            throw error
        }
        // The returned Java wrapper is cached until restoration, then collected normally.
        return output
    }

    private fun sameSurface(first: SurfaceControl, second: SurfaceControl, currentAccess: InputAccess): Boolean =
        first === second || (first.isValid && second.isValid && runCatching {
            currentAccess.isSameSurface?.invoke(first, second) == true
        }.getOrDefault(false))

    private fun failOpen(transaction: SurfaceControl.Transaction?, error: Throwable) {
        ready = false
        runCatching {
            // Clear controller ownership and restore the visual source in the same transaction.
            // A null transaction is handled by the controller with a fresh transaction.
            ControlAreaVideoController.onInputFailure(transaction)
        }.onFailure { restoreError ->
            // Recovery must not throw through either system_server hook. Keep the original
            // input-metadata fallback even if native-parent restoration itself is unavailable.
            runCatching {
                if (transaction != null) {
                    restoreAll(transaction)
                } else {
                    SurfaceControl.Transaction().use { fallback ->
                        restoreAll(fallback)
                        fallback.apply()
                    }
                }
            }
            reportFailure("Video source recovery unavailable after input suppression failure", restoreError)
        }
        reportFailure("Video input suppression disabled; keeping native input", error)
    }

    private fun reportFailure(message: String, error: Throwable) {
        if (reportedFailure.compareAndSet(false, true)) {
            runCatching { NeXtepLog.warn(LOG_FEATURE, message, error) }
        }
    }

    private fun fieldValue(target: Any, name: String): Any? = findField(target.javaClass, name)?.get(target)

    private fun requireField(type: Class<*>, name: String): Field =
        findField(type, name) ?: throw NoSuchFieldException("${type.name}#$name")

    private fun findField(type: Class<*>, name: String): Field? {
        val key = "${type.name}#$name"
        fields[key]?.let { return it }
        return generateSequence(type as Class<*>?) { it.superclass }
            .mapNotNull { runCatching { it.getDeclaredField(name) }.getOrNull() }
            .firstOrNull()?.apply { isAccessible = true; fields[key] = this }
    }

    private fun callOptional(target: Any, name: String): Any? =
        findMethod(target.javaClass, name)?.invoke(target)

    private fun requireMethod(type: Class<*>, name: String, vararg parameters: Class<*>): Method =
        findMethod(type, name, *parameters)
            ?: throw NoSuchMethodException("${type.name}#$name/${parameters.size}")

    private fun findMethod(type: Class<*>, name: String, vararg parameters: Class<*>): Method? {
        val key = "${type.name}#$name/${parameters.joinToString { it.name }}"
        methods[key]?.let { return it }
        return generateSequence(type as Class<*>?) { it.superclass }
            .mapNotNull { runCatching { it.getDeclaredMethod(name, *parameters) }.getOrNull() }
            .firstOrNull()?.apply { isAccessible = true; methods[key] = this }
    }
}
