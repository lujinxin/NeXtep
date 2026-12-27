package io.github.lujinxin.nextep.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import io.github.lujinxin.nextep.config.WorkspaceConfigContract
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.WorkspaceTransitionSpec

/** Own previews only for the exchange: animate both frames, cover the display
 * move, then hand off to the live buffers. Cancellation releases every frame. */
internal class WorkspaceSwapAnimator(private val context: Context) {
    private var overlay: SwapPreviewView? = null
    private var animator: ValueAnimator? = null
    private var completion: (() -> Unit)? = null
    private var generation = 0

    val isRunning: Boolean get() = overlay != null

    fun animate(
        source: Bitmap?, target: Bitmap?,
        start: RectF, sourceBounds: RectF, targetBounds: RectF,
        host: FrameLayout,
        backdrop: Drawable?,
        durationMs: Int,
        returningHome: Boolean,
        move: () -> Boolean,
        isLiveReady: () -> Boolean,
        onFinished: () -> Unit,
    ) {
        cancel()
        if (!host.isAttachedToWindow || !host.isHardwareAccelerated || source == null || start.isEmpty ||
            sourceBounds.isEmpty || targetBounds.isEmpty
        ) {
            source?.recycle()
            if (target !== source) target?.recycle()
            try { move() } finally { onFinished() }
            return
        }
        val token = ++generation
        // In portrait, move under the full-size app preview first. As the preview
        // shrinks the actual launcher page is revealed. A landscape move can rotate
        // the host, so finish that animation in its original axes before moving.
        val revealHome = returningHome && host.height > host.width
        val preview = SwapPreviewView(context, source, target, start, sourceBounds, targetBounds, backdrop, revealHome)
        // Reuse the non-touchable full-display content panel. Creating and
        // removing another system window can disturb HOME visibility on exchange.
        val added = runCatching {
            host.addView(preview, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ))
        }.onFailure {
            NeXtepLog.warn("workspace_swap", "Preview host unavailable", it)
        }.isSuccess
        if (!added) {
            preview.release()
            try { move() } finally { onFinished() }
            return
        }
        overlay = preview
        completion = onFinished
        fun moveAfterPreview(onReady: () -> Unit) {
            afterFrame(preview, token) {
                val moved = runCatching(move).onFailure {
                    NeXtepLog.warn("workspace_swap", "Exchange callback failed", it)
                }.getOrDefault(false)
                if (generation != token) return@afterFrame
                if (!moved) {
                    cancel()
                    return@afterFrame
                }
                val delay = if (returningHome && !revealHome) HOME_HANDOFF_DELAY_MS else MIN_HANDOFF_DELAY_MS
                awaitLiveFrame(preview, token, SystemClock.uptimeMillis(), delay, isLiveReady, onReady)
            }
        }
        val motion = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = WorkspaceConfigContract.normalizeSwapAnimationDurationMs(durationMs).toLong()
            interpolator = PathInterpolator(0.22f, 0f, 0.12f, 1f)
            addUpdateListener {
                preview.progress = it.animatedValue as Float
                preview.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (generation != token) return
                    animator = null
                    preview.progress = 1f
                    if (revealHome) afterFrame(preview, token) { this@WorkspaceSwapAnimator.cancel() }
                    else moveAfterPreview { this@WorkspaceSwapAnimator.cancel() }
                }
            })
        }
        animator = motion
        if (revealHome) moveAfterPreview { motion.start() } else motion.start()
    }

    private fun afterFrame(preview: SwapPreviewView, token: Int, action: () -> Unit) {
        // Commit the covering frame before a synchronous Binder move can block relayout.
        preview.viewTreeObserver.registerFrameCommitCallback {
            preview.post { if (generation == token) action() }
        }
        preview.invalidate()
    }

    private fun awaitLiveFrame(
        preview: SwapPreviewView,
        token: Int,
        movedAt: Long,
        minimumDelayMs: Long,
        isLiveReady: () -> Boolean,
        onReady: () -> Unit,
    ) {
        if (generation != token) return
        val elapsed = SystemClock.uptimeMillis() - movedAt
        val ready = elapsed >= minimumDelayMs && runCatching(isLiveReady).getOrDefault(false)
        if (ready || elapsed >= MAX_HANDOFF_DELAY_MS) {
            if (!ready) NeXtepLog.warn("workspace_swap", "Live frame handoff timed out")
            preview.postOnAnimation {
                if (generation == token) onReady()
            }
        } else {
            preview.postOnAnimation { awaitLiveFrame(preview, token, movedAt, minimumDelayMs, isLiveReady, onReady) }
        }
    }

    fun cancel() {
        generation += 1
        animator?.cancel()
        animator = null
        val previous = overlay
        val finished = completion
        overlay = null
        completion = null
        if (previous != null) {
            runCatching { (previous.parent as? FrameLayout)?.removeView(previous) }
            previous.release()
        }
        finished?.invoke()
    }

    private companion object {
        const val MIN_HANDOFF_DELAY_MS = 80L
        // HOME's wallpaper zoom can continue after the task has resumed.
        const val HOME_HANDOFF_DELAY_MS = WorkspaceTransitionSpec.DURATION_MS + MIN_HANDOFF_DELAY_MS
        const val MAX_HANDOFF_DELAY_MS = 600L
    }
}

