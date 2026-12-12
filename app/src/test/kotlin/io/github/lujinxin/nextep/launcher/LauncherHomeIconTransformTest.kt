package io.github.lujinxin.nextep.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LauncherHomeIconTransformTest {
    @Test fun returnTargetUsesTheWorkspacePositionAndIconSize() {
        val transform = LauncherHomeIconTransform(0.75f, 0.75f, 0f, 600f)

        assertEquals(180f, transform.toDisplayX(240f), 0.001f)
        assertEquals(1200f, transform.toDisplayY(800f), 0.001f)
        assertEquals(54f, transform.toDisplayX(312f) - transform.toDisplayX(240f), 0.001f)
    }

    @Test fun aLayoutRefreshMapsTheNewFolderSlotFromLauncherCoordinates() {
        val transform = LauncherHomeIconTransform(0.75f, 0.75f, 270f, 600f)

        assertEquals(450f, transform.toDisplayX(240f), 0.001f)
        assertEquals(477f, transform.toDisplayX(276f), 0.001f)
        assertEquals(1230f, transform.toDisplayY(840f), 0.001f)
    }

    @Test fun floatingIconFrameIsDrawnInLauncherCoordinates() {
        val transform = LauncherHomeIconTransform(0.75f, 0.75f, 270f, 600f)

        assertEquals(240f, transform.toLauncherX(450f), 0.001f)
        assertEquals(800f, transform.toLauncherY(1200f), 0.001f)
    }

    @Test fun invalidScaleCannotDefineAnAnimationTarget() {
        assertFalse(LauncherHomeIconTransform(0f, 0.75f, 0f, 600f).isValid)
        assertFalse(LauncherHomeIconTransform(0.75f, Float.NaN, 0f, 600f).isValid)
    }
}
