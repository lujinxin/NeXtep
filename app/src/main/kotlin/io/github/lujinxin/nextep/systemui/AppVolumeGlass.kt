package io.github.lujinxin.nextep.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import io.github.lujinxin.nextep.config.LiquidGlassPalette
import io.github.lujinxin.nextep.config.LiquidGlassRenderer
import io.github.lujinxin.nextep.logging.NeXtepLog

/** The same blurred, refractive glass and selection lens used by the app's tab bar. */
internal class AppVolumeGlass(private val view: View, private val backdropHost: View,
    private val wallpaperSource: () -> Drawable?) {
    private val density = view.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Path()
    private val lens = RectF()
    private var lightBackdrop = false
    private val renderer = LiquidGlassRenderer(view.context) {
        LiquidGlassPalette(
            dark = !lightBackdrop,
            page = Color.TRANSPARENT,
            tint = if (lightBackdrop) Color.argb(72, 255, 255, 255) else Color.argb(72, 40, 40, 44),
            selection = Color.TRANSPARENT,
        )
    }
    private var backdrop: Drawable? = null
    private val backdropBounds = Rect()
    private var sourceX = Float.NaN
    private var sourceY = Float.NaN
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var captureWarningLogged = false

    fun draw(canvas: Canvas, track: RectF, percent: Int, press: Float, light: Boolean, enabled: Boolean) {
        if (track.isEmpty) return
        lightBackdrop = light
        captureBackdrop(canvas)
        renderer.drawBase(canvas, track)
        if (percent <= 0) return

        val inset = 1.1f * density
        val innerWidth = track.width() - 2f * inset
        val innerHeight = track.height() - 2f * inset
        if (innerWidth <= 0f || innerHeight <= 0f) return
        val bottom = track.bottom - inset
        val fillTop = bottom - innerHeight * percent.coerceIn(0, 100) / 100f

        // Use one full-height glass lens; a horizontal clip alone defines the
        // liquid level, so the fill never develops its own rounded top edge.
        lens.set(track.left + inset, track.top + inset, track.right - inset, bottom)
        val radius = minOf(track.width(), track.height()) / 2f
        outline.reset()
        outline.addRoundRect(track, radius, radius, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(outline)
        canvas.clipRect(lens.left, fillTop, lens.right, bottom)
        val lensPress = (0.55f + press * 0.45f).coerceIn(0f, 1f)
        renderer.drawSelection(canvas, track, lens, lensPress, 1f, 1f, 0f, 1f) { recording ->
            val alpha = if (!enabled) 42 else if (lightBackdrop) 112 else 146
            paint.color = Color.argb(alpha, 255, 255, 255)
            val lensRadius = minOf(lens.width(), lens.height()) / 2f
            recording.drawRoundRect(lens, lensRadius, lensRadius, paint)
        }
        canvas.restoreToCount(save)
    }

    private fun captureBackdrop(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated || view.width <= 0 || view.height <= 0) return
        val wallpaper = wallpaperSource()
        val background = wallpaper ?: backdropHost.background
        wallpaper?.setBounds(0, 0, backdropHost.width, backdropHost.height)
        val origin = originInBackdrop()
        if (background == null || background.bounds.isEmpty || origin == null) {
            if (backdrop != null) clear()
            return
        }
        if (backdrop === background && backdropBounds == background.bounds && sourceX == origin.first &&
            sourceY == origin.second && sourceWidth == view.width && sourceHeight == view.height) return
        runCatching {
            renderer.captureBackdrop(view.width, view.height) { recording ->
                // Record precisely the backdrop at the slider's logical location,
                // using the tab-bar renderer's own blur, vibrancy and lens pipeline.
                recording.translate(-origin.first, -origin.second)
                background.draw(recording)
            }
            backdrop = background
            backdropBounds.set(background.bounds)
            sourceX = origin.first
            sourceY = origin.second
            sourceWidth = view.width
            sourceHeight = view.height
        }.onFailure {
            clear()
            if (!captureWarningLogged) {
                captureWarningLogged = true
                NeXtepLog.warn("app_volume_glass", "Could not record the workspace backdrop", it)
            }
        }
    }

    /** The stopping point shares the panel's logical axes, including rotation. */
    private fun originInBackdrop(): Pair<Float, Float>? {
        var child = view
        var x = 0f
        var y = 0f
        while (child !== backdropHost) {
            val parent = child.parent as? View ?: return null
            x += child.left + child.translationX - parent.scrollX
            y += child.top + child.translationY - parent.scrollY
            child = parent
        }
        return x to y
    }

    fun clear() {
        backdrop = null
        backdropBounds.setEmpty()
        renderer.clear()
    }
}
