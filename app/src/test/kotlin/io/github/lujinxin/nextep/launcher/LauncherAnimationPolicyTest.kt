package io.github.lujinxin.nextep.launcher

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Matrix
import android.view.SurfaceControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherAnimationPolicyTest {
    private open class Icon(val root: Any?)
    private class FolderPreview(val parentFolderIcon: Icon?) : Icon(null)

    @Test fun largeFolderPreviewUsesItsFoldersWorkspaceForWeChatPreStart() {
        val workspaceRoot = Any()
        val anchor = LauncherAnimationPolicy.iconAnchorResolver(Icon::class.java) {
            check(it == "com.android.launcher3.folder.big.BigFolderItemIcon")
            FolderPreview::class.java
        }
        fun skip(source: Icon) = LauncherAnimationPolicy.skipIconPreStart(
            workspace = anchor(source)?.root === workspaceRoot,
            widget = false,
            action = Intent.ACTION_MAIN,
            homePackage = "com.android.launcher",
            targetPackage = "com.tencent.mm",
            targetClass = "com.tencent.mm.ui.LauncherUI",
        )

        val folder = Icon(workspaceRoot)
        val preview = FolderPreview(folder)
        assertNull(preview.root)
        assertSame(folder, anchor(preview))
        assertTrue(skip(preview))
        assertTrue(skip(Icon(workspaceRoot)))
        assertFalse(skip(FolderPreview(Icon(Any()))))
        assertFalse(skip(FolderPreview(null)))
        assertFalse(skip(Icon(null)))
    }

    @Test fun missingFolderSupportLeavesAnOrdinaryIconAlone() {
        val anchor = LauncherAnimationPolicy.iconAnchorResolver(Icon::class.java) { throw ClassNotFoundException(it) }
        val source = Icon(Any())
        assertSame(source, anchor(source))
    }

    @Test fun onlyWorkspaceAppIconsSkipTheExtraFullscreenPreview() {
        fun skip(
            workspace: Boolean = true,
            widget: Boolean = false,
            action: String? = Intent.ACTION_MAIN,
            pkg: String = "com.heytap.market",
            activity: String = "com.heytap.market.activity.MainActivity",
        ) = LauncherAnimationPolicy.skipIconPreStart(workspace, widget, action, "com.android.launcher", pkg, activity)

        assertTrue(skip())
        assertFalse(skip(workspace = false))
        assertFalse(skip(widget = true))
        assertFalse(skip(action = Intent.ACTION_VIEW))
        assertFalse(skip(action = null))
        assertFalse(skip(pkg = "com.android.launcher", activity = "com.android.launcher.Launcher"))
        assertFalse(skip(pkg = "com.heytap.quicksearchbox",
            activity = "com.heytap.quicksearchbox.ui.activity.SearchHomeActivity"))
    }

    private open class HomeFactory
    private class SurfaceIconFactory : HomeFactory()
    private class FloatingIconFactory : HomeFactory()

    @Test fun launcher1754ResolvesBothHomeIconFactories() {
        val classes = mapOf("hi7" to SurfaceIconFactory::class.java, "ys5" to FloatingIconFactory::class.java)
        assertEquals(SurfaceIconFactory::class.java, resolveSurfaceFactory(classes))
        assertEquals(FloatingIconFactory::class.java, resolveFloatingFactory(classes))
    }

    @Test fun launcher1763SkipsReusedNamesAndSelectsTheNewHomeIconFactories() {
        val classes = mapOf(
            "hi7" to Any::class.java, "ij7" to SurfaceIconFactory::class.java,
            "ys5" to Any::class.java, "pu5" to FloatingIconFactory::class.java,
        )
        assertEquals(SurfaceIconFactory::class.java, resolveSurfaceFactory(classes))
        assertEquals(FloatingIconFactory::class.java, resolveFloatingFactory(classes))
    }

    @Test fun unsupportedLauncherDoesNotHookAnUnrelatedOrMissingFactory() {
        val classes = mapOf("hi7" to Any::class.java, "pu5" to HomeFactory::class.java)
        assertNull(resolveSurfaceFactory(classes))
        assertNull(resolveFloatingFactory(classes))
    }

    private fun resolveSurfaceFactory(classes: Map<String, Class<*>>): Class<*>? =
        LauncherAnimationPolicy.HomeIconFactory.SURFACE.resolve(HomeFactory::class.java) {
            classes[it] ?: throw ClassNotFoundException(it)
        }

    private fun resolveFloatingFactory(classes: Map<String, Class<*>>): Class<*>? =
        LauncherAnimationPolicy.HomeIconFactory.FLOATING_VIEW.resolve(HomeFactory::class.java) {
            classes[it] ?: throw ClassNotFoundException(it)
        }

    private class SurfaceProperties {
        val leash: SurfaceControl? = null

        @Suppress("UNUSED_PARAMETER")
        fun renamedMatrixWriter(matrix: Matrix): SurfaceProperties = this
    }

    private class RecentsTarget {
        val taskInfo: ActivityManager.RunningTaskInfo? = null
    }

    private class TransformParams

    @Suppress("UNUSED_PARAMETER")
    private class RenamedTaskSimulator {
        fun d(properties: SurfaceProperties, target: RecentsTarget, params: TransformParams) = Unit
        fun e(properties: SurfaceProperties, target: Any, params: TransformParams) = Unit
    }

    @Test fun recentsSurfaceBindingSurvivesRenamingAndSkipsOtherMethods() {
        val build = LauncherAnimationPolicy.findRecentsSurfaceBuild(
            RenamedTaskSimulator::class.java, TransformParams::class.java,
        )
        assertEquals("d", build?.name)
        assertEquals(
            "renamedMatrixWriter",
            LauncherAnimationPolicy.findSurfaceMatrixSetter(SurfaceProperties::class.java)?.name,
        )
        assertNull(LauncherAnimationPolicy.findRecentsSurfaceBuild(RenamedTaskSimulator::class.java, Any::class.java))
    }

    // Same public int metadata consumed from ColorOS RemoteAnimationTargetCompat.
    private class Target(
        @JvmField val mode: Int,
        @JvmField val activityType: Int,
        @JvmField val rotationChange: Int = 0,
    )

    @Test fun ordinaryAppReturnKeepsWorkspaceLightAnimation() {
        assertTrue(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(1, 1), Target(0, 2))))
        assertTrue(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(1, 1))))
    }

    @Test fun openingCameraDoesNotOverrideNativeAnimation() {
        assertFalse(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(0, 1), Target(1, 2))))
    }

    @Test fun cameraRotationAndRotatingReturnKeepNativeAnimation() {
        for (rotation in listOf(-3, -2, -1, 1, 2, 3)) {
            assertFalse(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(2, 1, rotation))))
            assertFalse(LauncherAnimationPolicy.canOverrideClose(
                arrayOf(Target(1, 1, rotation), Target(0, 2))))
            assertFalse(LauncherAnimationPolicy.canOverrideClose(
                arrayOf(Target(1, 1), Target(0, 2, rotation))))
        }
        assertFalse(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(2, 1))))
    }

    @Test fun mixedAndUnknownTargetsRetainTheOemDecision() {
        assertFalse(LauncherAnimationPolicy.canOverrideClose(null))
        assertFalse(LauncherAnimationPolicy.canOverrideClose(emptyArray<Target>()))
        assertFalse(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(1, 1), null)))
        assertFalse(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(1, 1), Any())))
        assertFalse(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(1, 1), Target(0, 1))))
        assertFalse(LauncherAnimationPolicy.canOverrideClose(arrayOf(Target(1, 1), Target(0, 3))))
    }

    @Test fun publicationAndDisplayMustHaveTheSameRotation() {
        assertFalse(LauncherAnimationPolicy.matchesViewport(0, 1, 1080, 2354, 1080, 2354))
        assertFalse(LauncherAnimationPolicy.matchesViewport(1, 3, 2354, 1080, 2354, 1080))
        assertFalse(LauncherAnimationPolicy.matchesViewport(0, 2, 1080, 2354, 1080, 2354))
    }

    @Test fun portraitHomeIsNotTransformedUsingTheCamerasLandscapeViewport() {
        assertFalse(LauncherAnimationPolicy.matchesViewport(1, 1, 2354, 1080, 1080, 2354))
        assertFalse(LauncherAnimationPolicy.matchesViewport(0, 0, 1080, 2354, 2354, 1080))
    }

    @Test fun matchingLayoutsWorkInAllFourRotations() {
        for (rotation in 0..3) {
            val width = if (rotation % 2 == 0) 1080 else 2354
            val height = if (rotation % 2 == 0) 2354 else 1080
            assertTrue(LauncherAnimationPolicy.matchesViewport(rotation, rotation, width, height, width, height))
        }
        assertFalse(LauncherAnimationPolicy.matchesViewport(0, 0, 1080, 2354, 0, 0))
    }
}
