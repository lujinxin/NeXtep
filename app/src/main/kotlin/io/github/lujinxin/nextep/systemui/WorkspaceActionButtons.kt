package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.drawable.InsetDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import androidx.core.graphics.ColorUtils
import com.qyin.liquidglass.GlassLens
import com.qyin.liquidglass.GlassMotion
import com.qyin.liquidglass.GlassStyle
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.launcher.LauncherPackageResolver
import io.github.lujinxin.nextep.trigger.TriggerBroadcastContract
import io.github.lujinxin.nextep.workspace.SidebarButtonLayout
import io.github.lujinxin.nextep.workspace.SidebarSide
import io.github.lujinxin.nextep.workspace.WorkspaceControlMetrics
import kotlin.math.PI
import kotlin.math.abs

/** Each surface gets its own style so card corners and foreground colors stay local. */
internal fun workspaceSelectorGlass() = workspaceStandardGlass(0.48f).apply {
    quality = GlassStyle.Quality.HIGH
}

/** A glass track behind two independent touch targets. */
internal class SidebarSelector(
    context: Context,
    private val onSideRequested: (SidebarSide) -> Unit,
    private val onPositionChanged: (Float) -> Unit,
) : LinearLayout(context) {
    private val useDividedDiagram = LauncherPackageResolver.usesFrameworkHooks(
        TriggerBroadcastContract.resolveHomePackage(context),
    )
    private val leftButton = SideButton(context, SidebarSide.LEFT, useDividedDiagram)
    private val rightButton = SideButton(context, SidebarSide.RIGHT, useDividedDiagram)
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val track = GlassLens()
    private val lens = GlassLens()
    // Keep the Studio optics during motion as well as at rest.
    private val trackStyle = workspaceSelectorGlass()
    private val lensStyle = workspaceSelectorGlass()
    private val wallpaper = WorkspaceGlassWallpaper(this)
    private val motion = GlassMotion(GlassMotion.TABS)
    private var selectedSide = SidebarSide.LEFT
    private var position = Float.NaN
    private var pointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var grabPosition = 0f
    private var dragging = false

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
        selectedSide = side
        leftButton.isSelected = side == SidebarSide.LEFT
        rightButton.isSelected = side == SidebarSide.RIGHT
        if (!dragging) settleToSide()
    }

    private fun settleToSide() {
        val target = if (selectedSide == SidebarSide.RIGHT) 1.0 else 0.0
        motion.position.t = target
        if (!isLaidOut || !isShown || lensStyle.reduced()) {
            motion.position.reset(target)
            applyPosition(target.toFloat())
        }
        invalidate()
    }

    private fun applyPosition(value: Float) {
        if (value == position) return
        position = value
        leftButton.setSelectionAmount(1f - value)
        rightButton.setSelectionAmount(value)
        onPositionChanged(value)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (pointerId != MotionEvent.INVALID_POINTER_ID && event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            // A second finger cancels the preview and any pending click on a child.
            val cancel = MotionEvent.obtain(event)
            try {
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
            } finally {
                cancel.recycle()
            }
            finishGesture(null)
            return true
        }

        val handled = super.dispatchTouchEvent(event)
        if (pointerId != MotionEvent.INVALID_POINTER_ID) {
            when (event.actionMasked) {
                MotionEvent.ACTION_UP -> finishGesture(event)
                MotionEvent.ACTION_CANCEL -> finishGesture(null)
                MotionEvent.ACTION_DOWN -> if (!handled) finishGesture(null)
            }
        }
        return handled
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                val step = width * 45f / 96f
                val center = width * 0.5f + (position - 0.5f) * step
                grabPosition = if (abs(downX - center) <= step / 2f) position
                else if (downX < width / 2f) 0f else 1f
                motion.begin(lensStyle.reduced())
                // A drag starting inside the selector belongs to its lens, not the workspace pager.
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointerId)
                if (index < 0) return false
                val dx = abs(event.getX(index) - downX)
                val dy = abs(event.getY(index) - downY)
                if (dy > touchSlop && dy > dx) finishGesture(null)
                else if (dx > touchSlop && dx > dy) {
                    dragging = true
                    moveLens(event.getX(index))
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val index = event.findPointerIndex(pointerId)
            if (index >= 0) moveLens(event.getX(index))
        }
        return true
    }

    private fun moveLens(x: Float) {
        val stride = (width * 45f / 96f).coerceAtLeast(1f)
        motion.position.t = (grabPosition + (x - downX) / stride).coerceIn(0f, 1f).toDouble()
        postInvalidateOnAnimation()
    }

    private fun finishGesture(up: MotionEvent?) {
        val index = up?.findPointerIndex(pointerId) ?: -1
        val destination = if (dragging && up != null && index >= 0 &&
            up.getY(index) in -touchSlop.toFloat()..(height + touchSlop).toFloat()) {
            if (up.getX(index) < width / 2f) SidebarSide.LEFT else SidebarSide.RIGHT
        } else null
        pointerId = MotionEvent.INVALID_POINTER_ID
        dragging = false
        parent?.requestDisallowInterceptTouchEvent(false)
        motion.end(false, up == null, lensStyle)
        if (destination != null && destination != selectedSide) {
            (if (destination == SidebarSide.LEFT) leftButton else rightButton).performClick()
        }
        settleToSide()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus && pointerId != MotionEvent.INVALID_POINTER_ID) finishGesture(null)
    }

    override fun onDetachedFromWindow() {
        if (pointerId != MotionEvent.INVALID_POINTER_ID) finishGesture(null)
        motion.position.reset(if (selectedSide == SidebarSide.RIGHT) 1.0 else 0.0)
        motion.press.reset(0.0)
        motion.idle()
        applyPosition(motion.position.x.toFloat())
        lens.release()
        track.release()
        wallpaper.releaseAtlas()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val now = System.nanoTime()
        val moving = motion.frame(now, lensStyle)
        applyPosition(motion.position.x.toFloat().coerceIn(0f, 1f))
        track.frameTime(now)
        lens.frameTime(now)
        val centerY = height / 2f
        val trackCenter = width / 2f
        val trackHeight = height * 36f / 48f
        val lensCenter = width * (25.5f + 45f * position) / 96f
        val lensWidth = width * 45f / 96f
        val lensHeight = height * 30f / 48f
        val lightX = (motion.position.v / 12.0).toFloat().coerceIn(-1f, 1f)
        val atlas = if (canvas.isHardwareAccelerated) wallpaper.sampledAtlas(0, 0, width, height) else null
        if (!track.drawSampled(canvas, trackCenter, centerY, width.toFloat(), trackHeight, 1f, 1f,
                0f, 0f, 0f, 0f, GlassLens.BASE, trackStyle, density, atlas, 0f)) {
            track.draw(canvas, trackCenter, centerY, width.toFloat(), trackHeight, 1f, 1f,
                0f, 0f, 0f, 0f, GlassLens.BASE, trackStyle, density, null)
        }
        if (!lens.drawSampled(canvas, lensCenter, centerY, lensWidth, lensHeight, motion.sx, motion.sy,
                motion.pressure, lightX, 0f, 0f, GlassLens.PILL, lensStyle, density, atlas, 0f)) {
            lens.draw(canvas, lensCenter, centerY, lensWidth, lensHeight, motion.sx, motion.sy,
                motion.pressure, lightX, 0f, 0f, GlassLens.PILL, lensStyle, density, null)
        }
        if (moving) postInvalidateOnAnimation()
    }

    private class SideButton(
        context: Context,
        side: SidebarSide,
        private val useDividedDiagram: Boolean,
    ) : WorkspaceIconButton(context, stroke = 1.8f, iconSize = 22f, offsetX = 1.5f, glassBackground = false) {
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
            artworkEmphasis = 1f + amount * 0.07f
            tint = ColorUtils.blendARGB(0xFFDFEDFA.toInt(), 0xFFFFFFFF.toInt(), amount)
            invalidate()
        }

        override fun getAccessibilityClassName(): CharSequence = RadioButton::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isCheckable = true
            info.isChecked = isSelected
        }
    }
}