private class SwapPreviewView(
    context: Context,
    private val source: Bitmap,
    private val target: Bitmap?,
    private val start: RectF,
    private val sourceBounds: RectF,
    private val targetBounds: RectF,
    private val backdrop: Drawable?,
    revealHome: Boolean,
) : View(context) {
    var progress = 0f
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val destination = RectF()
    private val fitted = RectF()
    private val sourceRect = Rect()
    private val backdropClip = Path().apply {
        // A pre-moved app already has a live slot. Mask it until the preview lands.
        addRect(if (revealHome) targetBounds else sourceBounds, Path.Direction.CW)
        if (target != null) addRect(targetBounds, Path.Direction.CW)
    }
    private var released = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    override fun onDraw(canvas: Canvas) {
        if (released) return
        // Erase the stationary originals only inside the participating windows.
        // Other slots and the control area remain visible throughout the exchange.
        val save = canvas.save()
        canvas.clipPath(backdropClip)
        canvas.drawColor(Color.BLACK)
        backdrop?.setBounds(0, 0, width, height)
        backdrop?.draw(canvas)
        canvas.restoreToCount(save)

        if (target != null) drawFrame(canvas, target, targetBounds, sourceBounds)
        drawFrame(canvas, source, start, targetBounds)
    }

    private fun drawFrame(canvas: Canvas, bitmap: Bitmap, from: RectF, to: RectF) {
        fun interpolate(a: Float, b: Float) = a + (b - a) * progress
        destination.set(interpolate(from.left, to.left), interpolate(from.top, to.top),
            interpolate(from.right, to.right), interpolate(from.bottom, to.bottom))
        val save = canvas.save()
        // Match the live task and TextureView edges at both ends of the handoff.
        canvas.clipRect(destination)
        canvas.drawRect(destination, backgroundPaint)
        // Preserve the app's proportions when navigation insets or rotated
        // panel bounds introduce small differences between the two rectangles.
        val scale = minOf(destination.width() / bitmap.width, destination.height() / bitmap.height)
        val halfWidth = bitmap.width * scale / 2f
        val halfHeight = bitmap.height * scale / 2f
        fitted.set(destination.centerX() - halfWidth, destination.centerY() - halfHeight,
            destination.centerX() + halfWidth, destination.centerY() + halfHeight)
        sourceRect.set(0, 0, bitmap.width, bitmap.height)
        canvas.drawBitmap(bitmap, sourceRect, fitted, bitmapPaint)
        canvas.restoreToCount(save)
    }

    fun release() {
        if (released) return
        released = true
        source.recycle()
        if (target !== source) target?.recycle()
    }
}
