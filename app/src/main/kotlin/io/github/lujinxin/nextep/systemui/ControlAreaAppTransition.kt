package io.github.lujinxin.nextep.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Surface
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import io.github.lujinxin.nextep.task.TaskRepository
import io.github.lujinxin.nextep.workspace.ControlAreaVideoGeometry
import io.github.lujinxin.nextep.workspace.WorkspaceGeometry
import io.github.lujinxin.nextep.workspace.WorkspaceTransitionSpec
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** One task frame, drawn across the two existing windows in the phone's physical axes. */
internal class ControlAreaAppTransition(
    private val host: FrameLayout,
    private val mainGeometry: WorkspaceGeometry,
    private val frame: Bitmap,
    private val wallpaper: Drawable,
    private val returningTaskId: Int?,
    private val readMainFrame: (report: (Bitmap?) -> Unit) -> Unit,
    private val panelsReady: () -> Boolean,
) {
    data class Request(
        val task: TaskRepository.TaskSnapshot,
        val upperFrame: Bitmap? = null,
        val mainRotation: Int = 0,
    )

    private val returning = returningTaskId != null
    private val panel = mainGeometry.rotatedTo(0)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val image = RectF(-frame.width / 2f, -frame.height / 2f, frame.width / 2f, frame.height / 2f)
    // Only crop at the destination. Both directions start with the exact visible source.
    private val mainScale = ControlAreaVideoGeometry.place(
        frame.width, frame.height, mainGeometry.contentWidth, mainGeometry.contentHeight,
        fill = returning && mainGeometry.isLandscape,
    ).scale
    private val upperScale = ControlAreaVideoGeometry.place(
        frame.width, frame.height, panel.controlWidth, panel.controlHeight,
        fill = !returning && mainGeometry.isLandscape,
    ).scale
    private val mainWidth = minOf(image.width(), mainGeometry.contentWidth / mainScale)
    private val mainHeight = minOf(image.height(), mainGeometry.contentHeight / mainScale)
    private val upperWidth = minOf(image.width(), panel.controlWidth / upperScale)
    private val upperHeight = minOf(image.height(), panel.controlHeight / upperScale)
    private var progress = if (returning) 1f else 0f
    private var moved = false
    private var motionComplete = false
    private var finished = false
    private var animator: ValueAnimator? = null
    private var completion: (() -> Unit)? = null
    private var appOutput: Surface? = null
    private var sampling = false
    private var nextSampleAt = 0L
    private var goodSamples = 0
    private var homeCover = 1f

    // Like the two panel hosts, retain the last buffer during an intermediate WM resize.
    private val projectionGuard = ViewTreeObserver.OnPreDrawListener { !moved || finished || panelsReady() }

    private fun drawBackdrop(canvas: Canvas) {
        canvas.drawColor(Color.rgb(24, 29, 38))
        wallpaper.draw(canvas)
    }

    private val main = object : View(host.context) {
        override fun onDraw(canvas: Canvas) {
            if (finished) return
            canvas.translate(width / 2f, height / 2f)
            if (width > height) canvas.rotate(if (display?.rotation == Surface.ROTATION_270) 90f else -90f)
            canvas.translate(-panel.screenWidth / 2f, -panel.screenHeight / 2f)
            // Fade only the wallpaper. The travelling frame can still span both
            // windows when the real launcher page is ready underneath it.
            val opacity = if (returning) 1f - progress else homeCover
            if (opacity > 0f) {
                val save = canvas.save()
                canvas.clipRect(panel.contentLeft, panel.contentTop, panel.contentRight, panel.contentBottom)
                if (opacity < 1f) canvas.saveLayerAlpha(null, (opacity * 255).toInt())
                drawBackdrop(canvas)
                canvas.restoreToCount(save)
            }
            if (progress < 1f) drawTask(canvas)
        }
    }
    private val upper = object : View(host.context) {
        override fun onDraw(canvas: Canvas) {
            if (finished) return
            canvas.translate(-panel.controlLeft.toFloat(), -panel.controlTop.toFloat())
            // Never expose the TextureView's old buffer under the moving picture.
            drawBackdrop(canvas)
            if (progress > 0f) drawTask(canvas)
        }
    }

    private fun drawTask(canvas: Canvas) {
        fun lerp(from: Float, to: Float) = from + progress * (to - from)
        val angle = -mainGeometry.panelRotationDegrees * (1f - progress)
        val radians = Math.toRadians(angle.toDouble())
        val visibleWidth = lerp(mainWidth, upperWidth)
        val visibleHeight = lerp(mainHeight, upperHeight)
        val span = (abs(cos(radians)) * visibleWidth + abs(sin(radians)) * visibleHeight).toFloat()
        val scale = minOf(lerp(mainScale, upperScale), panel.controlWidth / span)
        val halfWidth = span * scale / 2f
        val x = lerp(panel.contentLeft + panel.contentWidth / 2f, panel.controlLeft + panel.controlWidth / 2f)
        val y = lerp(panel.contentTop + panel.contentHeight / 2f, panel.controlTop + panel.controlHeight / 2f)
        canvas.translate(x.coerceAtLeast(panel.controlLeft + halfWidth)
            .coerceAtMost(panel.controlLeft + panel.controlWidth - halfWidth), y)
        canvas.rotate(angle)
        canvas.scale(scale, scale)
        canvas.clipRect(-visibleWidth / 2f, -visibleHeight / 2f, visibleWidth / 2f, visibleHeight / 2f)
        canvas.drawBitmap(frame, null, image, paint)
    }

    fun start(page: FrameLayout, move: () -> Unit, onFinished: () -> Unit) {
        completion = onFinished
        wallpaper.setBounds(0, 0, panel.screenWidth, panel.screenHeight)
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        host.addView(main, FrameLayout.LayoutParams(match, match))
        page.addView(upper, FrameLayout.LayoutParams(match, match))
        host.viewTreeObserver.addOnPreDrawListener(projectionGuard)
        val motion = ValueAnimator.ofFloat(progress, if (returning) 0f else 1f).apply {
            duration = WorkspaceTransitionSpec.DURATION_MS
            interpolator = WorkspaceTransitionSpec.interpolator
            addUpdateListener {
                progress = it.animatedValue as Float
                main.invalidate()
                upper.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (finished) return
                    motionComplete = true
                    if (returning) moveUnderMainFrame(move)
                }
            })
        }
        animator = motion
        if (returning) motion.start() else moveUnderMainFrame(move)
    }

    private fun moveUnderMainFrame(move: () -> Unit) {
        // At either endpoint the main window is covered by a full-size task frame.
        // Moving up, resume HOME under that first frame while the preview travels.
        // Returning, wait for the last frame so the original page stays visible.
        val commit = Runnable {
            if (finished || moved) return@Runnable
            moved = true
            move()
            if (finished) return@Runnable
            if (!returning) animator?.start()
            awaitLayout(SystemClock.uptimeMillis(), 0L)
        }
        main.viewTreeObserver.registerFrameCommitCallback { host.post(commit) }
        host.postDelayed(commit, 100L)
        main.invalidate()
    }

    fun onAppFrame(source: Surface) {
        if (moved && !returning && !finished) appOutput = source
    }

    fun onTaskEnteredSlot(taskId: Int) {
        // Once this task has left display 0, the main-frame sampler can never
        // confirm its return. The slot animation now owns the visible handoff.
        if (moved && returningTaskId == taskId) cancel()
    }

    private fun sampleDestination(now: Long) {
        if (sampling || now < nextSampleAt) return
        val source = appOutput
        if (!returning && source?.isValid != true) return
        sampling = true
        nextSampleAt = now + 120L
        if (returning) {
            readMainFrame(::onSample)
            return
        }
        val bitmap = Bitmap.createBitmap(36, 20, Bitmap.Config.ARGB_8888)
        runCatching {
            val request = PixelCopy.Request.Builder.ofSurface(checkNotNull(source))
                .setDestinationBitmap(bitmap).build()
            PixelCopy.request(request, host.context.mainExecutor) { result ->
                if (result.status == PixelCopy.SUCCESS && appOutput === source) onSample(bitmap)
                else {
                    bitmap.recycle()
                    onSample(null)
                }
            }
        }.onFailure {
            bitmap.recycle()
            onSample(null)
        }
    }

    private fun onSample(bitmap: Bitmap?) {
        sampling = false
        try {
            if (finished) return
            // A buffer callback can be a black clear or a transparent SDK layer.
            goodSamples = if (bitmap != null && hasPicture(bitmap)) goodSamples + 1 else 0
        } finally {
            bitmap?.recycle()
        }
    }

    private fun awaitLayout(started: Long, stableSince: Long) {
        if (finished) return
        val now = SystemClock.uptimeMillis()
        val elapsed = now - started
        val expectedLandscape = returning && mainGeometry.isLandscape
        val rotating = (host.width > host.height) != expectedLandscape && elapsed < 950L
        val readySince = when {
            rotating || !panelsReady() -> 0L
            stableSince == 0L -> now
            else -> stableSince
        }
        if (!returning && homeCover > 0f && readySince != 0L && now > readySince) {
            // The first matching layout gets one frame to draw the fitted launcher.
            // Its reveal is independent of the longer game buffer checks below.
            homeCover = minOf(homeCover, (1f - (now - readySince) / 80f).coerceAtLeast(0f))
            main.invalidate()
        }
        val settled = readySince != 0L && now - readySince >= 180L
        if (!settled) goodSamples = 0
        else if (elapsed >= 320L && goodSamples < 2) sampleDestination(now)
        // Never strand the preview on protected, intentionally dark or failed output.
        if (motionComplete && (elapsed >= 2_500L || (settled && goodSamples >= 2))) {
            removeGuard()
            if (returning || homeCover > 0f) main.animate().alpha(0f).setDuration(140L).start()
            upper.animate().alpha(0f).setDuration(140L).withEndAction { cancel() }.start()
        } else if (!returning && homeCover > 0f) {
            host.postOnAnimation { awaitLayout(started, readySince) }
        } else {
            host.postDelayed({ awaitLayout(started, readySince) }, 40L)
        }
    }

    private fun removeGuard() {
        host.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(projectionGuard)
    }

    fun cancel() {
        if (finished) return
        finished = true
        removeGuard()
        animator?.cancel()
        main.animate().cancel()
        upper.animate().cancel()
        host.removeView(main)
        (upper.parent as? FrameLayout)?.removeView(upper)
        frame.recycle()
        completion?.invoke()
        completion = null
    }

    companion object {
        fun hasPicture(bitmap: Bitmap): Boolean {
            var lit = 0
            for (y in 0 until 10) for (x in 0 until 18) {
                val color = bitmap.getPixel((2 * x + 1) * bitmap.width / 36, (2 * y + 1) * bitmap.height / 20)
                if (Color.alpha(color) > 128 && maxOf(Color.red(color), Color.green(color), Color.blue(color)) > 20 &&
                    ++lit >= 18) return true
            }
            return false
        }
    }
}
