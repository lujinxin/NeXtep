package io.github.lujinxin.nextep.launcher

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Matrix
import android.view.SurfaceControl
import io.github.lujinxin.nextep.workspace.WorkspaceGeometry
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Scope Launcher animation overrides to the workspace and the intended launch path. */
internal object LauncherAnimationPolicy {
    // ColorOS passes an unattached BigFolderItemIcon to both preStartActivity and
    // the HOME animation. Only the owning folder has the workspace window/root.
    fun <T : Any> iconAnchorResolver(viewType: Class<T>, load: (String) -> Class<*>): (T) -> T? {
        val owner = runCatching {
            load("com.android.launcher3.folder.big.BigFolderItemIcon")
                .getMethod("getParentFolderIcon").apply {
                    check(!Modifier.isStatic(modifiers) && viewType.isAssignableFrom(returnType))
                    isAccessible = true
                }
        }.getOrNull()
        return { source ->
            if (owner == null || !owner.declaringClass.isInstance(source)) source
            else runCatching { viewType.cast(owner.invoke(source)) }.getOrNull()
        }
    }

    // Desktop search needs the original caller and ActivityOptions to animate BACK
    // after a cold start. Keep the preview and the actual redirect decision in sync.
    fun isRedirectTarget(homePackage: String, targetPackage: String, targetClass: String): Boolean =
        targetPackage != homePackage && !(targetPackage == "com.heytap.quicksearchbox" &&
            targetClass == "com.heytap.quicksearchbox.ui.activity.SearchHomeActivity")

    fun skipIconPreStart(
        workspace: Boolean,
        widget: Boolean,
        action: String?,
        homePackage: String,
        targetPackage: String,
        targetClass: String,
    ): Boolean = workspace && !widget && action == Intent.ACTION_MAIN &&
        isRedirectTarget(homePackage, targetPackage, targetClass)

    enum class HomeIconFactory(vararg classNames: String) {
        // Launcher 17.5.4 and 17.6.3, respectively. An obfuscated name can
        // identify an unrelated class on a different Launcher build.
        SURFACE("hi7", "ij7"),
        FLOATING_VIEW("ys5", "pu5");

        private val candidates = classNames

        fun resolve(factoryType: Class<*>, loadClass: (String) -> Class<*>): Class<*>? =
            candidates.firstNotNullOfOrNull { name ->
                val candidate = try {
                    loadClass(name)
                } catch (_: ClassNotFoundException) {
                    return@firstNotNullOfOrNull null
                }
                candidate.takeIf { it != factoryType && factoryType.isAssignableFrom(it) }
            }
    }

    private data class TargetFields(val mode: Field, val activityType: Field, val rotationChange: Field)
    private val targetFields = ConcurrentHashMap<Class<*>, TargetFields>()

    fun findRecentsSurfaceBuild(simulator: Class<*>, paramsType: Class<*>): Method? =
        simulator.declaredMethods.singleOrNull { method ->
            val args = method.parameterTypes
            method.returnType == Void.TYPE && !Modifier.isStatic(method.modifiers) &&
                args.size == 3 && args[2] == paramsType &&
                args[0].declaredFields.count { it.type == SurfaceControl::class.java } == 1 &&
                args[1].declaredFields.count { it.type == ActivityManager.RunningTaskInfo::class.java } == 1 &&
                findSurfaceMatrixSetter(args[0]) != null
        }

    fun findSurfaceMatrixSetter(properties: Class<*>): Method? =
        properties.declaredMethods.singleOrNull { method ->
            !Modifier.isStatic(method.modifiers) && method.returnType == properties &&
                method.parameterTypes.contentEquals(arrayOf(Matrix::class.java))
        }

    fun matchesViewport(
        recordedRotation: Int,
        displayRotation: Int,
        recordedWidth: Int,
        recordedHeight: Int,
        rootWidth: Int,
        rootHeight: Int,
    ): Boolean = recordedRotation in 0..3 && recordedRotation == displayRotation &&
        recordedWidth > 0 && recordedHeight > 0 && rootWidth > 0 && rootHeight > 0 &&
        (recordedWidth > recordedHeight) == (rootWidth > rootHeight)

    // HOME can lay out its portrait grid before either display 0 or the published
    // workspace has rotated back. Only the grid and its icon endpoints use these axes.
    fun portraitHomeGeometry(
        recorded: WorkspaceGeometry?,
        displayRotation: Int,
        rootWidth: Int,
        rootHeight: Int,
    ): WorkspaceGeometry? {
        if (recorded == null || rootHeight <= rootWidth ||
            rootWidth != minOf(recorded.screenWidth, recorded.screenHeight) ||
            (displayRotation != 0 && displayRotation != 1 && displayRotation != 3)
        ) return null
        if (!recorded.isLandscape && recorded.displayRotation != 0) return null
        return recorded.rotatedTo(0).takeUnless { it.isLandscape }
    }

    fun canOverrideClose(targets: Any?): Boolean = runCatching {
        val apps = targets as? Array<*> ?: return@runCatching false
        if (apps.isEmpty()) return@runCatching false
        var hasClosingApp = false
        for (target in apps) {
            target ?: return@runCatching false
            // Read the OEM target's immutable metadata. Missing/changed fields retain
            // the native decision rather than opting an unknown transition into it.
            val fields = targetFields.getOrPut(target.javaClass) {
                fun intField(name: String) = target.javaClass.getField(name).apply {
                    check(type == Int::class.javaPrimitiveType)
                    isAccessible = true
                }
                TargetFields(intField("mode"), intField("activityType"), intField("rotationChange"))
            }
            if (fields.rotationChange.getInt(target) != 0) return@runCatching false
            when {
                fields.mode.getInt(target) == MODE_CLOSING &&
                    fields.activityType.getInt(target) == ACTIVITY_TYPE_STANDARD -> hasClosingApp = true
                fields.mode.getInt(target) == MODE_OPENING &&
                    fields.activityType.getInt(target) == ACTIVITY_TYPE_HOME -> Unit
                else -> return@runCatching false
            }
        }
        hasClosingApp
    }.getOrDefault(false)

    private const val MODE_OPENING = 0
    private const val MODE_CLOSING = 1
    private const val ACTIVITY_TYPE_STANDARD = 1
    private const val ACTIVITY_TYPE_HOME = 2
}
