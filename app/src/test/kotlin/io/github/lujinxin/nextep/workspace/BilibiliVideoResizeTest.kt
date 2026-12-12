package io.github.lujinxin.nextep.workspace

import io.github.lujinxin.nextep.workspace.BilibiliVideoResize.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BilibiliVideoResizeTest {
    private val video = Size(507, 285)
    private val panel = Size(1080, 592)

    @Test fun sizesTheVideoBeforeTheFinalDockTransform() {
        assertEquals(Size(1053, 592), BilibiliVideoResize.target(video, panel, fill = false))
        assertEquals(Size(1080, 607), BilibiliVideoResize.target(video, panel, fill = true))
    }

    @Test fun rotationAndFillStillUseTheOriginalAspectRatio() {
        assertEquals(Size(592, 333), BilibiliVideoResize.target(video, Size(592, 1080), fill = false))
        val cropped = BilibiliVideoResize.target(Size(285, 507), panel, fill = true)
        assertEquals(Size(1079, 1920), cropped)
    }

    @Test fun leaveTheOriginalWindowAloneWhenNoUpsizingIsNeeded() {
        assertNull(BilibiliVideoResize.target(Size(1920, 1080), panel, fill = true))
        assertNull(BilibiliVideoResize.target(Size(1053, 592), panel, fill = false))
        assertNull(BilibiliVideoResize.target(video, Size(0, 592), fill = false))
        assertNull(BilibiliVideoResize.target(Size(507, 0), panel, fill = true))
    }

    @Test fun rejectAnEnlargedFrameWhoseTextureStayedSmallOrStretched() {
        val target = Size(1053, 592)
        assertTrue(target.matches(1053, 592))
        assertTrue(target.matches(1054, 593))
        assertFalse(target.matches(507, 285))
        assertFalse(target.matches(1053, 285))
    }
}
