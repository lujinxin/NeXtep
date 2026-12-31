package io.github.lujinxin.nextep.systemui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.qyin.liquidglass.GlassLens
import com.qyin.liquidglass.GlassMotion

/** One continuous action-button lens refracts the wallpaper and the volume level together. */
internal class AppVolumeGlass(private val view: View) {
    private val density = view.resources.displayMetrics.density
    private val lens = GlassLens()
    private val style = workspaceStandardGlass(WORKSPACE_BUTTON_MATERIAL)
    private val motion = GlassMotion(GlassMotion.SLIDER)
    private val wallpaper = WorkspaceGlassWallpaper(view)
    private val levelBounds = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var levelTop = 0f
    private var radiusY = 0f
    private var levelSampled = false
    private var source: GlassLens.Backdrop? = null
    private val backdrop = GlassLens.Backdrop { canvas ->
        source?.draw(canvas)
        drawLevel(canvas)
        levelSampled = true
    }

    fun setPressed(pressed: Boolean) {
        if (motion.held() == pressed) return
        if (pressed) motion.begin(style.reduced())
        else motion.end(false, false, style)
        view.invalidate()
    }

    fun draw(canvas: Canvas, track: RectF, percent: Int, foreground: Int, enabled: Boolean) {
        if (track.isEmpty) return
        val level = percent.coerceIn(0, 100) / 100.0
        // Only the reflection follows the spring. The liquid and the label show the actual value.
        if (motion.held()) motion.position.t = level else motion.position.reset(level)
        val now = System.nanoTime()
        val moving = motion.frame(now, style)
        val lightY = (1f - 2f * motion.position.x.toFloat()) * motion.pressure
        // Transpose the slider's cross-axis stretch, keeping the hit range fixed vertically.
        val scaleX = 1f + (motion.sy - 1f) * 0.4f
        style.foreground = foreground
        levelBounds.set(track)
        levelBounds.inset(track.width() * (1f - scaleX) / 2f, 0f)
        radiusY = minOf(track.width(), track.height()) / 2f
        levelTop = track.bottom - track.height() * level.toFloat()
        paint.color = if (style.darkInk()) 0x40105DA9 else 0x409DDDFF
        if (!enabled) paint.alpha = 18

        source = wallpaper.source()
        levelSampled = false
        lens.frameTime(now)
        lens.draw(
            canvas, track.centerX(), track.centerY(), track.width(), track.height(), scaleX, 1f,
            motion.pressure, 0f, lightY, motion.pulse, GlassLens.BUTTON, style, density,
            if (source != null) backdrop else null,
        )
        // The lightweight renderer can skip the backdrop even when a wallpaper is available.
        if (!levelSampled) drawLevel(canvas)
        if (moving) view.postInvalidateOnAnimation()
    }

    private fun drawLevel(canvas: Canvas) {
        if (levelTop >= levelBounds.bottom) return
        val save = canvas.save()
        canvas.clipRect(levelBounds.left, levelTop, levelBounds.right, levelBounds.bottom)
        canvas.drawRoundRect(levelBounds, levelBounds.width() / 2f, radiusY, paint)
        canvas.restoreToCount(save)
    }

    fun clear() {
        motion.end(false, true, style)
        motion.press.reset(0.0)
        motion.position.reset(0.0)
        motion.speed.reset(0.0)
        motion.idle()
        source = null
        lens.release()
    }
}
