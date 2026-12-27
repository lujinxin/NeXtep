package io.github.lujinxin.nextep.systemui

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import com.qyin.liquidglass.GlassLens
import com.qyin.liquidglass.GlassMotion
import com.qyin.liquidglass.GlassStyle

/** One lens with a fixed center and diameter at the search button in either state. */
internal class WorkspaceSearchGlass(private val density: Float) {
    private val lens = GlassLens()
    private val motion = GlassMotion(GlassMotion.BUTTON)
    private val style = workspaceStandardGlass(0.48f).apply { quality = GlassStyle.Quality.HIGH }
    private val contour = Path()
    private val placement = Matrix()
    private val cap = RectF()

    init {
        lens.clip(contour)
    }

    fun draw(
        canvas: Canvas,
        start: Float,
        centerY: Float,
        diameter: Float,
        width: Float,
        mirrored: Boolean,
        pressed: Boolean,
        atlas: GlassLens.Atlas?,
    ): Boolean {
        if (diameter < 1f || width < diameter) return false
        if (pressed != motion.held()) {
            if (pressed) motion.begin(style.reduced()) else motion.end(false, false, style)
        }
        val now = System.nanoTime()
        val moving = motion.frame(now, style)
        val direction = if (mirrored) -1f else 1f
        val centerX = start + direction * width / 2f
        lens.frameTime(now)
        if (!lens.drawSampled(canvas, centerX, centerY, width, diameter, 1f, 1f,
                motion.pressure, 0f, 0f, 0f, GlassLens.BUTTON, style, density, atlas, direction)) {
            updateFallbackContour(start, centerY, diameter / 2f, width, direction)
            lens.draw(canvas, centerX, centerY, width, diameter, 1f, 1f,
                motion.pressure, 0f, 0f, 0f, GlassLens.BUTTON, style, density, null)
        }
        return moving
    }

    private fun updateFallbackContour(start: Float, centerY: Float, radius: Float, width: Float, direction: Float) {
        // Match the shader's circular ends and tangent-continuous bridge.
        val extension = ((width - 2f * radius) / (1.35f * radius)).coerceIn(0f, 1f)
        val opening = extension * extension * (3f - 2f * extension)
        val fieldRadius = radius * (1f - 0.10f * opening)
        val end = width - fieldRadius
        val bridge = minOf(end, radius + 1.76f * radius)
        val waist = radius + (bridge - radius) * 0.49f
        val waistHeight = radius * (1f - 0.37f * opening)

        fun transition(from: Float, y0: Float, to: Float, y1: Float) {
            val step = (to - from) / 3f
            contour.cubicTo(from + step, y0, to - step, y1, to, y1)
        }

        contour.rewind()
        contour.moveTo(radius, -radius)
        transition(radius, -radius, waist, -waistHeight)
        transition(waist, -waistHeight, bridge, -fieldRadius)
        contour.lineTo(end, -fieldRadius)
        cap.set(end - fieldRadius, -fieldRadius, end + fieldRadius, fieldRadius)
        contour.arcTo(cap, -90f, 180f, false)
        contour.lineTo(bridge, fieldRadius)
        transition(bridge, fieldRadius, waist, waistHeight)
        transition(waist, waistHeight, radius, radius)
        cap.set(0f, -radius, radius * 2f, radius)
        contour.arcTo(cap, 90f, 180f, false)
        contour.close()

        placement.setScale(direction, 1f)
        placement.postTranslate(start, centerY)
        contour.transform(placement)
    }

    fun release() = lens.release()
}
