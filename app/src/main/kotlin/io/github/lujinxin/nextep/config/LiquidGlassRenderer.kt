package io.github.lujinxin.nextep.config

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import io.github.lujinxin.nextep.logging.NeXtepLog
import kotlin.math.roundToInt

internal data class LiquidGlassPalette(val dark: Boolean, val page: Int, val tint: Int, val selection: Int)

/** Records the backdrop, then composites glass and an independent moving lens. */
internal class LiquidGlassRenderer(
    context: Context,
    private val palette: () -> LiquidGlassPalette = {
        LiquidGlassPalette(SettingsPalette.isDark(context), SettingsPalette.page(context),
            SettingsPalette.glassTint(context), SettingsPalette.container(context))
    },
) {
    private val density = context.resources.displayMetrics.density
    private val margin = (40f * density).roundToInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val inset = RectF()
    private val pageNode = RenderNode("NeXtep-PageBackdrop")
    private val glassNode = RenderNode("NeXtep-GlassBackdrop")
    private val selectionNode = RenderNode("NeXtep-SelectionLens")
    private var glassShader: RuntimeShader? = null
    private var selectionShader: RuntimeShader? = null
    private var opticsAvailable = true
    private var captured = false
    private var captureWidth = 0
    private var captureHeight = 0
    private val previousBounds = RectF()
    private val vibrancy = RenderEffect.createColorFilterEffect(
        ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) }),
    )
    private val blur = RenderEffect.createBlurEffect(4f * density, 4f * density, vibrancy, Shader.TileMode.CLAMP)

    fun capture(source: RenderNode, width: Int, height: Int, sourceX: Int, sourceY: Int) {
        captureBackdrop(width, height) { page ->
            page.translate(sourceX.toFloat(), sourceY.toFloat())
            page.drawRenderNode(source)
        }
    }

    fun captureBackdrop(width: Int, height: Int, drawBackdrop: (Canvas) -> Unit) {
        captureWidth = width + 2 * margin
        captureHeight = height + 2 * margin
        pageNode.setPosition(0, 0, captureWidth, captureHeight)
        val page = pageNode.beginRecording(captureWidth, captureHeight)
        try {
            page.drawColor(palette().page)
            page.translate(margin.toFloat(), margin.toFloat())
            drawBackdrop(page)
        } finally { pageNode.endRecording() }
        glassNode.setPosition(-margin, -margin, width + margin, height + margin)
        val glass = glassNode.beginRecording(captureWidth, captureHeight)
        try { glass.drawRenderNode(pageNode) }
        finally { glassNode.endRecording() }
        captured = true
        glassNode.setRenderEffect(if (previousBounds.isEmpty) blur else baseEffect(previousBounds))
    }

    private fun baseEffect(bounds: RectF): RenderEffect {
        // The vertical volume vessel is narrower than the navigation capsule.
        val height = if (bounds.width() < bounds.height()) minOf(24f * density, bounds.width() * 0.48f)
            else 24f * density
        return opticalEffect(bounds, height, 24f * density, false)?.let {
            RenderEffect.createChainEffect(it, blur)
        } ?: blur
    }

    private fun opticalEffect(bounds: RectF, height: Float, amount: Float, selection: Boolean): RenderEffect? {
        if (!opticsAvailable) return null
        return runCatching {
            val shader = if (selection) selectionShader ?: LiquidGlassLens.newShader(true).also { selectionShader = it }
                else glassShader ?: LiquidGlassLens.newShader(false).also { glassShader = it }
            LiquidGlassLens.effect(shader, bounds, margin.toFloat(), height, amount, selection)
        }.onFailure {
            opticsAvailable = false
            NeXtepLog.warn("settings_glass", "Lens shader unavailable; keeping the GPU blur", it)
        }.getOrNull()
    }

    fun drawBase(canvas: Canvas, bounds: RectF) {
        if (bounds.isEmpty) return
        if (previousBounds != bounds) {
            previousBounds.set(bounds)
            glassNode.setRenderEffect(baseEffect(bounds))
        }
        val save = canvas.save()
        roundedClip(canvas, bounds)
        if (captured && canvas.isHardwareAccelerated) canvas.drawRenderNode(glassNode)
        else {
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = palette().page
            canvas.drawRect(bounds, paint)
        }
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = palette().tint
        canvas.drawRect(bounds, paint)
        canvas.restoreToCount(save)
        drawRim(canvas, bounds, 0.75f)
    }

    fun drawSelection(
        canvas: Canvas, barBounds: RectF, lensBounds: RectF, press: Float,
        scaleX: Float, scaleY: Float, panelOffset: Float, panelScale: Float,
        drawAccentItems: (Canvas) -> Unit,
    ) {
        if (captureWidth == 0 || captureHeight == 0 || !canvas.isHardwareAccelerated) {
            val save = canvas.save()
            canvas.translate(panelOffset, 0f)
            roundedClip(canvas, lensBounds)
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = palette().selection
            canvas.drawRect(lensBounds, paint)
            drawAccentItems(canvas)
            canvas.restoreToCount(save)
            return
        }
        // Like Miuix's CombinedBackdrop, the lens sees the page and accent-colored tabs.
        selectionNode.setPosition(-margin, -margin, captureWidth - margin, captureHeight - margin)
        val recording = selectionNode.beginRecording(captureWidth, captureHeight)
        try {
            recording.translate(margin.toFloat(), margin.toFloat())
            recording.scale(panelScale, panelScale, barBounds.centerX(), barBounds.centerY())
            drawBase(recording, barBounds)
            drawAccentItems(recording)
        } finally { selectionNode.endRecording() }
        selectionNode.setRenderEffect(opticalEffect(lensBounds,
            10f * density * press, 14f * density * press, true))
        val save = canvas.save()
        canvas.translate(panelOffset, 0f)
        canvas.scale(scaleX, scaleY, lensBounds.centerX(), lensBounds.centerY())
        roundedClip(canvas, lensBounds)
        canvas.drawRenderNode(selectionNode)
        paint.style = Paint.Style.FILL
        paint.shader = null
        val neutral = if (palette().dark) Color.WHITE else Color.BLACK
        paint.color = androidx.core.graphics.ColorUtils.setAlphaComponent(neutral, (17.85f * (1f - press)).roundToInt())
        canvas.drawRect(lensBounds, paint)
        paint.color = Color.argb((7.65f * press).roundToInt(), 0, 0, 0)
        canvas.drawRect(lensBounds, paint)
        drawRim(canvas, lensBounds, press)
        canvas.restoreToCount(save)
    }

    private fun roundedClip(canvas: Canvas, bounds: RectF) {
        clip.reset()
        val radius = minOf(bounds.width(), bounds.height()) / 2f
        clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
        canvas.clipPath(clip)
    }

    private fun drawRim(canvas: Canvas, bounds: RectF, strength: Float) {
        if (strength <= 0f) return
        val dark = palette().dark
        val high = if (dark) 125 else 235
        val low = if (dark) 16 else 35
        fun alpha(value: Int) = Color.argb((value * strength).roundToInt(), 255, 255, 255)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density
        paint.color = Color.WHITE
        paint.shader = SweepGradient(bounds.centerX(), bounds.centerY(),
            intArrayOf(alpha(low), alpha(high), alpha(low), alpha(high), alpha(low)),
            floatArrayOf(0f, 0.2f, 0.45f, 0.7f, 1f))
        inset.set(bounds)
        inset.inset(density / 2f, density / 2f)
        if (!inset.isEmpty) {
            val radius = minOf(inset.width(), inset.height()) / 2f
            canvas.drawRoundRect(inset, radius, radius, paint)
        }
        paint.shader = null
        paint.style = Paint.Style.FILL
    }

    fun clear() {
        pageNode.discardDisplayList()
        glassNode.discardDisplayList()
        selectionNode.discardDisplayList()
        captured = false
        captureWidth = 0
        captureHeight = 0
        previousBounds.setEmpty()
    }
}
