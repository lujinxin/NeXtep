package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.workspace.WorkspaceControlMetrics
import kotlin.math.abs
import kotlin.math.roundToInt

/** A fixed system media slider alongside the scrollable app mixer. */
internal class AppVolumeView(context: Context) : FrameLayout(context) {
    private val controller by lazy { AppVolumeController.get(context) }
    private val cards = linkedMapOf<AppVolumeController.Key, VolumeCard>()
    private var selected = false
    private var workspaceVisible = false
    private var observer: ((AppVolumeController.Snapshot) -> Unit)? = null
    private var lightBackdrop = false
    private var touchActive = false
    private var refreshPending = false
    private val systemIcon = volumeIcon { controller.toggleSystemMute() }.apply {
        isEnabled = false
    }
    private val systemSlider = VerticalVolumeSlider(context,
        onStarted = { controller.beginSystemAdjustment() },
        onChanged = { controller.setSystemVolume(it) },
        onFinished = { controller.endSystemAdjustment() },
    ).apply { bind(AppLanguage.string(context, R.string.control_volume_system), 0, false) }
    private val systemCard = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(4), 0, 0)
        addView(systemSlider, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(systemIcon, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(ICON_SIZE_DP + 8)))
    }
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, 0)
    }
    private val scroll = object : HorizontalScrollView(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var previousX = 0f

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = event.x
                downY = event.y
                previousX = event.x
            }
            val handled = super.dispatchTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_MOVE && cards.values.none { it.tracking }) {
                val direction = if (event.x < previousX) 1 else -1
                if (abs(event.x - downX) > touchSlop && abs(event.x - downX) > abs(event.y - downY) &&
                    !canScrollHorizontally(direction)) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                previousX = event.x
            }
            return handled
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_MOVE && abs(event.y - downY) > abs(event.x - downX)) return false
            return super.onInterceptTouchEvent(event)
        }
    }.apply {
        visibility = GONE
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        setOnScrollChangeListener { _, x, _, _, _ ->
            // Scroll moves each visible lens over a different part of the wallpaper.
            for (card in cards.values) {
                if (card.left < x + width && card.right > x) card.invalidateGlass()
            }
        }
    }
    // Measure the mixer as one group. Only the apps scroll when it runs out of room.
    private val mixer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        addView(systemCard, LinearLayout.LayoutParams(dp(CARD_WIDTH_DP), LayoutParams.MATCH_PARENT))
        addView(scroll, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }

    init {
        addView(mixer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL).apply {
            leftMargin = dp(8)
            rightMargin = dp(8)
            topMargin = dp(WorkspaceControlMetrics.STATUS_HEIGHT_DP + 6)
            bottomMargin = dp(WorkspaceControlMetrics.APP_ICON_BOTTOM_INSET_DP)
        })
    }

    fun setWorkspaceVisible(visible: Boolean) {
        if (workspaceVisible == visible) return
        workspaceVisible = visible
        updateObservation()
    }

    fun setPageActive(active: Boolean) {
        if (selected == active) return
        selected = active
        updateObservation()
    }

    fun setBackdropLight(light: Boolean) {
        lightBackdrop = light
        systemSlider.setBackdropLight(light)
        cards.values.forEach { it.setBackdropLight(light) }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateObservation()
    }

    override fun onDetachedFromWindow() {
        stopObservation()
        super.onDetachedFromWindow()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> touchActive = handled
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchActive = false
                // Request a snapshot after the last write instead of replaying an earlier slider value.
                if (refreshPending && observer != null) controller.refreshNow()
                refreshPending = false
            }
        }
        return handled
    }

    fun canScrollHorizontallyAt(x: Float, y: Float, direction: Int): Boolean {
        val bounds = Rect()
        scroll.getHitRect(bounds)
        bounds.offset(mixer.left, mixer.top)
        return scroll.visibility == VISIBLE && bounds.contains(x.toInt(), y.toInt()) && scroll.canScrollHorizontally(direction)
    }

    private fun updateObservation() {
        val active = selected && workspaceVisible && isAttachedToWindow
        if (active && observer == null) {
            if (systemIcon.drawable == null) {
                val manager = context.packageManager
                val icon = runCatching { manager.getApplicationIcon("com.android.settings") }
                    .recoverCatching { manager.getActivityIcon(Intent(Settings.ACTION_SETTINGS)) }.getOrNull()
                if (icon != null) systemIcon.setImageDrawable(icon)
                else systemIcon.setImageResource(android.R.drawable.ic_menu_preferences)
            }
            // A posted callback from a previous visit must not re-enable old controls.
            val listener = object : (AppVolumeController.Snapshot) -> Unit {
                override fun invoke(snapshot: AppVolumeController.Snapshot) {
                    if (observer === this) render(snapshot)
                }
            }
            observer = listener
            controller.observe(listener)
        } else if (!active) stopObservation()
    }

    private fun stopObservation() {
        val listener = observer ?: return
        observer = null
        touchActive = false
        refreshPending = false
        cancelPendingInputEvents()
        systemSlider.deactivate()
        systemIcon.isEnabled = false
        cards.values.forEach { it.deactivate() }
        controller.removeObserver(listener)
    }

    private fun render(snapshot: AppVolumeController.Snapshot) {
        // The whole mixer is centered. Even adding an unrelated player would move
        // the icon or slider under a finger, including during horizontal scrolling.
        if (touchActive) {
            refreshPending = true
            return
        }
        val systemVolume = snapshot.systemVolume
        val label = AppLanguage.string(context, R.string.control_volume_system)
        systemIcon.bindMuteAction(label, systemVolume?.muted == true, systemVolume?.adjustable == true)
        systemSlider.bind(label, systemVolume?.percent ?: 0, systemVolume?.adjustable == true,
            accessibilityStep = systemVolume?.step ?: 5)
        if (!snapshot.available || snapshot.entries.isEmpty()) {
            cards.clear()
            row.removeAllViews()
            scroll.visibility = GONE
            return
        }
        scroll.visibility = VISIBLE
        val keys = snapshot.entries.mapTo(mutableSetOf()) { it.key }
        cards.keys.filter { it !in keys }.forEach { key -> cards.remove(key)?.let(row::removeView) }
        snapshot.entries.forEachIndexed { index, entry ->
            val card = cards.getOrPut(entry.key) { VolumeCard(context, entry.key) }
            // A new player belongs next to its app, even when other apps are already visible.
            if (row.getChildAt(index) !== card) {
                if (card.parent === row) row.removeView(card)
                row.addView(card, index, LinearLayout.LayoutParams(dp(CARD_WIDTH_DP), LayoutParams.MATCH_PARENT))
            }
            card.bind(entry)
        }
    }

    private fun volumeIcon(toggle: () -> Unit) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        val inset = dp((CARD_WIDTH_DP - ICON_SIZE_DP) / 2)
        setPadding(inset, dp(4), inset, dp(4))
        isClickable = true
        isFocusable = true
        setOnClickListener { if (isEnabled && isAttachedToWindow && observer != null) toggle() }
    }

    private fun ImageView.bindMuteAction(label: String, muted: Boolean, adjustable: Boolean) {
        isEnabled = adjustable
        alpha = if (adjustable) 1f else 0.45f
        contentDescription = AppLanguage.string(context,
            if (muted) R.string.control_volume_unmute else R.string.control_volume_mute, label)
    }

    private inner class VolumeCard(context: Context, key: AppVolumeController.Key) : LinearLayout(context) {
        private val slider = VerticalVolumeSlider(context,
            onStarted = { controller.beginAdjustment(key) }, onChanged = { controller.setVolume(key, it) },
            onFinished = { controller.endAdjustment(key) })
        private val appIcon = volumeIcon { controller.toggleMute(key) }
        private var sourceIcon: Drawable? = null
        val tracking: Boolean get() = slider.tracking

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            slider.setBackdropLight(lightBackdrop)
            addView(slider, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            addView(appIcon, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(ICON_SIZE_DP + 8)))
        }

        fun bind(entry: AppVolumeController.Entry) {
            val label = entry.playerNumber?.let {
                AppLanguage.string(context, R.string.control_volume_player, entry.label, it)
            } ?: entry.label
            val description = if (entry.playerNumber == null) R.string.control_volume_app else R.string.control_volume_relative
            val warning = if (entry.warning) AppLanguage.string(context, R.string.control_volume_unconfirmed) else null
            val limited = if (entry.limited && entry.controllable)
                AppLanguage.string(context, R.string.control_volume_limited) else null
            slider.bind(AppLanguage.string(context, description, label), entry.volume, entry.controllable,
                playerNumber = entry.playerNumber, warning = warning, limited = limited)
            if (appIcon.drawable == null || sourceIcon !== entry.icon) {
                sourceIcon = entry.icon
                // Drawables have one callback, so each player card needs its own instance.
                val icon = entry.icon?.let { it.constantState?.newDrawable(resources)?.mutate() ?: it }
                if (icon != null) appIcon.setImageDrawable(icon)
                else appIcon.setImageResource(android.R.drawable.sym_def_app_icon)
            }
            appIcon.bindMuteAction(label, entry.volume == 0, entry.controllable)
            appIcon.stateDescription = warning ?: limited
        }

        fun deactivate() {
            slider.deactivate()
            appIcon.isEnabled = false
        }

        fun setBackdropLight(light: Boolean) = slider.setBackdropLight(light)

        fun invalidateGlass() = slider.invalidate()
    }

    private class VerticalVolumeSlider(context: Context,
        private val onStarted: () -> Unit,
        private val onChanged: (Int) -> Unit, private val onFinished: () -> Unit) : View(context) {
        private val track = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val density = resources.displayMetrics.density
        private val glass = AppVolumeGlass(this)
        private var lightBackdrop = false
        private var value = 100
        private var playerNumber: Int? = null
        private var warning: String? = null
        private var limited: String? = null
        private var accessibilityStep = 5
        private var pointerId = MotionEvent.INVALID_POINTER_ID
        private var downX = 0f
        private var downY = 0f
        private var dragging = false
        val tracking: Boolean get() = pointerId != MotionEvent.INVALID_POINTER_ID

        init {
            isClickable = true
            isFocusable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        fun bind(label: CharSequence, percent: Int, enabled: Boolean, accessibilityStep: Int = 5,
            playerNumber: Int? = null, warning: String? = null, limited: String? = null) {
            isEnabled = enabled
            contentDescription = label
            value = percent
            this.accessibilityStep = accessibilityStep
            this.playerNumber = playerNumber
            this.warning = warning
            this.limited = limited
            updateState()
        }

        fun deactivate() {
            finishTouch()
            isEnabled = false
        }

        fun setBackdropLight(light: Boolean) {
            if (lightBackdrop == light) return
            lightBackdrop = light
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val half = ICON_SIZE_DP * density / 2f
            val inset = minOf(0.8f * density, h / 2f)
            track.set(w / 2f - half, inset, w / 2f + half, h - inset)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (track.isEmpty) return
            paint.color = if (lightBackdrop) Color.rgb(19, 27, 40) else 0xFFF5FBFF.toInt()
            glass.draw(canvas, track, value, paint.color, isEnabled)
            paint.setShadowLayer(density, 0f, 0.4f * density,
                if (lightBackdrop) Color.argb(90, 255, 255, 255) else Color.argb(155, 0, 0, 0))
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 10f * resources.displayMetrics.scaledDensity
            val label = when {
                !isEnabled -> "—"
                limited != null -> "$value%*"
                else -> "$value%"
            }
            val textWidth = paint.measureText(label)
            if (textWidth > track.width() - 4f * density) {
                paint.textSize *= (track.width() - 4f * density) / textWidth
            }
            canvas.drawText(label, track.centerX(), track.centerY() - (paint.ascent() + paint.descent()) / 2f, paint)
            // Leave both the percentage and any profile badge on the app icon unobstructed.
            val radius = minOf(8f * density, (track.height() - paint.fontSpacing) / 4f - 2f * density)
            if (radius > 0f) {
                val offset = radius + 2f * density
                playerNumber?.let { drawBadge(canvas, it.toString(), track.bottom - offset, radius, Color.rgb(210, 231, 255)) }
                if (warning != null) drawBadge(canvas, "!", track.top + offset, radius, Color.rgb(255, 193, 72))
            }
        }

        private fun drawBadge(canvas: Canvas, text: String, y: Float, radius: Float, color: Int) {
            badge.color = color
            canvas.drawCircle(track.centerX(), y, radius, badge)
            badge.color = Color.rgb(19, 27, 40)
            badge.textSize = radius * 1.35f
            badge.textSize *= minOf(1f, radius * 1.7f / badge.measureText(text))
            canvas.drawText(text, track.centerX(), y - (badge.ascent() + badge.descent()) / 2f, badge)
        }

        override fun onDetachedFromWindow() {
            if (tracking) finishTouch()
            glass.clear()
            super.onDetachedFromWindow()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pointerId = event.getPointerId(0)
                    downX = event.x
                    downY = event.y
                    dragging = false
                    onStarted()
                    glass.setPressed(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val index = event.findPointerIndex(pointerId)
                    if (index < 0) return true
                    val dx = abs(event.getX(index) - downX)
                    val dy = abs(event.getY(index) - downY)
                    if (!dragging && dy > touchSlop && dy > dx) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        invalidate()
                    }
                    if (dragging) updateFromY(event.getY(index))
                }
                MotionEvent.ACTION_UP -> {
                    val index = event.findPointerIndex(pointerId)
                    if (index >= 0 && (dragging || abs(event.getX(index) - downX) <= touchSlop &&
                            abs(event.getY(index) - downY) <= touchSlop)) {
                        // Tapping the warning must not turn a muted player up to near maximum.
                        if (!dragging && warning != null && downY <= track.top + 20f * density) {
                            performClick()
                        } else if (dragging || playerNumber == null || downY < track.bottom - 19f * density ||
                            abs(downX - track.centerX()) > 9f * density) {
                            // The number identifies the player. A tap on it must not change the level.
                            updateFromY(event.getY(index))
                            super.performClick()
                        }
                    }
                    finishTouch()
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == pointerId) finishTouch()
                }
                MotionEvent.ACTION_CANCEL -> finishTouch()
            }
            return true
        }

        override fun performClick(): Boolean {
            if (isEnabled && warning != null) onChanged(value)
            super.performClick()
            return true
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = android.widget.SeekBar::class.java.name
            info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
                0f, 100f, value.toFloat())
            if (isEnabled) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
                if (warning != null) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,
                        AppLanguage.string(context, R.string.control_volume_retry)))
                }
                if (value < 100) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                if (value > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (!isEnabled) return super.performAccessibilityAction(action, arguments)
            when (action) {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                    if (arguments == null || !arguments.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)) return false
                    change(arguments.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE).roundToInt())
                }
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> change(value + accessibilityStep)
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> change(value - accessibilityStep)
                else -> return super.performAccessibilityAction(action, arguments)
            }
            return true
        }

        private fun updateFromY(y: Float) {
            if (track.height() > 0) change(((track.bottom - y) / track.height() * 100f).roundToInt())
        }

        private fun change(percent: Int) {
            val next = percent.coerceIn(0, 100)
            if (value == next) return
            value = next
            updateState()
            onChanged(next)
        }

        private fun updateState() {
            val level = if (isEnabled) "$value%" else AppLanguage.string(context, R.string.control_volume_player_unavailable)
            stateDescription = (warning ?: limited)?.let { "$level, $it" } ?: level
            invalidate()
        }

        private fun finishTouch() {
            if (!tracking) return
            pointerId = MotionEvent.INVALID_POINTER_ID
            dragging = false
            parent?.requestDisallowInterceptTouchEvent(false)
            glass.setPressed(false)
            onFinished()
        }

    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val ICON_SIZE_DP = 32
        const val CARD_WIDTH_DP = 48
    }
}
