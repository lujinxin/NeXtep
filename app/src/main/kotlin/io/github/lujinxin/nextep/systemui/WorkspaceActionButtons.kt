package io.github.lujinxin.nextep.systemui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import androidx.core.graphics.ColorUtils
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.launcher.LauncherPackageResolver
import io.github.lujinxin.nextep.trigger.TriggerBroadcastContract
import io.github.lujinxin.nextep.workspace.SidebarButtonLayout
import io.github.lujinxin.nextep.workspace.SidebarSide
import kotlin.math.abs
import kotlin.math.roundToLong

/** A single track behind two independent 48 dp touch targets. */
internal class SidebarSelector(
    context: Context,
    onSideRequested: (SidebarSide) -> Unit,
) : LinearLayout(context) {
    private val useDividedDiagram = LauncherPackageResolver.usesFrameworkHooks(
        TriggerBroadcastContract.resolveHomePackage(context),
    )
    private val leftButton = SideButton(context, SidebarSide.LEFT, useDividedDiagram)
    private val rightButton = SideButton(context, SidebarSide.RIGHT, useDividedDiagram)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var position = 0f
    private val slide = ValueAnimator.ofFloat(0f, 1f).apply {
        interpolator = PathInterpolator(0.23f, 0.95f, 0.36f, 1f)
        addUpdateListener { applyPosition(it.animatedValue as Float) }
    }

    init {
        orientation = HORIZONTAL
        isBaselineAligned = false
        // These are physical sides of the panel, independent of the language.
        layoutDirection = LAYOUT_DIRECTION_LTR
        setWillNotDraw(false)
        leftButton.setOnClickListener { onSideRequested(SidebarSide.LEFT) }
        rightButton.setOnClickListener { onSideRequested(SidebarSide.RIGHT) }
        addView(leftButton, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(rightButton, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        refreshLanguage()
    }

    fun refreshLanguage() {
        leftButton.contentDescription = AppLanguage.string(context, R.string.window_side_left)
        rightButton.contentDescription = AppLanguage.string(context, R.string.window_side_right)
    }

    fun setSide(side: SidebarSide) {
        val selectRight = side == SidebarSide.RIGHT
        val selectedButton = if (selectRight) rightButton else leftButton
        if (selectedButton.isSelected) return
        leftButton.isSelected = !selectRight
        rightButton.isSelected = selectRight
        slide.cancel()
        val target = if (selectRight) 1f else 0f
        if (position == target || !isLaidOut || !isShown || !ValueAnimator.areAnimatorsEnabled()) {
            applyPosition(target)
            return
        }
        slide.duration = (180f * abs(target - position)).roundToLong().coerceAtLeast(1L)
        slide.setFloatValues(position, target)
        slide.start()
    }

    private fun applyPosition(value: Float) {
        position = value
        leftButton.setSelectionAmount(1f - value)
        rightButton.setSelectionAmount(value)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        if (slide.isStarted) slide.end()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val save = canvas.save()
        canvas.scale(width / 96f, height / 48f)
        paint.style = Paint.Style.FILL
        paint.color = 0x28C6E4FF
        canvas.drawRoundRect(0f, 6f, 96f, 42f, 18f, 18f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 0.65f
        paint.color = 0x13FFFFFF
        canvas.drawRoundRect(0.325f, 6.325f, 95.675f, 41.675f, 17.675f, 17.675f, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xFFE0F1FF.toInt()
        val start = 3f + 45f * position
        canvas.drawRoundRect(start, 9f, start + 45f, 39f, 15f, 15f, paint)
        canvas.restoreToCount(save)
    }

    private class SideButton(
        context: Context,
        side: SidebarSide,
        private val useDividedDiagram: Boolean,
    ) : WorkspaceIconButton(context, stroke = 1.8f, iconSize = 22f, offsetX = 1.5f) {
        private val railOnRight = SidebarButtonLayout.sideInPanel(side) == SidebarSide.RIGHT

        init {
            if (!useDividedDiagram) {
                if (railOnRight) scaleX = -1f
                outline.addRoundRect(2.4f, 3.9f, 21.6f, 20.1f, 3.4f, 3.4f, Path.Direction.CW)
                fill.addRoundRect(5f, 6.55f, 8.9f, 17.45f, 1.3f, 1.3f, Path.Direction.CW)
            }
        }

        override fun drawGlyph(canvas: Canvas, paint: Paint) {
            if (!useDividedDiagram) return super.drawGlyph(canvas, paint)
            canvas.drawRoundRect(2.4f, 3.9f, 21.6f, 20.1f, 3.4f, 3.4f, paint)
            val dividerX = if (railOnRight) 15.5f else 8.5f
            canvas.drawLine(dividerX, 4.5f, dividerX, 19.5f, paint)
        }

        fun setSelectionAmount(amount: Float) {
            tint = ColorUtils.blendARGB(0xFFDFEDFA.toInt(), 0xFF173E60.toInt(), amount)
        }

        override fun getAccessibilityClassName(): CharSequence = RadioButton::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isCheckable = true
            info.isChecked = isSelected
        }
    }
}

/** Paths use a 24-unit viewport. Only the artwork shrinks when pressed. */
internal abstract class WorkspaceIconButton(
    context: Context,
    stroke: Float,
    private val iconSize: Float = 24f,
    private val offsetX: Float = 0f,
) : View(context) {
    protected val outline = Path()
    protected val fill = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = stroke
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    protected var tint = 0xFFF5FBFF.toInt()
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val unit = minOf(width, height) / 48f
        val scale = unit * iconSize / 24f * (if (isPressed) 0.92f else 1f)
        val save = canvas.save()
        canvas.translate(width / 2f + offsetX * unit, height / 2f)
        canvas.scale(scale, scale)
        canvas.translate(-12f, -12f)
        paint.color = tint
        paint.style = Paint.Style.STROKE
        drawGlyph(canvas, paint)
        canvas.restoreToCount(save)
    }

    protected open fun drawGlyph(canvas: Canvas, paint: Paint) {
        canvas.drawPath(outline, paint)
        if (!fill.isEmpty) {
            paint.style = Paint.Style.FILL
            canvas.drawPath(fill, paint)
        }
    }
}

internal class WorkspaceSettingsButton(context: Context) : WorkspaceIconButton(context, stroke = 1.75f) {
    init {
        // One rounded tooth and its shoulders, from -30 to +30 degrees around the top.
        val tooth = Path().apply {
            moveTo(8.125f, 5.288f)
            quadTo(8.68f, 4.97f, 9.29f, 4.74f)
            quadTo(9.67f, 4.59f, 9.76f, 4.24f)
            lineTo(10.1f, 3.05f)
            cubicTo(10.23f, 2.52f, 10.71f, 2.14f, 11.26f, 2.14f)
            lineTo(12.74f, 2.14f)
            cubicTo(13.29f, 2.14f, 13.77f, 2.52f, 13.9f, 3.05f)
            lineTo(14.24f, 4.24f)
            quadTo(14.33f, 4.59f, 14.71f, 4.74f)
            quadTo(15.32f, 4.97f, 15.875f, 5.288f)
        }
        val rotation = Matrix()
        repeat(6) { index ->
            rotation.setRotate(index * 60f, 12f, 12f)
            outline.addPath(tooth, rotation)
        }
        outline.addCircle(12f, 12f, 3.32f, Path.Direction.CW)
    }
}

internal class WorkspaceExitButton(context: Context) : WorkspaceIconButton(context, stroke = 1.85f) {
    init {
        outline.apply {
            moveTo(9.15f, 6.85f)
            lineTo(6.15f, 6.85f)
            arcTo(3f, 6.85f, 9.3f, 13.15f, -90f, -90f, false)
            lineTo(3f, 17.85f)
            arcTo(3f, 14.7f, 9.3f, 21f, 180f, -90f, false)
            lineTo(14f, 21f)
            arcTo(10.85f, 14.7f, 17.15f, 21f, 90f, -90f, false)
            lineTo(17.15f, 14.85f)

            moveTo(9.4f, 14.6f)
            lineTo(20.65f, 3.35f)
            moveTo(13.85f, 3f)
            lineTo(20.15f, 3f)
            quadTo(21f, 3f, 21f, 3.85f)
            lineTo(21f, 10.15f)
        }
    }
}
