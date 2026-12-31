package io.github.lujinxin.nextep.systemui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import com.qyin.liquidglass.GlassLens
import com.qyin.liquidglass.GlassMotion
import com.qyin.liquidglass.GlassStyle

internal const val WORKSPACE_BUTTON_MATERIAL = 0.2f

/** The studio's “青音标准” restores the defaults and each component's material. */
internal fun workspaceStandardGlass(material: Float) = GlassStyle().apply {
    this.material = material
}

private val transparentGlassAtlas by lazy {
    val clear = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    GlassLens.Atlas(clear, clear, Matrix())
}

/** Draws the Qyin lens from the host's existing pressed state and touch hotspot. */
internal class WorkspaceGlassDrawable(
    private val density: Float,
    material: Float = WORKSPACE_BUTTON_MATERIAL,
    private val kind: Int = GlassLens.BUTTON,
    private val widthPx: Int = -1,
    private val heightPx: Int = -1,
    primary: Boolean = false,
    private val wallpaper: WorkspaceGlassWallpaper? = null,
    private val animateGeometry: Boolean = true,
) : Drawable() {
    private val style = workspaceStandardGlass(material).apply { play = primary }
    private val lens = GlassLens()
    private var scene: (() -> GlassLens.Atlas?)? = null
    private val motion = GlassMotion(if (kind == GlassLens.THUMB) GlassMotion.SLIDER else GlassMotion.BUTTON)
    private val layerBounds = RectF()
    private val layerPaint = Paint()
    private var hotspotX = Float.NaN
    private var hotspotY = Float.NaN
    private var startX = 0f
    private var startY = 0f

    private val span: Float
        get() = minOf(bounds.width(), bounds.height()).toFloat().coerceAtLeast(1f)

    val contentOffsetX: Float get() = motion.dx * span * 0.72f
    val contentOffsetY: Float get() = motion.dy * span * 0.72f
    val contentScale: Float get() = motion.glyph

    override fun isStateful(): Boolean = true

    override fun onStateChange(stateSet: IntArray): Boolean {
        val enabled = android.R.attr.state_enabled in stateSet
        val pressed = enabled && android.R.attr.state_pressed in stateSet
        if (pressed == motion.held()) return false
        if (pressed) {
            startX = hotspotX.takeIf(Float::isFinite) ?: bounds.exactCenterX()
            startY = hotspotY.takeIf(Float::isFinite) ?: bounds.exactCenterY()
            motion.begin(style.reduced())
        } else {
            motion.end(false, !enabled, style)
            hotspotX = Float.NaN
            hotspotY = Float.NaN
        }
        invalidateSelf()
        return true
    }

    override fun setHotspot(x: Float, y: Float) {
        hotspotX = x
        hotspotY = y
        if (motion.held() && kind == GlassLens.BUTTON) {
            motion.drag(((x - startX) / span).toDouble(), ((y - startY) / span).toDouble(), style)
            invalidateSelf()
        }
    }

    fun setHighlight(highlighted: Boolean) {
        val shine = if (highlighted) 1.25f else 1f
        if (style.shine == shine) return
        style.shine = shine
        invalidateSelf()
    }

    fun setForegroundColor(color: Int) {
        if (style.foreground == color) return
        style.foreground = color
        invalidateSelf()
    }

    fun setScene(source: () -> GlassLens.Atlas?) {
        scene = source
        style.quality = GlassStyle.Quality.HIGH
        invalidateSelf()
    }

    fun releaseScene() {
        lens.release()
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val now = System.nanoTime()
        val moving = motion.frame(now, style)
        if (layerPaint.alpha == 0) {
            if (moving) invalidateSelf()
            return
        }
        lens.frameTime(now)
        val restore = if (layerPaint.alpha < 255 || layerPaint.colorFilter != null) {
            layerBounds.set(bounds)
            layerBounds.inset(-span * 0.3f, -span * 0.3f)
            canvas.saveLayer(layerBounds, layerPaint)
        } else null
        val centerX = bounds.exactCenterX() + if (animateGeometry) contentOffsetX else 0f
        val centerY = bounds.exactCenterY() + if (animateGeometry) contentOffsetY else 0f
        val scaleX = if (animateGeometry) motion.sx else 1f
        val scaleY = if (animateGeometry) motion.sy else 1f
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        val lightX = motion.dx * 4f
        val lightY = motion.dy * 4f
        val currentScene = scene
        val drewScene = if (currentScene != null && canvas.isHardwareAccelerated) {
            lens.drawSampled(
                canvas, centerX, centerY, width, height, scaleX, scaleY, motion.pressure, lightX, lightY,
                motion.pulse, kind, style, density, currentScene() ?: transparentGlassAtlas, 0f,
            )
        } else false
        if (!drewScene) {
            lens.draw(canvas, centerX, centerY, width, height, scaleX, scaleY,
                motion.pressure, lightX, lightY, motion.pulse, kind, style, density, wallpaper?.source())
        }
        if (restore != null) canvas.restoreToCount(restore)
        if (moving) invalidateSelf()
    }

    override fun jumpToCurrentState() {
        motion.end(false, true, style)
        motion.press.reset(0.0)
        motion.x.reset(0.0)
        motion.y.reset(0.0)
        motion.wave.reset(0.0)
        motion.tick(0.0, style)
        motion.idle()
        hotspotX = Float.NaN
        hotspotY = Float.NaN
        invalidateSelf()
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (changed && !visible) jumpToCurrentState()
        return changed
    }

    override fun getIntrinsicWidth(): Int = widthPx

    override fun getIntrinsicHeight(): Int = heightPx

    override fun getOutline(outline: Outline) {
        if (!bounds.isEmpty) outline.setRoundRect(bounds, span / 2f)
    }

    override fun setAlpha(alpha: Int) {
        if (layerPaint.alpha == alpha) return
        layerPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        layerPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
