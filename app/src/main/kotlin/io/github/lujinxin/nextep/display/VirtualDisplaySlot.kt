package io.github.lujinxin.nextep.display

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.view.PixelCopy
import android.view.Surface
import android.view.TextureView
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.framework.UserTargetedActivityLauncher
import io.github.lujinxin.nextep.workspace.WorkspaceLayoutProfile

class VirtualDisplaySlot(
    context: Context,
    private val index: Int,
) : TextureView.SurfaceTextureListener {
    interface Listener {
        fun onDisplayReady(slotIndex: Int, displayId: Int)
        fun onDisplayReleased(slotIndex: Int, displayId: Int?, reason: String)
        fun onDisplayFailed(slotIndex: Int, message: String)
        fun onStaleOutput(slotIndex: Int, displayId: Int, taskId: Int)
    }

    val view = TaskSwitcherView(context, index)

    private val applicationContext = context.applicationContext ?: context
    private val factory = VirtualDisplayFactory(applicationContext)
    private var active = false
    private var suspended = false
    private var surface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputConnected = false
    private var activeGeometry: SlotGeometry? = null
    private var layoutProfile: WorkspaceLayoutProfile? = null
    private var pendingLaunch: Intent? = null
    private var freshSurfaceRequired = false
    private var surfaceGeneration = 1
    private var listener: Listener? = null
    private var ownerTaskId: Int? = null
    private var outputHasOwner = false
    private var needsFreshOutput = false
    private var previousTimestamp = 0L
    private var replacementStartFrame: Long? = null
    private var exchangeFrameCheck: ExchangeFrameCheck? = null
    private var frameEpoch = 0L
    private var checkingBuffer = false
    private var repairAttempts = 0
    private var waitingForLateFrame = false

    internal var contentFrameSequence = 0L
        private set

    // TextureView can report an update for a size change or a layer rebind. Check
    // the latched buffer after the draw, rather than counting that callback as a frame.
    private val confirmFrame = Runnable { confirmOwnerFrame() }
    private val verifyBuffer = Runnable { verifyOutputBuffer() }
    private val recoverOutput = Runnable {
        if (!active || suspended || !view.awaitingFrame || checkingBuffer || confirmOwnerFrame()) return@Runnable
        if (replacementStartFrame != null && outputConnected) {
            // Some producers do not timestamp buffers. A layer update alone can
            // also be a resize, so require an actual buffer from the new queue.
            verifyOutputBuffer()
        } else {
            repairOutput()
        }
    }
    private val bindOwner = Runnable {
        checkingBuffer = false
        if (!refreshOutput() && active && !suspended && view.awaitingFrame) {
            view.removeCallbacks(recoverOutput)
            view.postDelayed(recoverOutput, FIRST_FRAME_TIMEOUT_MS)
        }
    }

    init {
        view.textureView.surfaceTextureListener = this
    }

    fun setListener(listener: Listener) {
        this.listener = listener
    }

    fun displayId(): Int? = virtualDisplay?.display?.displayId

    fun geometry(): SlotGeometry? = activeGeometry

    fun setLayoutProfile(profile: WorkspaceLayoutProfile) {
        if (layoutProfile == profile) return
        layoutProfile = profile
        val texture = view.textureView.surfaceTexture
        if (texture != null) onSurfaceTextureSizeChanged(texture, view.textureView.width, view.textureView.height)
    }

    fun sourceBounds(): WorkspaceLayoutProfile.Source = checkNotNull(layoutProfile).source

    fun isSuspended(): Boolean = suspended

    internal fun showState(state: SlotState) {
        val taskId = (state as? SlotState.Occupied)?.taskId
        if (ownerTaskId != taskId) {
            // A -> B -> A can happen before the next vsync. The first A's
            // queue may already contain B, even if the pending bind was cancelled.
            if (taskId != null) {
                needsFreshOutput = outputHasOwner
                outputHasOwner = true
            }
            ownerTaskId = taskId
            watchOwnerFrame()
        }
        view.showState(state)
    }

    internal fun checkExchangeFrame(taskId: Int, previous: Bitmap, incoming: Bitmap) {
        if (ownerTaskId != taskId || !view.awaitingFrame || suspended) return
        runCatching {
            exchangeFrameCheck = ExchangeFrameCheck.create(previous, incoming)
            view.showIncomingFrame(incoming)
        }.onFailure { NeXtepLog.warn("virtual_display", "Preview unavailable slot=$index task=$taskId", it) }
    }

    private fun watchOwnerFrame() {
        cancelFrameCheck()
        if (ownerTaskId == null || !active || virtualDisplay == null) return
        view.awaitingFrame = true
        previousTimestamp = view.textureView.surfaceTexture?.timestamp ?: 0L
        if (suspended) return
        // Let the move return to Shell before connecting the new consumer. Until
        // then confirmOwnerFrame rejects all updates from the departing task.
        if (needsFreshOutput) view.postOnAnimation(bindOwner)
        view.postDelayed(recoverOutput, FIRST_FRAME_TIMEOUT_MS)
    }

    private fun cancelFrameCheck() {
        view.removeCallbacks(confirmFrame)
        view.removeCallbacks(recoverOutput)
        view.removeCallbacks(bindOwner)
        view.removeCallbacks(verifyBuffer)
        frameEpoch++
        checkingBuffer = false
        repairAttempts = 0
        waitingForLateFrame = false
        exchangeFrameCheck = null
        replacementStartFrame = null
        view.awaitingFrame = false
    }

    private fun confirmOwnerFrame(): Boolean {
        if (!active || suspended || !outputConnected || !view.awaitingFrame || needsFreshOutput) {
            return false
        }
        if (checkingBuffer) return true
        val timestamp = view.textureView.surfaceTexture?.timestamp ?: return false
        val latched = timestamp != 0L && timestamp != previousTimestamp
        if (!latched && (!waitingForLateFrame || replacementStartFrame == null)) return false
        if (latched && exchangeFrameCheck == null) {
            cancelFrameCheck()
        } else {
            checkingBuffer = true
            val delay = if (waitingForLateFrame) STALLED_RECHECK_MS else BUFFER_SETTLE_MS
            view.postDelayed(verifyBuffer, delay)
        }
        return true
    }

    private fun verifyOutputBuffer() {
        val source = surface
        if (!active || suspended || !view.awaitingFrame || !outputConnected || needsFreshOutput || source == null) return
        val epoch = frameEpoch
        val check = exchangeFrameCheck
        checkingBuffer = true
        val bitmap = if (check == null) Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            else Bitmap.createBitmap(ExchangeFrameCheck.WIDTH, ExchangeFrameCheck.HEIGHT, Bitmap.Config.ARGB_8888)
        fun complete(success: Boolean) {
            try {
                if (epoch != frameEpoch || surface !== source) return
                checkingBuffer = false
                val timestamp = view.textureView.surfaceTexture?.timestamp ?: 0L
                val latched = timestamp != 0L && timestamp != previousTimestamp
                // Some ROMs reject PixelCopy on virtual outputs. Only fall back
                // to the consumer when it latched a new buffer.
                val sampled = success || (latched && check != null &&
                    runCatching { view.textureView.getBitmap(bitmap) != null }.getOrDefault(false))
                val stale = sampled && check?.stillShowsDepartingApp(bitmap) == true
                val drawn = replacementStartFrame != contentFrameSequence
                if (!stale && (latched || (success && drawn))) {
                    cancelFrameCheck()
                } else {
                    if (stale && repairAttempts == 0) {
                        NeXtepLog.warn("virtual_display", "Previous app frame slot=$index task=$ownerTaskId")
                        val taskId = ownerTaskId
                        val displayId = displayId()
                        if (taskId != null && displayId != null) listener?.onStaleOutput(index, displayId, taskId)
                    }
                    repairOutput()
                }
            } finally {
                bitmap.recycle()
            }
        }
        runCatching {
            val request = PixelCopy.Request.Builder.ofSurface(source).setDestinationBitmap(bitmap).build()
            PixelCopy.request(request, view.context.mainExecutor) { complete(it.status == PixelCopy.SUCCESS) }
        }.onFailure { complete(false) }
    }

    private fun repairOutput() {
        view.removeCallbacks(recoverOutput)
        if (repairAttempts >= MAX_OUTPUT_REPAIRS) {
            if (!waitingForLateFrame) NeXtepLog.warn("virtual_display", "Output stalled slot=$index task=$ownerTaskId")
            waitingForLateFrame = true
            return
        }
        repairAttempts++
        // Give the Shell transition time to finish before asking for another
        // buffer. Once the retries are spent, only new frame events can recheck.
        checkingBuffer = true
        view.removeCallbacks(bindOwner)
        view.postDelayed(bindOwner, REBIND_DELAY_MS)
    }

    private fun refreshOutput(): Boolean {
        val display = virtualDisplay ?: return false
        val geometry = activeGeometry ?: return false
        if (!active || suspended || ownerTaskId == null || !view.awaitingFrame || !view.textureView.isAvailable) {
            return false
        }
        // Keep the virtual display and its tasks. Retire both the old queue and
        // the TextureView layer, which can otherwise retain the old app's image.
        return runCatching {
            replaceOutput(display, geometry)
            needsFreshOutput = false
            replacementStartFrame = contentFrameSequence
            view.removeCallbacks(recoverOutput)
            view.postDelayed(recoverOutput, FIRST_FRAME_TIMEOUT_MS)
        }.onFailure {
            NeXtepLog.warn("virtual_display", "Output repair failed slot=$index task=$ownerTaskId", it)
        }.isSuccess
    }

    private fun replaceOutput(display: VirtualDisplay, geometry: SlotGeometry) {
        val texture = SurfaceTexture(false)
        val replacement = try {
            texture.setDefaultBufferSize(geometry.width, geometry.height)
            Surface(texture)
        } catch (error: Throwable) {
            texture.release()
            throw error
        }
        val previous = surface
        try {
            display.setSurface(replacement)
            view.replaceTextureView(this, texture)
        } catch (error: Throwable) {
            runCatching { display.setSurface(previous) }.onFailure(error::addSuppressed)
            replacement.release()
            texture.release()
            throw error
        }
        surface = replacement
        previous?.release()
        outputConnected = true
        surfaceGeneration++
        previousTimestamp = 0L
        view.textureView.invalidate()
        NeXtepLog.info("virtual_display", "Rebound output slot=$index task=$ownerTaskId generation=$surfaceGeneration")
    }

    fun activate() {
        active = true
        val textureView = if (freshSurfaceRequired) {
            freshSurfaceRequired = false
            surfaceGeneration += 1
            view.replaceTextureView(this).also {
                NeXtepLog.info(
                    "virtual_display",
                    "Replaced TextureView slot=$index generation=$surfaceGeneration",
                )
            }
        } else {
            view.textureView
        }
        val texture = textureView.surfaceTexture
        if (textureView.isAvailable && texture != null) {
            createDisplay(texture, textureView.width, textureView.height)
        }
    }

    fun deactivate() {
        active = false
        suspended = false
        pendingLaunch = null
        releaseDisplay("workspace hidden")
        freshSurfaceRequired = true
    }

    fun setSuspended(value: Boolean) {
        if (value) {
            suspended = true
            watchOwnerFrame()
            // A null Surface turns the display off without removing its tasks/windows.
            // Keep our Surface alive so unlock can reconnect the same display.
            runCatching { updateOutputSurface(connected = false) }.onFailure {
                NeXtepLog.warn("virtual_display", "Unable to suspend output slot=$index", it)
            }
            return
        }
        if (!suspended) return
        if (!updateOutputSurface(connected = true)) return
        suspended = false
        if (view.awaitingFrame && !confirmOwnerFrame()) {
            if (needsFreshOutput) view.postOnAnimation(bindOwner)
            view.postDelayed(recoverOutput, FIRST_FRAME_TIMEOUT_MS)
        }
        val textureView = view.textureView
        val texture = textureView.surfaceTexture
        if (active && textureView.isAvailable && texture != null) {
            // Rotation/insets may have changed while output was disconnected.
            onSurfaceTextureSizeChanged(texture, textureView.width, textureView.height)
            createDisplay(texture, textureView.width, textureView.height)
        }
        virtualDisplay?.display?.displayId?.let { displayId ->
            pendingLaunch?.let { intent ->
                pendingLaunch = null
                launchNow(intent, displayId)
            }
        }
    }

    /** Warm buffers behind hidden panels without resuming input, task moves or pending launches. */
    fun updateSuspendedOutput(screenAwake: Boolean) {
        if (!active || !suspended) return
        updateOutputSurface(connected = screenAwake)
    }

    private fun updateOutputSurface(connected: Boolean): Boolean {
        val display = virtualDisplay ?: return true
        if (outputConnected == connected && (!connected || surface?.isValid == true)) return true
        if (!connected) {
            display.setSurface(null)
        } else {
            val currentSurface = surface?.takeIf { it.isValid } ?: view.textureView.surfaceTexture?.let {
                Surface(it).also { replacement -> surface?.release(); surface = replacement }
            } ?: return false
            check(currentSurface.isValid) { "Slot $index output Surface is invalid" }
            display.setSurface(currentSurface)
        }
        outputConnected = connected
        return true
    }

    fun launch(intent: Intent): Result<Unit> {
        val displayId = virtualDisplay?.display?.displayId
        if (suspended || displayId == null) {
            pendingLaunch = Intent(intent)
            view.showWaiting()
            return Result.success(Unit)
        }
        return launchNow(intent, displayId)
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        if (active) createDisplay(texture, width, height)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        if (!active || suspended) return
        if (width <= 0 || height <= 0) return
        val profile = checkNotNull(layoutProfile) { "Recorded layout must precede slot activation" }
        val geometry = profile.canvas
        // TextureView resets the producer buffer to its view size during layout.
        // Restore the recorded canvas even when the VirtualDisplay did not resize.
        texture.setDefaultBufferSize(geometry.width, geometry.height)
        val transform = profile.previewTransform(width, height)
        view.textureView.setTransform(Matrix().apply {
            setScale(transform.scaleX, transform.scaleY)
            postTranslate(transform.x, transform.y)
        })
        // Reuse the surface when dimensions settle or only the sidebar's position changes.
        if (virtualDisplay != null && geometry == activeGeometry) {
            return
        }
        activeGeometry = geometry
        val display = virtualDisplay ?: return
        if (surface == null) return
        runCatching {
            texture.setDefaultBufferSize(geometry.width, geometry.height)
            display.resize(geometry.width, geometry.height, geometry.densityDpi)
        }.onSuccess {
            NeXtepLog.info(
                "virtual_display",
                "Resized slot=$index generation=$surfaceGeneration geometry=$geometry",
            )
        }.onFailure { error ->
            NeXtepLog.error(
                "virtual_display",
                "Resize/rebind failed slot=$index generation=$surfaceGeneration",
                error,
            )
            releaseDisplay("resize/rebind failed")
            createDisplay(texture, width, height)
        }
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        releaseDisplay("surface destroyed")
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (texture !== view.textureView.surfaceTexture) return
        if (view.awaitingFrame && !suspended) {
            // TextureView sets its own dimensions on the first draw of a replacement queue.
            if (replacementStartFrame == contentFrameSequence) {
                activeGeometry?.let { texture.setDefaultBufferSize(it.width, it.height) }
            }
            if (!checkingBuffer) view.postOnAnimation(confirmFrame)
        }
        contentFrameSequence += 1
    }

    private fun createDisplay(texture: SurfaceTexture, width: Int, height: Int) {
        if (!active || suspended || virtualDisplay != null || width <= 0 || height <= 0) return
        val geometry = checkNotNull(layoutProfile).canvas
        activeGeometry = geometry
        texture.setDefaultBufferSize(geometry.width, geometry.height)
        onSurfaceTextureSizeChanged(texture, width, height)
        val createdSurface = Surface(texture)
        factory.create(index, geometry, createdSurface)
            .onSuccess { display ->
                surface = createdSurface
                virtualDisplay = display
                outputConnected = true
                listener?.onDisplayReady(index, display.display.displayId)
                NeXtepLog.info(
                    "virtual_display",
                    "Created slot=$index generation=$surfaceGeneration " +
                        "displayId=${display.display.displayId} geometry=$geometry",
                )
                pendingLaunch?.let { intent ->
                    pendingLaunch = null
                    launchNow(intent, display.display.displayId)
                }
            }
            .onFailure {
                createdSurface.release()
                view.showWaiting()
                listener?.onDisplayFailed(index, it.message ?: "display unavailable")
            }
    }

    private fun launchNow(intent: Intent, displayId: Int): Result<Unit> = runCatching {
        val options = ActivityOptions.makeBasic().apply { setLaunchDisplayId(displayId) }
        UserTargetedActivityLauncher.start(
            applicationContext,
            Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            options.toBundle(),
        ).getOrThrow()
        NeXtepLog.info("virtual_display", "Launched slot=$index displayId=$displayId intent=$intent")
    }.onFailure { error ->
        view.showWaiting()
        NeXtepLog.error("virtual_display", "Launch failed slot=$index displayId=$displayId", error)
    }

    private fun releaseDisplay(reason: String) {
        ownerTaskId = null
        outputHasOwner = false
        needsFreshOutput = false
        cancelFrameCheck()
        val releasedDisplayId = virtualDisplay?.display?.displayId
        runCatching { virtualDisplay?.setSurface(null) }
        virtualDisplay?.release()
        virtualDisplay = null
        outputConnected = false
        activeGeometry = null
        surface?.release()
        surface = null
        view.showWaiting()
        NeXtepLog.info(
            "virtual_display",
            "Released slot=$index generation=$surfaceGeneration reason=$reason",
        )
        listener?.onDisplayReleased(index, releasedDisplayId, reason)
    }

    private companion object {
        const val BUFFER_SETTLE_MS = 72L
        const val REBIND_DELAY_MS = 120L
        const val FIRST_FRAME_TIMEOUT_MS = 220L
        const val STALLED_RECHECK_MS = 1_000L
        const val MAX_OUTPUT_REPAIRS = 2
    }
}
