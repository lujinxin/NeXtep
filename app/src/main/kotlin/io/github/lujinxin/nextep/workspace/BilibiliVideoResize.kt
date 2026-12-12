package io.github.lujinxin.nextep.workspace

import kotlin.math.abs
import kotlin.math.roundToInt

/** A single docked Bilibili overlay. The window token belongs to the receiving process. */
internal object BilibiliVideoResize {
    const val PACKAGE = "tv.danmaku.bili"
    const val CONNECT = "io.github.lujinxin.nextep.action.BILIBILI_VIDEO_RESIZE"
    const val WINDOW = "window"
    const val CHANNEL = "channel"
    const val READY = 1
    const val FIT = 2
    const val FILL = 3
    const val RELEASE = 4

    // Cap the long edge even when a portrait video is cropped to a wide panel.
    private const val MAX_EDGE = 1920

    data class Size(val width: Int, val height: Int) {
        fun matches(actualWidth: Int, actualHeight: Int): Boolean =
            abs(actualWidth - width) <= maxOf(3, width / 40) &&
                abs(actualHeight - height) <= maxOf(3, height / 40)
    }

    /** Always start from the original texture, not the last enlarged window or its next-up sheet. */
    fun target(video: Size, panel: Size, fill: Boolean): Size? {
        if (video.width <= 1 || video.height <= 1 || panel.width <= 1 || panel.height <= 1) return null
        val placement = ControlAreaVideoGeometry.place(video.width, video.height, panel.width, panel.height, fill)
        val scale = minOf(placement.scale, MAX_EDGE.toFloat() / maxOf(video.width, video.height))
        if (scale < 1.05f) return null
        return Size((video.width * scale).roundToInt(), (video.height * scale).roundToInt())
    }
}
