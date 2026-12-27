package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.display.SlotGeometry
import io.github.lujinxin.nextep.display.SlotTaskCoordinator
import io.github.lujinxin.nextep.display.VirtualDisplayFactory
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.task.TaskRepository
import io.github.lujinxin.nextep.workspace.ControlAreaVideoGeometry
import io.github.lujinxin.nextep.workspace.WorkspaceControlMetrics
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** An independent display for one explicitly selected main-window task. */
internal class ControlAreaAppView(
    context: Context,
    private val coordinator: () -> SlotTaskCoordinator?,
    private val prepareTransition: (ControlAreaAppTransition.Request) -> ControlAreaAppTransition?,
    private val onInputRegionChanged: () -> Unit,
) : FrameLayout(context), TextureView.SurfaceTextureListener {
    private data class PendingCapture(
        val task: TaskRepository.TaskSnapshot,
        val geometry: SlotGeometry,
    )

    private data class Session(
        var task: TaskRepository.TaskSnapshot,
        val display: VirtualDisplay,
        val displayId: Int,
        val geometry: SlotGeometry,
        val mainRotation: Int,
        var recoveryUntil: Long = SystemClock.uptimeMillis() + 2_500L,
        var recoveryAttempted: Boolean = false,
    )

    private val tasks = TaskRepository(context)
    private val factory = VirtualDisplayFactory(context)
    private val input = ControlAreaAppInput(context)
    private val handler = Handler(Looper.getMainLooper())
    private var session: Session? = null
    private var pendingCapture: PendingCapture? = null
    private var transition: ControlAreaAppTransition? = null
    private var output: Surface? = null
    private var workspaceVisible = false
    private var locked = false
    private var pageActive = false
    private var canCapture = false
    private var showedInputError = false
    private var cleanupAttempts = 0
    private var letterboxBounds: Rect? = null
    private var appPlacement: ControlAreaVideoGeometry.Placement? = null
    private val pictureBounds = Rect()
    private val gameBackdrop = WorkspaceSceneBackdrop(this)
    private var glassReadInFlight = false
    private var glassReadAt = 0L
    private var unavailableGlassSurface: Surface? = null

    private val texture = TextureView(context).apply {
        setOpaque(false)
        surfaceTextureListener = this@ControlAreaAppView
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnTouchListener { _, event -> forwardTouch(event) }
    }
    private val hint = TextView(context).apply {
        textSize = 13f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), dp(6))
    }
    private val capture = actionButton(R.string.control_app_capture) { captureApp() }
    private val emptyPage = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(hint)
        addView(capture)
    }
    private val returnButton = actionButton(R.string.control_app_return, overPicture = true) {
        animateReturn()
    }
    private val backgroundButton = actionButton(R.string.control_app_background, overPicture = true) {
        returnApp(foreground = false, failureMessage = R.string.control_app_background_failed)
    }
    private val menuItems = listOf(returnButton, backgroundButton)
    private val menu = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(4), dp(2), dp(4), dp(2))
        isClickable = true
        menuItems.forEachIndexed { index, button ->
            addView(button, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = dp(4)
            })
        }
        visibility = GONE
    }
    private val menuButton = VideoGlassButton(context, VideoGlassButton.Icon.MORE).apply {
        setGlassBackdrop(gameBackdrop)
        setOnClickListener {
            session?.recoveryUntil = 0L
            menu.visibility = if (menu.visibility == VISIBLE) GONE else VISIBLE
            post { readGameBackdrop(force = true) }
        }
    }
    private val pagingHandle = View(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        background = GradientDrawable().apply {
            cornerRadius = dp(2).toFloat()
            setColor(Color.argb(180, 255, 255, 255))
        }
    }

    private val captureTimeout = Runnable {
        if (pendingCapture != null) {
            clearPendingCapture()
            showMessage(R.string.control_app_open_failed)
        }
    }
    private val reconcileSession = Runnable { reconcileEmptyDisplay() }
    private val retryParking = Runnable {
        if (!workspaceVisible && session != null) returnApp(foreground = false)
    }

    init {
        // A second finger touching the menu during app interaction belongs to the original stream.
        setMotionEventSplittingEnabled(false)
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(emptyPage, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(pagingHandle, LayoutParams(dp(28), dp(3), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(7)
        })
        val menuTop = dp(WorkspaceControlMetrics.STATUS_HEIGHT_DP + 6)
        addView(menuButton, LayoutParams(dp(MENU_BUTTON_SIZE_DP), dp(MENU_BUTTON_SIZE_DP), Gravity.TOP or Gravity.RIGHT).apply {
            topMargin = menuTop
            rightMargin = dp(6)
        })
        addView(menu, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.RIGHT).apply {
            topMargin = menuTop
            rightMargin = dp(MENU_BUTTON_SIZE_DP + 10)
        })
        updateLabels(null)
        render()
    }

    fun taskId(): Int? = session?.task?.taskId

    fun isTransitionRunning(): Boolean = transition != null

    fun onTaskEnteredSlot(taskId: Int) {
        transition?.onTaskEnteredSlot(taskId)
    }

    fun isAppVisible(): Boolean = session != null && workspaceVisible && !locked && pageActive

    fun setPanelRotation(rotationDegrees: Float) {
        // On the left control panel the logical right edge is at the system status bar.
        val inset = if (rotationDegrees < 0f) WorkspaceControlMetrics.STATUS_HEIGHT_DP else 0
        val buttonParams = menuButton.layoutParams as LayoutParams
        val buttonMargin = dp(inset + 6)
        if (buttonParams.rightMargin == buttonMargin) return
        buttonParams.rightMargin = buttonMargin
        menuButton.layoutParams = buttonParams
        val menuParams = menu.layoutParams as LayoutParams
        menuParams.rightMargin = dp(inset + MENU_BUTTON_SIZE_DP + 10)
        menu.layoutParams = menuParams
    }

    fun setPageActive(active: Boolean) {
        if (pageActive == active) return
        pageActive = active
        if (!active) {
            session?.recoveryUntil = 0L
            transition?.cancel()
            clearGameBackdrop()
            input.cancel()
            clearPendingCapture()
            menu.visibility = GONE
        } else {
            onTasksChanged()
        }
        render()
        onInputRegionChanged()
    }

    fun setWorkspaceState(visible: Boolean, locked: Boolean) {
        if (workspaceVisible == visible && this.locked == locked) return
        workspaceVisible = visible
        this.locked = locked
        handler.removeCallbacks(retryParking)
        cleanupAttempts = 0
        if (!visible || locked) {
            session?.recoveryUntil = 0L
            transition?.cancel()
            input.cancel()
            clearPendingCapture()
            menu.visibility = GONE
        }
        if (!visible) returnApp(foreground = false)
        else if (locked) disconnectOutput()
        else {
            connectOutput()
            onTasksChanged()
        }
        render()
        onInputRegionChanged()
    }

    fun onTasksChanged() {
        val current = session
        if (current == null) {
            if (pageActive) updateLabels(coordinator()?.controlAreaAppCandidate())
            return
        }
        val displayTasks = tasks.queryRunningTasks(letterboxDisplayId = current.displayId).getOrNull()
            ?.filter { it.displayId == current.displayId } ?: return
        if (displayTasks.isEmpty()) {
            if (!handler.hasCallbacks(reconcileSession)) {
                val migrating = SystemClock.uptimeMillis() <= current.recoveryUntil
                handler.postDelayed(reconcileSession, if (migrating) 650L else 300L)
            }
            return
        }
        handler.removeCallbacks(reconcileSession)
        // A configuration relaunch may replace the task ID. Keep the original main
        // layout and only adopt a replacement from our own display, app and user.
        if (displayTasks.none { it.taskId == current.task.taskId }) {
            displayTasks.firstOrNull { it.sameBaseApp(current.task) }?.let { replacement ->
                current.task = current.task.copy(taskId = replacement.taskId, token = replacement.token)
            }
        }
        val top = displayTasks.firstOrNull { it.visible != false } ?: displayTasks.first()
        val bounds = top.letterboxBounds?.takeIf {
            !it.isEmpty && it.left >= 0 && it.top >= 0 &&
                it.right <= current.geometry.width && it.bottom <= current.geometry.height
        }
        if (letterboxBounds == bounds) return
        letterboxBounds = bounds
        input.cancel()
        updateAppPlacement(current.geometry, texture.width, texture.height)
    }

    private fun reconcileEmptyDisplay() {
        val current = session ?: return
        if (!isAppDisplayEmpty(current)) {
            onTasksChanged()
            return
        }
        // A disappearing task during migration can leave a short gap before its
        // replacement appears. Never reopen an app after a normal exit later on.
        if (!current.recoveryAttempted && SystemClock.uptimeMillis() <= current.recoveryUntil && isAppVisible()) {
            current.recoveryAttempted = true
            current.recoveryUntil = 0L
            val result = coordinator()?.recoverControlAreaApp(current.task, current.displayId)
            if (result?.isSuccess == true) {
                handler.postDelayed(reconcileSession, 1_500L)
                return
            }
            result?.exceptionOrNull()?.let { NeXtepLog.warn("control_app", "App recovery failed", it) }
        }
        if (current.recoveryAttempted && isAppVisible()) showMessage(R.string.control_app_open_failed)
        returnApp(foreground = false)
    }

    override fun onDetachedFromWindow() {
        setWorkspaceState(visible = false, locked = false)
        super.onDetachedFromWindow()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (session != null) connectOutput()
        else if (pendingCapture != null) post {
            // TextureView can report availability during dispatchDraw. Add previews afterwards.
            if (texture.surfaceTexture === surface) mountApp(surface)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        val current = session ?: return
        input.cancel()
        updateOutputGeometry(surface, current.geometry, width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        // Once promoted, the return preview is independent of the old display.
        if (session != null || pendingCapture != null) transition?.cancel()
        input.cancel()
        disconnectOutput()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (session != null && texture.surfaceTexture === surface) {
            output?.let { transition?.onAppFrame(it) }
        }
        readGameBackdrop()
    }

    private fun readGameBackdrop(force: Boolean = false) {
        val current = session ?: return
        val source = output ?: return
        val placement = appPlacement ?: return
        if (transition != null || !isAppVisible() || !isHardwareAccelerated || glassReadInFlight ||
            source === unavailableGlassSurface || !source.isValid) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - glassReadAt < GAME_GLASS_FRAME_INTERVAL_MS) return

        val area = Rect(menuButton.left, menuButton.top, menuButton.right, menuButton.bottom)
        if (menu.visibility == VISIBLE) area.union(menu.left, menu.top, menu.right, menu.bottom)
        val inset = dp(32)
        area.inset(-inset, -inset)
        area.offset(-texture.left, -texture.top)
        if (!area.intersect(pictureBounds)) return
        val scale = placement.scale
        val crop = Rect(
            floor((area.left - placement.left) / scale).toInt(),
            floor((area.top - placement.top) / scale).toInt(),
            ceil((area.right - placement.left) / scale).toInt(),
            ceil((area.bottom - placement.top) / scale).toInt(),
        )
        if (!crop.intersect(0, 0, current.geometry.width, current.geometry.height)) return

        val viewWidth = crop.width() * scale
        val viewHeight = crop.height() * scale
        val downsample = minOf(0.60f, 420f / maxOf(viewWidth, viewHeight))
        val bitmap = Bitmap.createBitmap((viewWidth * downsample).roundToInt().coerceAtLeast(1),
            (viewHeight * downsample).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val placementInView = Matrix().apply {
            setScale(viewWidth / bitmap.width, viewHeight / bitmap.height)
            postTranslate(texture.left + placement.left + crop.left * scale,
                texture.top + placement.top + crop.top * scale)
        }
        glassReadInFlight = true
        glassReadAt = now
        runCatching {
            val request = PixelCopy.Request.Builder.ofSurface(source)
                .setSourceRect(crop)
                .setDestinationBitmap(bitmap)
                .build()
            // Read from the virtual display's own producer. The menu and other windows are never part of the source.
            PixelCopy.request(request, context.mainExecutor) { result ->
                glassReadInFlight = false
                if (output !== source || session !== current || appPlacement !== placement || !isAppVisible()) {
                    bitmap.recycle()
                } else if (result.status == PixelCopy.SUCCESS) {
                    gameBackdrop.publish(bitmap, placementInView, viewWidth, viewHeight)
                    invalidateGameGlass()
                } else {
                    bitmap.recycle()
                    if (result.status == PixelCopy.ERROR_SOURCE_INVALID) {
                        unavailableGlassSurface = source
                        clearGameBackdrop()
                    }
                }
            }
        }.onFailure {
            glassReadInFlight = false
            bitmap.recycle()
            unavailableGlassSurface = source
            clearGameBackdrop()
        }
    }

    private fun invalidateGameGlass() {
        menuButton.invalidate()
        if (menu.visibility == VISIBLE) menuItems.forEach { it.invalidate() }
    }

    private fun clearGameBackdrop() {
        gameBackdrop.clear()
        menuButton.releaseGlassBackdrop()
        menuItems.forEach { (it.background as? WorkspaceGlassDrawable)?.releaseScene() }
    }

    private fun displayGeometry(task: TaskRepository.TaskSnapshot): SlotGeometry {
        val metrics = resources.displayMetrics
        val bounds = task.bounds.takeUnless { it.isEmpty }
        val sourceWidth = bounds?.width() ?: metrics.widthPixels
        val sourceHeight = bounds?.height() ?: metrics.heightPixels
        val density = task.densityDpi.takeIf { it > 0 } ?: metrics.densityDpi
        if (sourceWidth <= sourceHeight) {
            // A portrait app needs its original layout width in dp. Only shrink the
            // finished image, otherwise Android letterboxes it inside a tiny landscape display.
            return SlotGeometry.forRecordedDisplay(sourceWidth, sourceHeight, density)
        }
        // Keep the landscape game's native short side and density while filling the panel.
        return SlotGeometry((sourceHeight.toFloat() * width / height).roundToInt(), sourceHeight, density)
    }

    private fun captureApp() {
        if (!workspaceVisible || locked || !pageActive || session != null || pendingCapture != null || transition != null) return
        if (width <= height || height <= 0) return
        val candidate = coordinator()?.controlAreaAppCandidate() ?: run {
            updateLabels(null)
            return
        }
        if (!input.isAvailable()) {
            showMessage(R.string.control_app_input_unavailable)
            return
        }
        val geometry = displayGeometry(candidate)
        // Keep the portrait texture itself centered and narrow so its touch target
        // and the return animation exclude the wallpaper on either side.
        val previewWidth = if (geometry.width <= geometry.height) {
            (geometry.width.toFloat() * height / geometry.height).roundToInt().coerceIn(1, width)
        } else LayoutParams.MATCH_PARENT
        val params = LayoutParams(previewWidth, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        // INVISIBLE retains the last buffer. Detach it before the next capture.
        if (texture.isAvailable) {
            removeView(texture)
            addView(texture, 0, params)
        } else {
            texture.layoutParams = params
        }
        pendingCapture = PendingCapture(candidate, geometry)
        render()
        handler.postDelayed(captureTimeout, 1_500L)
        texture.surfaceTexture?.let(::mountApp)
    }

    private fun mountApp(surfaceTexture: SurfaceTexture) {
        val capture = pendingCapture ?: return
        if (transition != null) return
        val preview = prepareTransition(ControlAreaAppTransition.Request(capture.task))
        if (preview == null) {
            moveToDisplay(capture, surfaceTexture)
            return
        }
        transition = preview
        render()
        preview.start(this, move = {
            if (pendingCapture === capture && texture.surfaceTexture === surfaceTexture) {
                moveToDisplay(capture, surfaceTexture)
            } else {
                preview.cancel()
            }
        }, onFinished = {
            transition = null
            render()
            readGameBackdrop(force = true)
        })
    }

    private fun moveToDisplay(capture: PendingCapture, surfaceTexture: SurfaceTexture) {
        val (task, geometry) = capture
        val taskCoordinator = coordinator()
        if (!workspaceVisible || locked || !pageActive || taskCoordinator == null ||
            taskCoordinator.controlAreaAppCandidate()?.taskId != task.taskId ||
            texture.width <= 0 || texture.height <= 0) {
            clearPendingCapture()
            showMessage(R.string.control_app_open_failed)
            return
        }
        updateOutputGeometry(surfaceTexture, geometry, texture.width, texture.height)
        val surface = Surface(surfaceTexture)
        val display = factory.createControlAreaApp(geometry, surface).getOrElse {
            surface.release()
            clearPendingCapture()
            showMessage(R.string.control_app_open_failed)
            return
        }
        output = surface
        val current = Session(task, display, display.display.displayId, geometry, this.display?.rotation ?: 0)
        session = current
        clearPendingCapture()
        showedInputError = false
        taskCoordinator.moveAppToControlArea(task, current.displayId, geometry)
            .onSuccess { onTasksChanged() }
            .onFailure {
                NeXtepLog.warn("control_app", "Unable to move app task to the control area", it)
                returnApp(foreground = true)
                showMessage(R.string.control_app_open_failed)
            }
        render()
        onInputRegionChanged()
    }

    private fun animateReturn() {
        val current = session ?: return
        if (!isAppVisible() || transition != null) return
        input.cancel()
        menu.visibility = GONE
        val frame = runCatching {
            val geometry = current.geometry
            if (geometry.width <= geometry.height) texture.getBitmap(geometry.width, geometry.height)
            else texture.bitmap
        }.getOrNull()
        val preview = frame?.let {
            prepareTransition(ControlAreaAppTransition.Request(current.task, it, current.mainRotation))
        }
        if (preview == null) {
            frame?.recycle()
            returnApp(foreground = true)
            return
        }
        transition = preview
        render()
        preview.start(this, move = {
            if (session === current && isAppVisible()) returnApp(foreground = true, preview = preview)
            else preview.cancel()
        }, onFinished = {
            transition = null
            if (pageActive && session == null) updateLabels(coordinator()?.controlAreaAppCandidate())
            render()
        })
    }

    private fun returnApp(
        foreground: Boolean,
        @StringRes failureMessage: Int? = if (foreground) R.string.control_app_return_failed else null,
        preview: ControlAreaAppTransition? = null,
    ) {
        val current = session ?: return
        if (transition !== preview) transition?.cancel()
        input.cancel()
        menu.visibility = GONE
        val result = coordinator()?.returnControlAreaApp(current.task, current.displayId, foreground)
            ?: Result.failure(IllegalStateException("Task coordinator unavailable"))
        if (result.isSuccess || isAppDisplayEmpty(current)) {
            handler.removeCallbacks(reconcileSession)
            handler.removeCallbacks(retryParking)
            disconnectOutput()
            session = null
            letterboxBounds = null
            appPlacement = null
            pictureBounds.setEmpty()
            texture.clipBounds = null
            runCatching { current.display.release() }
                .onFailure { NeXtepLog.warn("control_app", "Unable to release app display", it) }
            if (pageActive) updateLabels(coordinator()?.controlAreaAppCandidate())
        }
        result.onFailure {
            preview?.cancel()
            NeXtepLog.warn("control_app", "Unable to return app task", it)
            failureMessage?.let(::showMessage)
            if (!workspaceVisible && session != null) {
                disconnectOutput()
                if (cleanupAttempts++ < 3) handler.postDelayed(retryParking, 450L)
            }
        }
        render()
        onInputRegionChanged()
    }

    private fun isAppDisplayEmpty(current: Session): Boolean =
        tasks.queryRunningTasks().getOrNull()?.none { it.displayId == current.displayId } == true

    private fun connectOutput() {
        val current = session ?: return
        val surfaceTexture = texture.surfaceTexture ?: return
        if (!workspaceVisible || locked || output != null) return
        updateOutputGeometry(surfaceTexture, current.geometry, texture.width, texture.height)
        val replacement = Surface(surfaceTexture)
        runCatching { current.display.setSurface(replacement) }
            .onSuccess { output = replacement }
            .onFailure {
                replacement.release()
                NeXtepLog.warn("control_app", "Unable to connect app output", it)
            }
    }

    private fun disconnectOutput() {
        val surface = output ?: return
        output = null
        unavailableGlassSurface = null
        clearGameBackdrop()
        runCatching { session?.display?.setSurface(null) }
            .onFailure { NeXtepLog.warn("control_app", "Unable to disconnect app output", it) }
        surface.release()
    }

    private fun updateOutputGeometry(surface: SurfaceTexture, geometry: SlotGeometry, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        surface.setDefaultBufferSize(geometry.width, geometry.height)
        updateAppPlacement(geometry, width, height)
    }

    private fun updateAppPlacement(geometry: SlotGeometry, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        // Fit and crop the game picture like the video page. Areas outside the picture
        // stay transparent, revealing the shared wallpaper behind the control area.
        val source = letterboxBounds ?: Rect(0, 0, geometry.width, geometry.height)
        // A native-density display's rounded long side can otherwise leave a one-pixel seam.
        val roundingOnly = letterboxBounds == null &&
            kotlin.math.abs(source.width().toFloat() * height - width.toFloat() * source.height()) <= height
        val fit = ControlAreaVideoGeometry.place(source.width(), source.height(), width, height, fill = roundingOnly)
        val offsetX = fit.left - source.left * fit.scale
        val offsetY = fit.top - source.top * fit.scale
        val placement = ControlAreaVideoGeometry.Placement(fit.scale, offsetX, offsetY)
        if (placement != appPlacement) {
            appPlacement = placement
            clearGameBackdrop()
        }
        pictureBounds.set(
            ceil(fit.left).toInt(), ceil(fit.top).toInt(),
            floor(fit.left + source.width() * fit.scale).toInt(),
            floor(fit.top + source.height() * fit.scale).toInt(),
        )
        texture.clipBounds = pictureBounds
        texture.setTransform(Matrix().apply {
            setScale(geometry.width * fit.scale / width, geometry.height * fit.scale / height)
            postTranslate(offsetX, offsetY)
        })
    }

    private fun forwardTouch(event: MotionEvent): Boolean {
        val current = session ?: return false
        val placement = appPlacement ?: return false
        if (transition != null || !isAppVisible() || output == null || texture.width <= 0 || texture.height <= 0) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            menu.visibility = GONE
            // Only the handle and the space outside the picture are available for paging.
            // Keep the app's controls beside the handle and at the screen edges tappable.
            val handlePadding = dp(PAGE_HANDLE_TOUCH_PADDING_DP)
            val x = event.x + texture.left
            val y = event.y + texture.top
            val startsOnHandle = pagingHandle.visibility == VISIBLE &&
                x >= pagingHandle.left && x < pagingHandle.right &&
                y >= pagingHandle.top - handlePadding && y < pagingHandle.bottom + handlePadding
            if (startsOnHandle || !pictureBounds.contains(event.x.toInt(), event.y.toInt())) return false
            current.recoveryUntil = 0L
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        val forwarded = input.forward(event, current.displayId,
            1f / placement.scale, -placement.left / placement.scale, -placement.top / placement.scale)
        if (!forwarded && !showedInputError) {
            showedInputError = true
            showMessage(R.string.control_app_input_unavailable)
        }
        return true
    }

    private fun clearPendingCapture() {
        pendingCapture = null
        if (session == null) transition?.cancel()
        handler.removeCallbacks(captureTimeout)
        render()
    }

    private fun render() {
        val mounted = session != null
        texture.visibility = if (mounted || pendingCapture != null) VISIBLE else INVISIBLE
        emptyPage.visibility = if (mounted || transition != null) GONE else VISIBLE
        capture.isEnabled = !mounted && pendingCapture == null && canCapture
        val controlsVisibility = if (transition == null && isAppVisible()) VISIBLE else GONE
        menuButton.visibility = controlsVisibility
        pagingHandle.visibility = controlsVisibility
    }

    private fun updateLabels(candidate: TaskRepository.TaskSnapshot?) {
        capture.text = label(R.string.control_app_capture)
        returnButton.text = label(R.string.control_app_return)
        backgroundButton.text = label(R.string.control_app_background)
        menuButton.contentDescription = label(R.string.control_app_menu)
        hint.text = if (candidate == null) label(R.string.control_app_waiting) else {
            val name = candidate.component.packageName
            val appLabel = runCatching {
                val info = context.packageManager.getApplicationInfo(name, PackageManager.ApplicationInfoFlags.of(0L))
                context.packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(name)
            AppLanguage.string(context, R.string.control_app_current, appLabel)
        }
        canCapture = candidate != null
        capture.isEnabled = canCapture && pendingCapture == null
    }

    private fun actionButton(
        @StringRes title: Int,
        overPicture: Boolean = false,
        action: () -> Unit,
    ) = TextView(context).apply {
        text = label(title)
        textSize = if (overPicture) 11f else 12f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        val horizontalPadding = dp(if (overPicture) 8 else 10)
        setPadding(horizontalPadding, 0, horizontalPadding, 0)
        // TextView bounds are also the glass bounds, so stretching would clip the outline.
        val wallpaper = if (overPicture) null else WorkspaceGlassWallpaper(this)
        background = WorkspaceGlassDrawable(
            resources.displayMetrics.density, wallpaper = wallpaper, animateGeometry = false,
        ).also { if (overPicture) it.setScene(gameBackdrop.sourceFor(this)) }
        minHeight = dp(if (overPicture) 30 else 34)
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun showMessage(@StringRes message: Int) {
        Toast.makeText(context, label(message), Toast.LENGTH_SHORT).show()
    }

    private fun label(@StringRes id: Int): String = AppLanguage.string(context, id)

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).roundToInt()

    private companion object {
        const val GAME_GLASS_FRAME_INTERVAL_MS = 50L
        const val MENU_BUTTON_SIZE_DP = 48
        const val PAGE_HANDLE_TOUCH_PADDING_DP = 4
    }
}
