package io.github.lujinxin.nextep.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import com.qyin.liquidglass.GlassLens
import com.qyin.liquidglass.GlassMotion

/** A vertical glass volume control using the existing level gesture. */
internal class AppVolumeGlass(private val view: View) {
    private val density = view.resources.displayMetrics.density
    private val vessel = GlassLens()
    private val liquid = GlassLens()
    private val motion = GlassMotion(GlassMotion.SLIDER)
    private val vesselStyle = workspaceStandardGlass(0.8f)
    private val liquidStyle = workspaceStandardGlass(0.25f)
    private val wallpaper = WorkspaceGlassWallpaper(view)
    private val outline = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setPressed(pressed: Boolean) {
        if (motion.held() == pressed) return
        if (pressed) motion.begin(liquidStyle.reduced())
        else motion.end(false, false, liquidStyle)
        view.invalidate()
    }

    fun draw(canvas: Canvas, track: RectF, percent: Int, light: Boolean, enabled: Boolean) {
        if (track.isEmpty) return
        val now = System.nanoTime()
        val moving = motion.frame(now, liquidStyle)
        vessel.frameTime(now)
        liquid.frameTime(now)
        val foreground = if (light) Color.rgb(19, 27, 40) else Color.WHITE
        vesselStyle.foreground = foreground
        liquidStyle.foreground = foreground
        vessel.draw(
            canvas, track.centerX(), track.centerY(), track.width(), track.height(), 1f, 1f,
            0f, 0f, 0f, 0f, GlassLens.PANEL, vesselStyle, density, wallpaper.source(),
        )

        val inset = 1.1f * density
        val innerWidth = track.width() - 2f * inset
        val innerHeight = track.height() - 2f * inset
        if (percent > 0 && innerWidth > 0f && innerHeight > 0f) {
            val bottom = track.bottom - inset
            val fillTop = bottom - innerHeight * percent.coerceIn(0, 100) / 100f
            val radius = minOf(track.width(), track.height()) / 2f
            outline.reset()
            outline.addRoundRect(track, radius, radius, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(outline)
            canvas.clipRect(track.left + inset, fillTop, track.right - inset, bottom)
            val alpha = if (!enabled) 42 else if (light) 128 else 180
            paint.color = Color.argb(alpha, 255, 255, 255)
            canvas.drawRoundRect(
                track.left + inset, track.top + inset, track.right - inset, bottom,
                innerWidth / 2f, innerWidth / 2f, paint,
            )
            // Clip the full-height lens at the liquid level so the meniscus stays horizontal.
            liquid.draw(
                canvas, track.centerX(), track.centerY(), innerWidth, innerHeight, 1f, 1f,
                motion.pressure, 0f, -motion.pressure * 0.35f, 0f,
                GlassLens.THUMB, liquidStyle, density, null,
            )
            canvas.restoreToCount(save)
        }
        if (moving) view.postInvalidateOnAnimation()
    }

    fun clear() {
        motion.end(false, true, liquidStyle)
        motion.press.reset(0.0)
        motion.idle()
        vessel.release()
        liquid.release()
    }
}
