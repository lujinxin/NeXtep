package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.InsetDrawable
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import kotlin.math.roundToInt

/** The shared Qyin lens on the video and app control pages. */
internal class VideoGlassButton(context: Context, initialIcon: Icon) : View(context) {
    enum class Icon { PREVIOUS, PLAY, PAUSE, PLAY_PAUSE, NEXT, FIT, FILL, RETURN, CLOSE, MORE, OPEN_PLAYER }

    private val density = resources.displayMetrics.density
    private val glyph = Path()
    private val outline = Path()
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var icon = initialIcon
    private val material = WorkspaceGlassDrawable(
        density, material = if (initialIcon == Icon.PAUSE || initialIcon == Icon.PLAY) 0.1f else 0.14f,
        primary = initialIcon == Icon.PAUSE || initialIcon == Icon.PLAY,
    )

    init {
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        updateGlyph()
        // A 36dp glass circle keeps a full 48dp touch target.
        background = InsetDrawable(material, dp(6))
    }

    fun setGlassBackdrop(backdrop: WorkspaceSceneBackdrop) {
        material.setScene(backdrop.sourceFor(this))
    }

    fun releaseGlassBackdrop() {
        material.releaseScene()
    }

    fun setIcon(value: Icon) {
        if (icon == value) return
        icon = value
        updateGlyph()
        invalidate()
    }

    private fun updateGlyph() {
        glyph.reset()
        outline.reset()
        when (icon) {
            Icon.PREVIOUS -> {
                glyph.addRect(4f, 4f, 7f, 20f, Path.Direction.CW)
                glyph.moveTo(20f, 4f)
                glyph.lineTo(8f, 12f)
                glyph.lineTo(20f, 20f)
                glyph.close()
            }
            Icon.NEXT -> {
                glyph.addRect(17f, 4f, 20f, 20f, Path.Direction.CW)
                glyph.moveTo(4f, 4f)
                glyph.lineTo(16f, 12f)
                glyph.lineTo(4f, 20f)
                glyph.close()
            }
            Icon.PLAY -> {
                glyph.moveTo(8f, 4f)
                glyph.lineTo(20f, 12f)
                glyph.lineTo(8f, 20f)
                glyph.close()
            }
            Icon.PAUSE -> {
                glyph.addRect(6.5f, 4f, 10f, 20f, Path.Direction.CW)
                glyph.addRect(14f, 4f, 17.5f, 20f, Path.Direction.CW)
            }
            Icon.PLAY_PAUSE -> {
                glyph.moveTo(3f, 5f)
                glyph.lineTo(12f, 12f)
                glyph.lineTo(3f, 19f)
                glyph.close()
                glyph.addRect(15f, 5f, 17.5f, 19f, Path.Direction.CW)
                glyph.addRect(20f, 5f, 22.5f, 19f, Path.Direction.CW)
            }
            Icon.FILL -> {
                outline.moveTo(9f, 4f)
                outline.lineTo(4f, 4f)
                outline.lineTo(4f, 9f)
                outline.moveTo(15f, 4f)
                outline.lineTo(20f, 4f)
                outline.lineTo(20f, 9f)
                outline.moveTo(4f, 15f)
                outline.lineTo(4f, 20f)
                outline.lineTo(9f, 20f)
                outline.moveTo(20f, 15f)
                outline.lineTo(20f, 20f)
                outline.lineTo(15f, 20f)
            }
            Icon.FIT -> {
                outline.addRoundRect(2f, 4f, 22f, 20f, 1f, 1f, Path.Direction.CW)
                outline.addRect(7f, 5f, 17f, 19f, Path.Direction.CW)
            }
            Icon.RETURN -> {
                outline.addRoundRect(2f, 4f, 22f, 20f, 2f, 2f, Path.Direction.CW)
                glyph.addRoundRect(12f, 11f, 19f, 17f, 0.8f, 0.8f, Path.Direction.CW)
            }
            Icon.CLOSE -> {
                outline.moveTo(6f, 6f)
                outline.lineTo(18f, 18f)
                outline.moveTo(18f, 6f)
                outline.lineTo(6f, 18f)
            }
            Icon.MORE -> {
                for (x in floatArrayOf(5f, 12f, 19f)) {
                    glyph.addCircle(x, 12f, 1.6f, Path.Direction.CW)
                }
            }
            Icon.OPEN_PLAYER -> {
                outline.moveTo(4f, 11f)
                outline.lineTo(4f, 4f)
                outline.lineTo(11f, 4f)
                outline.moveTo(20f, 13f)
                outline.lineTo(20f, 20f)
                outline.lineTo(13f, 20f)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(dp(20).toFloat(), width.toFloat(), height.toFloat())
        if (size <= 0f) return
        val save = canvas.save()
        canvas.translate((width - size) / 2f + material.contentOffsetX, (height - size) / 2f + material.contentOffsetY)
        canvas.scale(material.contentScale, material.contentScale, size / 2f, size / 2f)
        canvas.scale(size / 24f, size / 24f)
        glyphPaint.style = Paint.Style.FILL
        canvas.drawPath(glyph, glyphPaint)
        glyphPaint.style = Paint.Style.STROKE
        canvas.drawPath(outline, glyphPaint)
        canvas.restoreToCount(save)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // A tooltip can still consume touches while a non-clickable button fades.
        if (!isClickable && event.actionMasked == MotionEvent.ACTION_DOWN) return false
        return super.onTouchEvent(event)
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun onDetachedFromWindow() {
        material.releaseScene()
        material.jumpToCurrentState()
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int) = (value * density).roundToInt()
}
