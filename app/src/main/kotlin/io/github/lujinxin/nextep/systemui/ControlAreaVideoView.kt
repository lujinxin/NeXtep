package io.github.lujinxin.nextep.systemui

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.ControlAreaVideoContract
import io.github.lujinxin.nextep.workspace.ControlAreaVideoButtonBounds
import io.github.lujinxin.nextep.workspace.ControlAreaVideoGeometry
import io.github.lujinxin.nextep.workspace.ControlAreaVideoState
import io.github.lujinxin.nextep.workspace.WorkspaceControlMetrics
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** A persistent rendering host. Switching pages never destroys or hides this SurfaceView. */
internal class ControlAreaVideoView(
    context: Context,
    private val onStateChanged: (ControlAreaVideoState) -> Unit,
    private val onReleaseRequested: () -> Unit,
    private val canAutomaticallyCapture: () -> Boolean = { true },
) : FrameLayout(context), SurfaceHolder.Callback {
    private var session: IBinder = Binder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var state = ControlAreaVideoState()
    private var workspaceVisible = false
    private var locked = false
    private var captureRequested = false
    private var surfaceReady = false
    private var receiverRegistered = false
    private var releaseToken: IBinder? = null
    private var releaseConfirmed = false
    private var remoteMayOwnSource = false
    private var surfaceParent: SurfaceControl? = null
    private var hostSurface: SurfaceControl? = null
    private var hostGeometrySupported = true
    private var panelRotation = 0f
    private var fillViewport = false
    private var sizingSourceId = 0L
    private var pageActive = false
    private var nativeInputAvailable = false
    private var controlsVisible = false
    private var controlsReveal = 0f
    private val controlsFade = ValueAnimator.ofFloat(0f, 1f).apply {
        interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
        addUpdateListener { applyControlsReveal(it.animatedValue as Float) }
    }
    private val capturePolicy = ControlAreaVideoCapturePolicy()
    private var automaticCaptureEnabled = false
    private var automaticCaptureScheduled = false
    private var automaticCaptureAt = 0L
    private var automaticCaptureSourceId = 0L
    private val automaticCapture = object : Runnable {
        override fun run() {
            automaticCaptureScheduled = false
            if (!canAutomaticallyCapture()) {
                scheduleAutomaticCapture()
                return
            }
            requestCapture(automatic = true)
        }
    }
    private val hideControls = Runnable { setControlsVisible(false) }
    private val controlTapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapUp(event: MotionEvent) = performClick()
    })
    private val pageCrop = Rect()
    private val videoScene = WorkspaceSceneBackdrop(this)
    private val videoBackdrop = ControlAreaVideoBackdrop(videoScene, ::invalidateVideoGlass, ::releaseVideoGlass)
    private val surfaceMatrixMethod by lazy {
        SurfaceControl.Transaction::class.java.getMethod("setMatrix", SurfaceControl::class.java,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
    }
    private val surfaceView = SurfaceView(context).apply {
        // The host stays behind its own window so the entry/release controls remain visible.
        holder.setFormat(PixelFormat.TRANSLUCENT)
        holder.addCallback(this@ControlAreaVideoView)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val titleView = TextView(context).apply {
        textSize = 16f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
    }
    private val hintView = TextView(context).apply {
        textSize = 12f
        setTextColor(Color.rgb(212, 222, 232))
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(3), dp(16), dp(6))
    }
    private val captureButton = actionButton().apply {
        setOnClickListener { captureVideo() }
    }
    private val playbackButton = VideoGlassButton(context, VideoGlassButton.Icon.PAUSE).apply {
        setOnClickListener { changePlayback() }
    }
    private val previousButton = VideoGlassButton(context, VideoGlassButton.Icon.PREVIOUS).apply {
        setOnClickListener { skipPlayback(previous = true) }
    }
    private val nextButton = VideoGlassButton(context, VideoGlassButton.Icon.NEXT).apply {
        setOnClickListener { skipPlayback(previous = false) }
    }
    private val sizingButton = VideoGlassButton(context, VideoGlassButton.Icon.FILL).apply {
        setOnClickListener {
            if (!canShowControls()) return@setOnClickListener
            fillViewport = !fillViewport
            renderState()
            refreshHost()
            scheduleControlsHide()
        }
    }
    private val releaseButton = VideoGlassButton(context, VideoGlassButton.Icon.RETURN).apply {
        setOnClickListener { releaseVideo() }
    }
    private val closeButton = VideoGlassButton(context, VideoGlassButton.Icon.CLOSE).apply {
        setOnClickListener { closeVideo() }
    }
    private val returnToAppButton = VideoGlassButton(context, VideoGlassButton.Icon.OPEN_PLAYER).apply {
        setOnClickListener {
            if (canShowControls() && state.canReturnToApp) {
                runCatching {
                    ControlAreaVideoContract.sendCommand(context, session,
                        ControlAreaVideoContract.COMMAND_FULLSCREEN, state.sourceId)
                    setControlsVisible(false)
                }.onFailure { NeXtepLog.warn("control_video", "Return to player request failed", it) }
            }
        }
    }
    private val leftButtons = listOf(sizingButton, returnToAppButton)
    private val rightButtons = listOf(releaseButton, closeButton)
    private val playbackButtons = listOf(previousButton, playbackButton, nextButton)
    private val overlayButtons = leftButtons + rightButtons + playbackButtons
    private val controlsButton = VideoGlassButton(context, VideoGlassButton.Icon.MORE).apply {
        setOnClickListener { setControlsVisible(true) }
    }
    private val progressControls = ControlAreaVideoProgressView(context,
        onSeek = { target, position ->
            if (canShowControls() && target.session == session && target.sourceId == state.sourceId &&
                target.mediaSessionToken == state.mediaSessionToken) {
                runCatching {
                    ControlAreaVideoContract.sendCommand(context, session, ControlAreaVideoContract.COMMAND_SEEK,
                        target.sourceId, position, target.mediaSessionToken, target.durationMs, target.mediaId)
                }.onFailure { NeXtepLog.warn("control_video", "Video seek request failed", it) }
            }
        },
        onTrackingChanged = { tracking ->
            mainHandler.removeCallbacks(hideControls)
            if (!tracking && canShowControls() && controlsVisible) {
                scheduleControlsHide()
                // Finish the gesture before changing provider or removing this child.
                post { renderState() }
            }
        },
    )
    private val emptyContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(hintView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(captureButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)))
    }
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val next = runCatching { ControlAreaVideoContract.readState(context, intent) }.getOrNull() ?: return
            if (next.session != session) return
            if (next.releaseToken != null) releaseToken = next.releaseToken
            // Keep the user's sizing choice through rotation and temporary ID 0
            // replies. A genuinely new native window starts with the full picture.
            if (next.sourceId > 0L && sizingSourceId != next.sourceId) {
                sizingSourceId = next.sourceId
                if (fillViewport) {
                    fillViewport = false
                    refreshHost()
                }
            }
            // A retained session can still receive a capture reply after hide/lock/release.
            // Only a capture requested during the current visible lifecycle may enter video.
            state = when {
                !workspaceVisible || locked -> next.copy(
                    embedded = false, floatingPipBounds = null, floatingPipLayer = null,
                )
                !captureRequested -> next.copy(embedded = false)
                else -> next
            }
            renderState()
            onStateChanged(state)
            scheduleAutomaticCapture()
        }
    }

    init {
        clipChildren = true
        clipToPadding = true
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(emptyContent, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        for (button in overlayButtons + controlsButton) {
            button.setGlassBackdrop(videoScene)
            addView(button, LayoutParams(dp(48), dp(48)))
        }
        progressControls.setGlassBackdrop(videoScene)
        addView(progressControls, LayoutParams(LayoutParams.MATCH_PARENT, dp(36)))
        renderState()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (measuredWidth <= 0 || measuredHeight <= 0) return
        val viewport = ControlAreaVideoGeometry.viewport(measuredWidth, measuredHeight, panelRotation,
            ControlAreaVideoGeometry.Clip(0, 0, measuredWidth, measuredHeight))
        val availableWidth = (viewport.width - dp(16)).coerceAtLeast(1)
        if (playbackButton.visibility == VISIBLE) {
            val cornerButtonCount = (leftButtons + rightButtons).count { it.visibility == VISIBLE }
            val buttonSize = minOf(dp(48), ((availableWidth - dp(8)) /
                maxOf(cornerButtonCount, playbackButtons.size)).coerceAtLeast(1))
            val buttonSpec = MeasureSpec.makeMeasureSpec(buttonSize, MeasureSpec.EXACTLY)
            for (button in overlayButtons) {
                if (button.visibility == VISIBLE) button.measure(buttonSpec, buttonSpec)
            }
        }
        if (progressControls.visibility != GONE) {
            progressControls.measure(MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(minOf(dp(36), viewport.height), MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateVideoGlassSource()
        val viewport = videoViewport() ?: return
        val rowTop = dp(WorkspaceControlMetrics.STATUS_HEIGHT_DP - 4).toFloat()
        val margin = dp(8).toFloat()
        val bottomMargin = dp(6).toFloat()
        if (controlsButton.visibility == VISIBLE) {
            layoutUpright(controlsButton, viewport.width - margin - controlsButton.measuredWidth / 2f,
                rowTop + controlsButton.measuredHeight / 2f)
        }
        val cx = viewport.width / 2f
        var playbackBottom = viewport.height - bottomMargin
        if (progressControls.visibility == VISIBLE) {
            val halfProgress = progressControls.measuredHeight / 2f
            val cy = (playbackBottom - halfProgress).coerceAtLeast(halfProgress)
            layoutUpright(progressControls, cx, cy)
            playbackBottom = cy - halfProgress
        }
        if (playbackButton.visibility != VISIBLE) return

        val buttonSize = playbackButton.measuredWidth.toFloat()
        val halfButton = buttonSize / 2f
        val cornerY = rowTop + halfButton
        leftButtons.filter { it.visibility == VISIBLE }.forEachIndexed { index, button ->
            layoutUpright(button, margin + halfButton + index * buttonSize, cornerY)
        }
        rightButtons.asReversed().forEachIndexed { index, button ->
            layoutUpright(button, viewport.width - margin - halfButton - index * buttonSize, cornerY)
        }
        // Center the transport controls in display axes, leaving room for both the corners and timeline.
        val lastCenter = (playbackBottom - halfButton - dp(4)).coerceAtLeast(halfButton)
        val firstCenter = minOf(rowTop + buttonSize + halfButton + dp(4), lastCenter)
        val playbackY = (viewport.height / 2f).coerceIn(firstCenter, lastCenter)
        val spacing = minOf(viewport.width * 0.23f, dp(96).toFloat()).coerceAtLeast(buttonSize)
        playbackButtons.forEachIndexed { index, button ->
            layoutUpright(button, cx + (index - 1) * spacing, playbackY)
        }
    }

    private fun layoutUpright(view: View, cx: Float, cy: Float) {
        val localX = when {
            panelRotation > 0f -> cy
            panelRotation < 0f -> surfaceView.width - cy
            else -> cx
        }
        val localY = when {
            panelRotation > 0f -> surfaceView.height - cx
            panelRotation < 0f -> cx
            else -> cy
        }
        val x = (localX - view.measuredWidth / 2f).roundToInt()
        val y = (localY - view.measuredHeight / 2f).roundToInt()
        view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
        view.rotation = -panelRotation
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        runCatching {
            ControlAreaVideoContract.registerStateReceiver(context, stateReceiver, mainHandler)
            receiverRegistered = true
        }.onFailure { NeXtepLog.warn("control_video", "Unable to observe video host state", it) }
        renderState()
        post { publishHost() }
    }

    override fun onDetachedFromWindow() {
        workspaceVisible = false
        captureRequested = false
        cancelAutomaticCapture()
        capturePolicy.reset(clearManualReturn = true)
        setControlsVisible(false)
        publishHost(active = false)
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(stateReceiver) }
            receiverRegistered = false
        }
        destroyHostSurface()
        super.onDetachedFromWindow()
    }

    fun setWorkspaceState(visible: Boolean, isLocked: Boolean) {
        workspaceVisible = visible
        locked = isLocked
        if (!visible || isLocked) {
            cancelAutomaticCapture()
            capturePolicy.reset(clearManualReturn = !visible)
        }
        if (!visible || isLocked) {
            captureRequested = false
            state = state.copy(embedded = false, floatingPipBounds = null, floatingPipLayer = null)
        }
        renderState()
        onStateChanged(state)
        publishHost()
    }

    fun canCaptureVideo(): Boolean = state.available && !state.embedded &&
        ControlAreaVideoCapturePolicy.allowsCapture(state.reason) &&
        releaseToken != null && workspaceVisible && !locked && surfaceReady &&
        hostSurface?.isValid == true && hostGeometrySupported

    fun captureVideo() = requestCapture(automatic = false)

    fun setAutomaticCaptureEnabled(enabled: Boolean) {
        if (automaticCaptureEnabled == enabled) return
        automaticCaptureEnabled = enabled
        scheduleAutomaticCapture()
    }

    private fun requestCapture(automatic: Boolean) {
        if ((automatic && !automaticCaptureEnabled) || !canCaptureVideo()) return
        val sourceId = state.sourceId
        val now = SystemClock.uptimeMillis()
        capturePolicy.update(sourceId, state.available, state.embedded, state.reason, now)
        if (!capturePolicy.recordAttempt(sourceId, automatic, now)) {
            if (automatic) scheduleAutomaticCapture()
            return
        }
        cancelAutomaticCapture()
        captureRequested = true
        releaseConfirmed = false
        // Set before IPC: even a failed send may have reached the remote receiver.
        remoteMayOwnSource = true
        NeXtepLog.info("control_video", "Capture requested source=$sourceId automatic=$automatic " +
            "attempt=${capturePolicy.attemptCount}")
        runCatching {
            ControlAreaVideoContract.sendCommand(context, session, ControlAreaVideoContract.COMMAND_CAPTURE, sourceId)
        }.onFailure {
            captureRequested = false
            NeXtepLog.warn("control_video", "Video capture request failed", it)
        }
        // A failed send, a lost reply or a temporarily unready native window must not
        // consume the only attempt. A successful reply cancels this bounded watchdog.
        scheduleAutomaticCapture()
    }

    fun releaseVideo() {
        if (!state.embedded || !captureRequested || !workspaceVisible || locked) return
        capturePolicy.recordManualReturn(state.sourceId)
        cancelAutomaticCapture()
        NeXtepLog.info("control_video", "Native window requested source=${state.sourceId}")
        captureRequested = false
        setControlsVisible(false)
        runCatching {
            ControlAreaVideoContract.sendCommand(context, session, ControlAreaVideoContract.COMMAND_RELEASE)
        }.onFailure { NeXtepLog.warn("control_video", "Video release request failed", it) }
        onReleaseRequested()
    }

    fun openDockedPip(taskId: Int): Boolean {
        if (!workspaceVisible || locked || (!state.sourceIsPip && state.floatingPipBounds == null)) return false
        val opened = runCatching { ControlAreaVideoContract.openDockedPip(releaseToken, session, taskId) }
            .onFailure { NeXtepLog.warn("control_video", "Unable to open docked PiP from its app icon", it) }
            .getOrDefault(false)
        if (!opened) return false
        if (!state.embedded || !state.sourceIsPip) return true
        capturePolicy.recordManualReturn(state.sourceId)
        cancelAutomaticCapture()
        captureRequested = false
        remoteMayOwnSource = false
        state = state.copy(embedded = false)
        setControlsVisible(false)
        onStateChanged(state)
        return true
    }

    private fun changePlayback() {
        if (!canShowControls() || !state.canControlPlayback) return
        val command = when {
            state.playbackToggleOnly -> ControlAreaVideoContract.COMMAND_TOGGLE_PLAYBACK
            state.playing -> ControlAreaVideoContract.COMMAND_PAUSE
            else -> ControlAreaVideoContract.COMMAND_PLAY
        }
        runCatching {
            ControlAreaVideoContract.sendCommand(context, session, command, state.sourceId,
                mediaSessionToken = state.mediaSessionToken)
        }.onFailure { NeXtepLog.warn("control_video", "Video playback request failed", it) }
    }

    private fun skipPlayback(previous: Boolean) {
        val supported = if (previous) state.canSkipPrevious else state.canSkipNext
        if (!canShowControls() || !supported) return
        val command = if (previous) ControlAreaVideoContract.COMMAND_PREVIOUS else ControlAreaVideoContract.COMMAND_NEXT
        runCatching {
            ControlAreaVideoContract.sendCommand(context, session, command, state.sourceId,
                mediaSessionToken = state.mediaSessionToken)
        }.onFailure { NeXtepLog.warn("control_video", "Video episode change request failed", it) }
    }

    private fun closeVideo() {
        if (!canShowControls()) return
        runCatching {
            ControlAreaVideoContract.sendCommand(context, session, ControlAreaVideoContract.COMMAND_CLOSE, state.sourceId)
            capturePolicy.recordManualReturn(state.sourceId)
            cancelAutomaticCapture()
            setControlsVisible(false)
            // Keep the host until system_server confirms that the native source closed.
        }.onFailure { NeXtepLog.warn("control_video", "Video close request failed", it) }
    }

    private fun scheduleAutomaticCapture() {
        val now = SystemClock.uptimeMillis()
        capturePolicy.update(state.sourceId, state.available, state.embedded, state.reason, now)
        val delay = if (automaticCaptureEnabled && canCaptureVideo()) capturePolicy.nextAutomaticDelay(now) else null
        if (delay == null) {
            cancelAutomaticCapture()
            return
        }
        val nextAt = now + maxOf(delay, if (canAutomaticallyCapture()) 0L else 150L)
        // Repeated state/host publications must not keep postponing the same attempt.
        if (automaticCaptureScheduled && automaticCaptureSourceId == state.sourceId &&
            automaticCaptureAt <= nextAt) return
        cancelAutomaticCapture()
        automaticCaptureScheduled = true
        automaticCaptureAt = nextAt
        automaticCaptureSourceId = state.sourceId
        mainHandler.postAtTime(automaticCapture, nextAt)
    }

    private fun cancelAutomaticCapture() {
        mainHandler.removeCallbacks(automaticCapture)
        automaticCaptureScheduled = false
        automaticCaptureSourceId = 0L
    }

    fun setPageActive(active: Boolean) {
        if (pageActive == active) return
        pageActive = active
        if (!active) setControlsVisible(false) else renderState()
        refreshHost()
    }

    fun setNativeInputAvailable(available: Boolean) {
        if (nativeInputAvailable == available) return
        nativeInputAvailable = available
        refreshHost()
    }

    /** Internal insets use ViewRoot/window coordinates, as does getGlobalVisibleRect(). */
    fun subtractNativeInputRegion(region: Region) {
        if (!nativeInputAvailable || !state.nativeInput || !canShowControls() ||
            state.sourceWidth <= 0 || state.sourceHeight <= 0) return
        val viewport = videoViewport() ?: return
        val bounds = Rect()
        if (!surfaceView.getGlobalVisibleRect(bounds)) return
        val placement = ControlAreaVideoGeometry.place(state.sourceWidth, state.sourceHeight,
            viewport.width, viewport.height, fillViewport)
        val picture = Rect(
            bounds.left + ceil(placement.left.coerceAtLeast(0f)).toInt(),
            bounds.top + ceil(placement.top.coerceAtLeast(0f)).toInt(),
            bounds.left + floor((placement.left + state.sourceWidth * placement.scale)
                .coerceAtMost(viewport.width.toFloat())).toInt(),
            bounds.top + floor((placement.top + state.sourceHeight * placement.scale)
                .coerceAtMost(viewport.height.toFloat())).toInt(),
        )
        if (!picture.intersect(bounds)) return
        // The player keeps ownership only of its native close button. All other
        // video-area gestures stay with this pager; seeking uses our own slider.
        val nativeClose = nativeCloseInputBounds(bounds, viewport) ?: return
        val nativeRegion = Region(nativeClose)
        // Keep the native close hit target separate from the page indicator strip.
        val strip = ControlAreaVideoGeometry.viewport(surfaceView.width, surfaceView.height, panelRotation,
            ControlAreaVideoGeometry.Clip((surfaceView.width - dp(60)) / 2,
                (surfaceView.height - dp(24)).coerceAtLeast(0),
                (surfaceView.width + dp(60)) / 2, surfaceView.height)).clip
        nativeRegion.op(Rect(bounds.left + strip.left, bounds.top + strip.top,
            bounds.left + strip.right, bounds.top + strip.bottom), Region.Op.DIFFERENCE)
        val touchTargets = if (controlsVisible) overlayButtons + progressControls else listOf(controlsButton)
        for (control in touchTargets) {
            val controlBounds = Rect()
            if (control.visibility == VISIBLE && control.getGlobalVisibleRect(controlBounds)) {
                nativeRegion.op(controlBounds, Region.Op.DIFFERENCE)
            }
        }
        // Preserve just the native close target. The panel receives page swipes and
        // progress scrubs everywhere else in the video surface.
        region.op(nativeRegion, Region.Op.DIFFERENCE)
    }

    private fun nativeCloseInputBounds(surfaceBounds: Rect,
        viewport: ControlAreaVideoGeometry.Viewport): Rect? {
        val bounds = state.nativeCloseBounds ?: return null
        if (state.sourceWidth <= 0 || state.sourceHeight <= 0 || bounds.rootWidth <= 0 || bounds.rootHeight <= 0) return null
        val placement = ControlAreaVideoGeometry.place(state.sourceWidth, state.sourceHeight,
            viewport.width, viewport.height, fillViewport)
        val left = placement.left + bounds.left * state.sourceWidth.toFloat() / bounds.rootWidth * placement.scale
        val top = placement.top + bounds.top * state.sourceHeight.toFloat() / bounds.rootHeight * placement.scale
        val right = placement.left + (bounds.left + bounds.width) * state.sourceWidth.toFloat() /
            bounds.rootWidth * placement.scale
        val bottom = placement.top + (bounds.top + bounds.height) * state.sourceHeight.toFloat() /
            bounds.rootHeight * placement.scale
        val points = arrayOf(
            floatArrayOf(left, top), floatArrayOf(right, top),
            floatArrayOf(left, bottom), floatArrayOf(right, bottom),
        ).map { (x, y) ->
            when {
                panelRotation > 0f -> floatArrayOf(y, surfaceView.height - x)
                panelRotation < 0f -> floatArrayOf(surfaceView.width - y, x)
                else -> floatArrayOf(x, y)
            }
        }
        val target = Rect(
            surfaceBounds.left + floor(points.minOf { it[0] }).toInt(),
            surfaceBounds.top + floor(points.minOf { it[1] }).toInt(),
            surfaceBounds.left + ceil(points.maxOf { it[0] }).toInt(),
            surfaceBounds.top + ceil(points.maxOf { it[1] }).toInt(),
        )
        return target.takeIf { it.intersect(surfaceBounds) }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) mainHandler.removeCallbacks(hideControls)
        val handled = super.dispatchTouchEvent(event)
        if (controlsVisible && (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL)) scheduleControlsHide()
        return handled
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!canShowControls()) return super.onTouchEvent(event)
        // Only a tap reveals controls; paging, vertical drags and cancellation do not.
        controlTapDetector.onTouchEvent(event)
        return true
    }

    override fun performClick(): Boolean {
        if (!canShowControls()) return super.performClick()
        super.performClick()
        setControlsVisible(!controlsVisible)
        return true
    }

    private fun canShowControls() = state.embedded && captureRequested && workspaceVisible && !locked && pageActive

    private fun setControlsVisible(visible: Boolean) {
        val show = visible && canShowControls()
        val changed = controlsVisible != show
        controlsVisible = show
        mainHandler.removeCallbacks(hideControls)
        renderState(animateControls = changed)
        if (controlsVisible) scheduleControlsHide()
        refreshHost()
    }

    private fun scheduleControlsHide() {
        mainHandler.removeCallbacks(hideControls)
        if (progressControls.isTracking) return
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val timeout = accessibility?.getRecommendedTimeoutMillis(3_000, AccessibilityManager.FLAG_CONTENT_CONTROLS) ?: 3_000
        mainHandler.postDelayed(hideControls, timeout.toLong())
    }

    private fun updateControlsReveal(canShow: Boolean, animate: Boolean) {
        val target = if (controlsVisible) 1f else 0f
        if (!canShow || !isLaidOut || !isShown || !ValueAnimator.areAnimatorsEnabled()) {
            controlsFade.cancel()
            applyControlsReveal(target)
            return
        }
        if (animate) {
            controlsFade.cancel()
            if (controlsReveal != target) {
                // Retarget from the current frame if the user taps during the transition.
                val fullDuration = if (controlsVisible) 170f else 140f
                controlsFade.duration = (fullDuration * abs(target - controlsReveal)).roundToLong().coerceAtLeast(1L)
                controlsFade.setFloatValues(controlsReveal, target)
                controlsFade.start()
            }
        }
        applyControlsReveal(controlsReveal)
    }

    private fun applyControlsReveal(reveal: Float) {
        controlsReveal = reveal
        val canShow = canShowControls()
        // Keep fading controls laid out until their last frame. Input follows controlsVisible immediately.
        val showOverlay = canShow && (controlsVisible || reveal > 0f)
        for (button in overlayButtons) {
            val available = button !== returnToAppButton || state.canReturnToApp
            button.visibility = if (showOverlay && available) VISIBLE else GONE
            button.alpha = reveal * if (button.isEnabled) 1f else 0.4f
        }
        playbackButton.scaleX = 0.95f + 0.05f * reveal
        playbackButton.scaleY = playbackButton.scaleX
        progressControls.visibility = if (showOverlay && state.hasPlaybackProgress) VISIBLE else GONE
        progressControls.alpha = reveal

        controlsButton.visibility = if (canShow && (!controlsVisible || reveal < 1f)) VISIBLE else GONE
        controlsButton.alpha = 1f - reveal
        updateVideoGlassSource()
    }

    private fun updateVideoGlassSource() {
        val viewport = videoViewport()
        val layer = hostSurface
        if (!isAttachedToWindow || !isHardwareAccelerated || !surfaceReady || !canShowControls() ||
            state.sourceId == 0L || state.reason == "secure" || layer == null || !layer.isValid ||
            viewport == null || viewport.clip.isEmpty) {
            videoBackdrop.update(null)
            return
        }
        val clip = viewport.clip
        val picture = Rect(clip.left, clip.top, clip.right, clip.bottom)
        if (state.sourceWidth > 0 && state.sourceHeight > 0) {
            val placement = ControlAreaVideoGeometry.place(
                state.sourceWidth, state.sourceHeight, viewport.width, viewport.height, fillViewport,
            )
            // Crop to the same fitted picture as the video dock. Outside it the glass shows the actual wallpaper through.
            if (!picture.intersect(
                    ceil(placement.left).toInt(), ceil(placement.top).toInt(),
                    floor(placement.left + state.sourceWidth * placement.scale).toInt(),
                    floor(placement.top + state.sourceHeight * placement.scale).toInt(),
                )) {
                videoBackdrop.update(null)
                return
            }
        }
        videoBackdrop.update(
            ControlAreaVideoBackdrop.Source(
                layer, state.sourceId, picture, panelRotation,
                surfaceView.left, surfaceView.top, surfaceView.width, surfaceView.height, fillViewport,
            ),
            playing = state.playing,
            revision = state.positionUpdatedAt,
        )
    }

    private fun invalidateVideoGlass() {
        overlayButtons.forEach { if (it.visibility == VISIBLE) it.invalidate() }
        if (controlsButton.visibility == VISIBLE) controlsButton.invalidate()
        if (progressControls.visibility == VISIBLE) progressControls.invalidateGlassBackdrop()
    }

    private fun releaseVideoGlass() {
        overlayButtons.forEach { it.releaseGlassBackdrop() }
        controlsButton.releaseGlassBackdrop()
        progressControls.releaseGlassBackdrop()
    }

    /** Reconfigure after layout so the remote leash fits the current local viewport. */
    fun refreshHost() {
        post { publishHost() }
    }

    fun setPanelRotation(rotationDegrees: Float) {
        if (panelRotation == rotationDegrees) return
        panelRotation = rotationDegrees
        requestLayout()
        if (hostSurface != null && !updateHostGeometry()) publishHost(active = false)
        refreshHost()
    }

    fun setPageViewport(pageTranslationX: Float, viewportWidth: Int, viewportHeight: Int) {
        // This is deliberately local to the rotated panel subtree, not screen coordinates.
        val left = (-pageTranslationX).coerceIn(0f, viewportWidth.toFloat()).toInt()
        val right = (viewportWidth - pageTranslationX).coerceIn(0f, viewportWidth.toFloat()).toInt()
        pageCrop.set(left, 0, right.coerceAtLeast(left), viewportHeight.coerceAtLeast(0))
        clipBounds = pageCrop
        // Crop the owned container, not the framework SurfaceView control. This also
        // works on Android versions that do not clip SurfaceViews with parent Views.
        if (hostSurface != null && !updateHostGeometry()) publishHost(active = false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        refreshHost()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        publishHost()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        publishHost()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        captureRequested = false
        cancelAutomaticCapture()
        capturePolicy.reset(clearManualReturn = false)
        state = state.copy(embedded = false)
        setControlsVisible(false)
        onStateChanged(state)
        publishHost(active = false)
        destroyHostSurface()
    }

    private fun publishHost(active: Boolean = workspaceVisible && !locked) {
        val host = if (active && isAttachedToWindow && surfaceReady) {
            runCatching {
                val parent = SurfaceView::class.java.getMethod("getSurfaceControl")
                    .invoke(surfaceView) as? SurfaceControl
                if (parent?.isValid == true) ensureHostSurface(parent) else null
            }.onFailure { NeXtepLog.warn("control_video", "Surface host unavailable", it) }
                .getOrNull()?.takeIf { it.isValid }
        } else null
        val hostActive = active && host != null && surfaceView.width > 0 && surfaceView.height > 0
        val viewport = videoViewport()
        val publicationSession = session
        if (!hostActive && !releaseRemoteBeforeTeardown()) quarantineHostSurface()
        if (hostActive) releaseConfirmed = false
        runCatching {
            ControlAreaVideoContract.publishHost(
                context, publicationSession, host.takeIf { hostActive },
                viewport?.width ?: 0, viewport?.height ?: 0, hostActive, fillViewport,
                nativeInput = nativeInputAvailable && pageActive,
                controlsVisible = controlsVisible,
            )
        }.onFailure { NeXtepLog.warn("control_video", "Video host publication failed", it) }
        updateVideoGlassSource()
        if (hostActive) scheduleAutomaticCapture() else cancelAutomaticCapture()
    }

    private fun releaseRemoteBeforeTeardown(): Boolean {
        if (releaseConfirmed) return true
        if (hostSurface == null && !remoteMayOwnSource) return true
        val token = releaseToken ?: return !remoteMayOwnSource
        // ACK means the restoration transaction committed, not merely that IPC completed.
        val acknowledged = runCatching { ControlAreaVideoContract.releaseHostNow(token, session) }
            .onFailure { NeXtepLog.warn("control_video", "Immediate video restoration unavailable", it) }
            .getOrDefault(false)
        if (acknowledged) {
            releaseConfirmed = true
            remoteMayOwnSource = false
        }
        return acknowledged
    }

    private fun ensureHostSurface(parent: SurfaceControl): SurfaceControl? {
        val sameParent = surfaceParent?.let { previous ->
            previous === parent || (previous.isValid && runCatching {
                SurfaceControl::class.java.getMethod("isSameSurface", SurfaceControl::class.java)
                    .invoke(previous, parent) == true
            }.getOrDefault(false))
        } == true
        if (!sameParent || hostSurface?.isValid != true) {
            destroyHostSurface()
            val builder = SurfaceControl.Builder().setName("NeXtep-ControlAreaVideoHost").setParent(parent)
            builder.javaClass.getMethod("setContainerLayer").invoke(builder)
            hostSurface = builder.build()
            surfaceParent = parent
            hostGeometrySupported = true
        }
        surfaceParent = parent
        return hostSurface?.takeIf { updateHostGeometry() }
    }

    private fun videoViewport(): ControlAreaVideoGeometry.Viewport? {
        val width = surfaceView.width
        val height = surfaceView.height
        if (width <= 0 || height <= 0) return null
        return ControlAreaVideoGeometry.viewport(width, height, panelRotation,
            ControlAreaVideoGeometry.Clip(pageCrop.left, pageCrop.top, pageCrop.right, pageCrop.bottom))
    }

    private fun updateHostGeometry(): Boolean {
        val host = hostSurface?.takeIf { it.isValid } ?: return false
        if (!hostGeometrySupported) return false
        val viewport = videoViewport() ?: return false
        return runCatching {
            SurfaceControl.Transaction().use { transaction ->
                // Stay upright in the system display, independently of the fixed
                // panel's View rotation. The player supplies its native orientation.
                surfaceMatrixMethod.invoke(transaction, host,
                    viewport.inverseScaleX, 0f, 0f, viewport.inverseScaleY)
                transaction.setPosition(host, 0f, 0f)
                transaction.setCrop(host, Rect(viewport.clip.left, viewport.clip.top,
                    viewport.clip.right, viewport.clip.bottom))
                // Keep unused space transparent so the panel's existing frosted
                // wallpaper remains visible around the fitted native picture.
                transaction.setLayer(host, 1)
                transaction.setVisibility(host, !viewport.clip.isEmpty)
                // Submit the owned crop/matrix with the View hierarchy frame that
                // carries SurfaceView's translated position and transparent hole.
                if (rootSurfaceControl?.applyTransactionOnDraw(transaction) != true) transaction.apply()
                invalidate()
            }
        }.onFailure {
            hostGeometrySupported = false
            NeXtepLog.warn("control_video", "Video viewport transform unavailable", it)
        }.isSuccess
    }

    private fun destroyHostSurface() {
        val host = hostSurface
        if (host != null && !releaseRemoteBeforeTeardown()) {
            quarantineHostSurface()
            return
        }
        hostSurface = null
        surfaceParent = null
        if (host != null) {
            runCatching {
                if (host.isValid) SurfaceControl.Transaction().use { transaction ->
                    transaction.reparent(host, null).apply()
                }
            }.onFailure { NeXtepLog.warn("control_video", "Video host cleanup failed", it) }
            runCatching { host.release() }
        }
    }

    private fun quarantineHostSurface() {
        val host = hostSurface ?: return
        val oldSession = session
        val oldToken = releaseToken
        // Only detach our wrapper. The framework parent is never modified or released.
        runCatching {
            if (host.isValid) SurfaceControl.Transaction().use { transaction ->
                transaction.reparent(host, null).apply()
            }
        }.onFailure { NeXtepLog.warn("control_video", "Unable to isolate pending video host", it) }
        ControlAreaVideoHostQuarantine.retain(host, oldToken, oldSession)
        hostSurface = null
        surfaceParent = null
        // Old retries must not release a new capture on this retained View instance.
        session = Binder()
        releaseToken = null
        releaseConfirmed = false
        remoteMayOwnSource = false
        captureRequested = false
        cancelAutomaticCapture()
        capturePolicy.reset(clearManualReturn = false)
        state = ControlAreaVideoState()
        renderState()
        mainHandler.post { onStateChanged(state) }
    }

    private fun renderState(animateControls: Boolean = false) {
        titleView.text = AppLanguage.string(context, R.string.control_video_title)
        captureButton.text = AppLanguage.string(context, R.string.control_video_capture)
        releaseButton.contentDescription = AppLanguage.string(context, R.string.control_video_release)
        closeButton.contentDescription = AppLanguage.string(context, R.string.control_video_close)
        returnToAppButton.contentDescription = AppLanguage.string(context, R.string.control_video_return_to_app)
        returnToAppButton.tooltipText = returnToAppButton.contentDescription
        sizingButton.setIcon(if (fillViewport) VideoGlassButton.Icon.FIT else VideoGlassButton.Icon.FILL)
        sizingButton.contentDescription = AppLanguage.string(context,
            if (fillViewport) R.string.control_video_fit else R.string.control_video_fill)
        sizingButton.tooltipText = sizingButton.contentDescription
        playbackButton.setIcon(when {
            state.playbackToggleOnly -> VideoGlassButton.Icon.PLAY_PAUSE
            state.playing -> VideoGlassButton.Icon.PAUSE
            else -> VideoGlassButton.Icon.PLAY
        })
        playbackButton.contentDescription = AppLanguage.string(context, when {
            state.playbackToggleOnly -> R.string.control_video_toggle_playback
            state.playing -> R.string.media_pause
            else -> R.string.media_play
        })
        playbackButton.isEnabled = state.canControlPlayback
        previousButton.contentDescription = AppLanguage.string(context, R.string.control_video_previous)
        previousButton.tooltipText = previousButton.contentDescription
        previousButton.isEnabled = state.canSkipPrevious
        nextButton.contentDescription = AppLanguage.string(context, R.string.control_video_next)
        nextButton.tooltipText = nextButton.contentDescription
        nextButton.isEnabled = state.canSkipNext
        hintView.text = AppLanguage.string(context, when {
            state.reason == "secure" -> R.string.control_video_secure
            state.reason == "unsupported" -> R.string.control_video_unsupported
            state.reason == "no_source" -> R.string.control_video_unavailable
            state.available -> R.string.control_video_hint
            else -> R.string.control_video_waiting
        })
        // Keep the capture surface alive while letting the shared wallpaper show through when idle.
        surfaceView.alpha = if (state.embedded) 1f else 0f
        emptyContent.visibility = if (state.embedded) GONE else VISIBLE
        val canShow = canShowControls()
        if (!canShow) {
            controlsVisible = false
            mainHandler.removeCallbacks(hideControls)
        }
        for (button in overlayButtons) {
            val interactive = controlsVisible && (button !== returnToAppButton || state.canReturnToApp)
            button.isClickable = interactive
            button.isFocusable = interactive
            button.importantForAccessibility = if (interactive) IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        progressControls.bind(state)
        val showProgress = controlsVisible && state.hasPlaybackProgress
        progressControls.setControlsActive(showProgress)
        progressControls.importantForAccessibility = if (showProgress) IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        controlsButton.isClickable = canShow && !controlsVisible
        controlsButton.isFocusable = controlsButton.isClickable
        controlsButton.importantForAccessibility = if (controlsButton.isClickable) IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else IMPORTANT_FOR_ACCESSIBILITY_NO
        updateControlsReveal(canShow, animateControls)
        controlsButton.contentDescription = AppLanguage.string(context, R.string.control_video_show_controls)
        controlsButton.tooltipText = controlsButton.contentDescription
        // Recompute the window's touch hole after source geometry or control visibility changes.
        requestLayout()
        isClickable = canShow
        isFocusable = canShow
        contentDescription = if (canShow) AppLanguage.string(context,
            if (controlsVisible) R.string.control_video_hide_controls else R.string.control_video_show_controls) else null
        captureButton.visibility = if (state.available && ControlAreaVideoCapturePolicy.allowsCapture(state.reason)) VISIBLE else GONE
        captureButton.isEnabled = canCaptureVideo()
    }

    private fun actionButton() = TextView(context).apply {
        textSize = 12f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        background = WorkspaceGlassDrawable(resources.displayMetrics.density,
            wallpaper = WorkspaceGlassWallpaper(this), animateGeometry = false)
        isClickable = true
        isFocusable = true
        minHeight = dp(36)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

/** Preserve a borrowed-source ancestor until system_server acknowledges restoration. */
private object ControlAreaVideoHostQuarantine {
    private data class PendingHost(val surface: SurfaceControl, val token: IBinder?, val session: IBinder)
    private val retained = mutableListOf<PendingHost>()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NeXtep-VideoHostRestore").apply { isDaemon = true }
    }

    fun retain(surface: SurfaceControl, token: IBinder?, session: IBinder) {
        val pending = PendingHost(surface, token, session)
        synchronized(retained) { retained += pending }
        NeXtepLog.warn("control_video", "Video host retained while restoration awaits commit")
        worker.execute {
            repeat(3) { attempt ->
                if (attempt > 0) Thread.sleep(200L * attempt)
                val restored = runCatching {
                    ControlAreaVideoContract.releaseHostNow(pending.token, pending.session)
                }.onFailure { NeXtepLog.warn("control_video", "Deferred video restoration failed", it) }
                    .getOrDefault(false)
                if (restored) {
                    runCatching { pending.surface.release() }
                    synchronized(retained) { retained.remove(pending) }
                    return@execute
                }
            }
            // Keep the strong reference for the process lifetime. Releasing an ancestor
            // without a committed restoration could otherwise destroy the borrowed source.
            NeXtepLog.warn("control_video", "Video restoration remains unconfirmed; retaining isolated host")
        }
    }
}