/** Paths use a 24-unit viewport. The glass and artwork follow the same press state. */
internal abstract class WorkspaceIconButton(
    context: Context,
    stroke: Float,
    private val iconSize: Float = 24f,
    private val offsetX: Float = 0f,
    glassBackground: Boolean = true,
) : View(context) {
    protected val outline = Path()
    protected val fill = Path()
    protected var artworkEmphasis = 1f
    private val glass = if (glassBackground) {
        WorkspaceGlassDrawable(resources.displayMetrics.density, wallpaper = WorkspaceGlassWallpaper(this))
    } else null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = stroke
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    var tint = 0xFFF5FBFF.toInt()
        set(value) {
            if (field == value) return
            field = value
            glass?.setForegroundColor(value)
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
        glass?.let {
            // Keep the same circle-to-target ratio when a short header shrinks the controls.
            val diameter = WorkspaceControlMetrics.APP_SEARCH_BUTTON_DIAMETER_DP.toFloat()
            background = InsetDrawable(it, (1f - diameter / WorkspaceControlMetrics.ACTION_HEIGHT_DP) / 2f)
        }
    }

    override fun onDetachedFromWindow() {
        glass?.releaseScene()
        super.onDetachedFromWindow()
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val unit = minOf(width, height) / 48f
        val pressScale = glass?.contentScale ?: if (isPressed) 0.92f else 1f
        val scale = unit * iconSize / 24f * pressScale * artworkEmphasis
        val save = canvas.save()
        canvas.translate(
            width / 2f + offsetX * unit + (glass?.contentOffsetX ?: 0f),
            height / 2f + (glass?.contentOffsetY ?: 0f),
        )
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

internal class WorkspaceSettingsButton(context: Context) : WorkspaceIconButton(context, stroke = 1.75f, iconSize = 20f) {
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

internal class WorkspaceExitButton(context: Context) : WorkspaceIconButton(context, stroke = 1.85f, iconSize = 20f) {
    private val box = PathMeasure(Path().apply {
        // Start at the upper-left tangent so distances move clockwise along the actual outline.
        moveTo(6.15f, 6.85f)
        lineTo(14f, 6.85f)
        arcTo(10.85f, 6.85f, 17.15f, 13.15f, -90f, 90f, false)
        lineTo(17.15f, 17.85f)
        arcTo(10.85f, 14.7f, 17.15f, 21f, 0f, 90f, false)
        lineTo(6.15f, 21f)
        arcTo(3f, 14.7f, 9.3f, 21f, 90f, 90f, false)
        lineTo(3f, 10f)
        arcTo(3f, 6.85f, 9.3f, 13.15f, 180f, 90f, false)
        close()
    }, false)
    private val arrow = Path().apply {
        moveTo(9.4f, 14.6f)
        lineTo(20.65f, 3.35f)
        moveTo(13.85f, 3f)
        lineTo(20.15f, 3f)
        quadTo(21f, 3f, 21f, 3.85f)
        lineTo(21f, 10.15f)
    }
    private var leftAmount = 0f

    init {
        updateOpening()
    }

    fun setSidebarPosition(position: Float) {
        val amount = 1f - position
        if (leftAmount == amount) return
        leftAmount = amount
        updateOpening()
        invalidate()
    }

    private fun updateOpening() {
        val perimeter = box.length
        val straight = 14f - 6.15f
        val gapStartRight = 9.15f - 6.15f
        val gapEndRight = straight + (PI * 3.15 / 2).toFloat() + 14.85f - 10f
        val gapEndLeft = straight - gapStartRight
        val gapEnd = gapEndRight + (gapEndLeft - gapEndRight) * leftAmount
        val visibleEnd = gapEnd + perimeter - (gapEndRight - gapStartRight)
        outline.reset()
        box.getSegment(gapEnd, minOf(visibleEnd, perimeter), outline, true)
        if (visibleEnd > perimeter) {
            box.getSegment(0f, visibleEnd - perimeter, outline, false)
        }
    }

    override fun drawGlyph(canvas: Canvas, paint: Paint) {
        val boxSave = canvas.save()
        // Keep the same square and corner radii at both mirrored endpoints.
        canvas.translate((24f - 3f - 17.15f) * leftAmount, 0f)
        canvas.drawPath(outline, paint)
        canvas.restoreToCount(boxSave)

        val arrowSave = canvas.save()
        canvas.rotate(-90f * leftAmount, 12f, 12f)
        canvas.drawPath(arrow, paint)
        canvas.restoreToCount(arrowSave)
    }
}
