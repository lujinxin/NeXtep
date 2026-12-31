package io.github.lujinxin.nextep.display

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.systemui.WorkspaceGlassDrawable
import io.github.lujinxin.nextep.systemui.WorkspaceGlassWallpaper
import io.github.lujinxin.nextep.workspace.SidebarSide

class TaskSwitcherView(
    context: Context,
    private val slotIndex: Int,
) : FrameLayout(context) {
    interface Listener {
        fun onSlotClicked(slotIndex: Int)
        fun onIntentDropped(slotIndex: Int, intent: Intent): Boolean
        fun onSlotDragStarting(drag: SlotTaskDrag): Boolean
        fun onSlotDragStarted(source: TaskSwitcherView, drag: SlotTaskDrag): Boolean
        fun onSlotDragTouch(source: View, event: MotionEvent): Boolean
        fun onSlotBackgroundSwiped(drag: SlotTaskDrag): Boolean
        fun onSlotDragEnded()
        fun onSlotDropped(slotIndex: Int, drag: SlotTaskDrag): Boolean
        fun onContentDragEvent(slotIndex: Int, event: DragEvent): Boolean = false
    }

    var textureView: TextureView = createTextureView()
        private set

    // Keep the TextureView drawing under the cover so it can latch the new owner's first buffer.
    private val frameCover = TextView(context).apply {
        visibility = INVISIBLE
        gravity = Gravity.CENTER
        text = "…"
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.BLACK)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    internal var awaitingFrame: Boolean
        get() = frameCover.visibility == VISIBLE
        set(value) {
            if (!value && frameCover.background is BitmapDrawable) {
                frameCover.setBackgroundColor(Color.BLACK)
                frameCover.text = "…"
            }
            frameCover.visibility = if (value) VISIBLE else INVISIBLE
        }

    internal fun showIncomingFrame(frame: Bitmap) {
        if (!awaitingFrame || width <= 0 || height <= 0) return
        // The animator recycles its own full-size bitmap. Keep only a separate
        // rail-sized frame until the live output is ready, suspended or replaced.
        val thumbnail = Bitmap.createScaledBitmap(frame, width, height, true)
        if (thumbnail === frame) return
        frameCover.background = BitmapDrawable(resources, thumbnail)
        frameCover.text = null
    }

    private val statusView = TextView(context).apply {
        text = "+"
        contentDescription = AppLanguage.string(context, R.string.window_add_to_slot)
        setTextColor(Color.WHITE)
        textSize = 20f
        gravity = Gravity.CENTER
        isFocusable = true
        setOnClickListener { this@TaskSwitcherView.performClick() }
    }
    private val addButtonGlass = WorkspaceGlassDrawable(
        resources.displayMetrics.density, material = 0.04f, wallpaper = WorkspaceGlassWallpaper(statusView),
    ).also {
        // Leave space for the lens to expand inside the existing touch target.
        statusView.background = InsetDrawable(it, dp(9))
        statusView.setPadding(0, 0, 0, dp(2))
    }
    private var listener: Listener? = null
    private var busy = false
    private var currentState: SlotState = SlotState.Empty
    private var waiting = false
    private var stateRendered = false
    private var ownsDrag = false
    private var acceptsContentDrag = false
    private var exchangePreviewActive = false
    private val backgroundSwipe = SlotBackgroundSwipeGesture(
        view = this,
        currentTask = {
            (currentState as? SlotState.Occupied)?.takeIf { !busy && !waiting && !ownsDrag }
                ?.let { SlotTaskDrag(slotIndex, it.taskId, it.displayId) }
        },
        onStarted = { listener?.onSlotDragStarting(it) == true },
        onDismiss = { listener?.onSlotBackgroundSwiped(it) == true },
        onEnded = { listener?.onSlotDragEnded() },
    )

    init {
        clipToOutline = false
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(frameCover, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(
            statusView,
            LayoutParams(dp(48), dp(48), Gravity.CENTER),
        )
        showState(SlotState.Empty)
        setOnDragListener { _, event -> handleDrag(event) }
        setOnClickListener {
            // The coordinator serializes exchanges and retains the latest selection.
            // Filtering busy taps here prevents that queue from ever receiving them.
            listener?.onSlotClicked(slotIndex)
        }
        setOnLongClickListener {
            val occupied = currentState as? SlotState.Occupied
                ?: return@setOnLongClickListener false
            if (busy || waiting) return@setOnLongClickListener false
            val drag = SlotTaskDrag(slotIndex, occupied.taskId, occupied.displayId)
            if (listener?.onSlotDragStarting(drag) != true) return@setOnLongClickListener false
            ownsDrag = true
            val started = listener?.onSlotDragStarted(this, drag) == true
            if (!started) finishDrag()
            else {
                textureView.alpha = 0.55f
            }
            started
        }
        setOnTouchListener { view, event ->
            if (listener?.onSlotDragTouch(view, event) == true) {
                backgroundSwipe.cancel()
                true
            } else backgroundSwipe.touch(event)
        }
    }

    fun setListener(listener: Listener) {
        this.listener = listener
    }

    fun finishInternalDrag() = finishDrag()
    fun setBackgroundSwipeEnabled(enabled: Boolean) = backgroundSwipe.setEnabled(enabled)
    fun setBackgroundSwipeSide(side: SidebarSide) = backgroundSwipe.setSide(side)
    fun cancelBackgroundSwipe() = backgroundSwipe.cancel()
    fun acceptsAppDrop() = !busy && currentState is SlotState.Ready
    fun setDropHighlighted(highlighted: Boolean) {
        setAddButtonHighlighted(highlighted)
        foreground = if (highlighted) GradientDrawable().apply {
            setColor(Color.argb(35, 62, 190, 198))
            setStroke(dp(2), Color.rgb(80, 216, 224))
        } else null
    }

    fun showState(state: SlotState) {
        if (stateRendered && state == currentState && !waiting) return
        stateRendered = true
        if (state != currentState || waiting) backgroundSwipe.cancel()
        waiting = false
        val previousState = currentState
        currentState = state
        when (state) {
            SlotState.Empty -> showReady(animated = !exchangePreviewActive && previousState is SlotState.Occupied)
            is SlotState.Ready -> showReady(animated = !exchangePreviewActive && previousState is SlotState.Occupied)
            is SlotState.Occupied -> {
                showOccupied(
                    animated = !exchangePreviewActive &&
                        (previousState !is SlotState.Occupied || previousState.taskId != state.taskId),
                )
            }
            is SlotState.Failed -> showReady(animated = !exchangePreviewActive && previousState is SlotState.Occupied)
        }
    }

    internal fun beginExchangePreview() {
        exchangePreviewActive = true
        textureView.animate().cancel()
    }

    internal fun endExchangePreview() {
        if (!exchangePreviewActive) return
        exchangePreviewActive = false
        if (waiting) return
        // The overlay already performed the entrance. Reveal the live buffer at
        // its final size, including when a drag was cancelled before the move.
        stateRendered = false
        showState(currentState)
    }

    fun showWaiting() {
        backgroundSwipe.cancel()
        waiting = true
        textureView.animate().cancel()
        textureView.animate()
            .alpha(0f)
            .scaleX(CONTENT_EXIT_SCALE)
            .scaleY(CONTENT_EXIT_SCALE)
            .setDuration(TRANSITION_OUT_DURATION_MS)
            .setInterpolator(transitionInterpolator)
            .start()
        statusView.animate().cancel()
        setStatusVisible(currentState !is SlotState.Occupied)
    }

    fun setBusy(isBusy: Boolean) {
        busy = isBusy
        if (isBusy) backgroundSwipe.cancel()
        if (!isBusy) {
            showState(currentState)
        }
    }

    fun replaceTextureView(
        listener: TextureView.SurfaceTextureListener,
        output: SurfaceTexture? = null,
    ): TextureView {
        // A new consumer must get its own hardware layer as well as a new queue.
        // Prepare it before retiring the previous owner so a failed bind is reversible.
        val replacement = createTextureView()
        if (output != null) replacement.setSurfaceTexture(output)
        replacement.surfaceTextureListener = listener
        addView(replacement, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        backgroundSwipe.cancel()
        if (output == null) waiting = true
        val previous = textureView
        previous.animate().cancel()
        previous.surfaceTextureListener = null
        textureView = replacement
        removeView(previous)
        return replacement
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = currentState is SlotState.Occupied

    fun capturePreview(width: Int = textureView.width, height: Int = textureView.height): Bitmap? = runCatching {
        if (awaitingFrame || waiting) return@runCatching null
        io.github.lujinxin.nextep.monitoring.WorkspaceEnergyDiagnostics.previewCaptures.incrementAndGet()
        // Exchanges request the producer's recorded size. The no-argument
        // TextureView bitmap is only rail-sized and blurs when promoted to main.
        val bitmap = textureView.getBitmap(width, height) ?: return@runCatching null
        // TextureView returns its logical portrait buffer. Follow the rail's
        // actual transform so reverse-landscape drag/swap previews face correctly.
        val panelRotation = (parent as? View)?.rotation ?: 0f
        if (panelRotation != 0f) {
            try {
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
                    android.graphics.Matrix().apply { postRotate(panelRotation) }, true)
            } finally { bitmap.recycle() }
        } else bitmap
    }.getOrNull()

    /** getGlobalVisibleRect is relative to the ViewRoot, not display 0. The
     * sidebar is a separate window whose physical offset must be included. */
    fun getScreenVisibleRect(bounds: Rect): Boolean {
        if (!getGlobalVisibleRect(bounds)) return false
        val windowOrigin = IntArray(2)
        rootView.getLocationOnScreen(windowOrigin)
        bounds.offset(windowOrigin[0], windowOrigin[1])
        return true
    }

    override fun onDetachedFromWindow() {
        acceptsContentDrag = false
        setDropHighlighted(false)
        backgroundSwipe.cancel()
        finishDrag()
        super.onDetachedFromWindow()
    }

    private fun finishDrag() {
        if (!ownsDrag) return
        ownsDrag = false
        listener?.onSlotDragEnded()
        if (!busy && currentState is SlotState.Occupied) textureView.alpha = 1f
    }

    private fun handleDrag(event: DragEvent): Boolean {
        if (event.action == DragEvent.ACTION_DRAG_STARTED) {
            acceptsContentDrag = event.localState == null &&
                !AppDragContract.accepts(event.clipDescription) &&
                listener?.onContentDragEvent(slotIndex, event) == true
            if (acceptsContentDrag) return true
        } else if (acceptsContentDrag) {
            if (event.action == DragEvent.ACTION_DRAG_ENDED) acceptsContentDrag = false
            return listener?.onContentDragEvent(slotIndex, event) == true
        }
        return when (event.action) {
        DragEvent.ACTION_DRAG_STARTED -> {
            val localDrag = event.localState as? SlotTaskDrag
            val accepted = !busy && (localDrag != null &&
                currentState.inDragTargetStates() || currentState !is SlotState.Occupied &&
                AppDragContract.accepts(event.clipDescription))
            NeXtepLog.info(
                "slot_drag",
                "slot=$slotIndex started accepted=$accepted busy=$busy state=$currentState " +
                    "mime=${event.clipDescription}",
            )
            accepted
        }
        DragEvent.ACTION_DRAG_ENTERED -> {
            if (!busy) {
                if (currentState is SlotState.Occupied) setDropHighlighted(true)
                else setAddButtonHighlighted(true)
            }
            true
        }
        DragEvent.ACTION_DRAG_EXITED -> {
            setDropHighlighted(false)
            showState(currentState)
            true
        }
        DragEvent.ACTION_DROP -> {
            val localDrag = event.localState as? SlotTaskDrag
            if (localDrag != null && width > 0 && height > 0) {
                val bounds = Rect()
                getScreenVisibleRect(bounds)
                localDrag.dropPoint = if (resources.displayMetrics.widthPixels > resources.displayMetrics.heightPixels) {
                    android.graphics.PointF(bounds.right - event.y * bounds.width() / height,
                        bounds.top + event.x * bounds.height() / width)
                } else android.graphics.PointF(bounds.left + event.x, bounds.top + event.y)
            }
            val intent = AppDragContract.readLaunchIntent(event.clipData)
            val handled = !busy && if (localDrag != null) {
                listener?.onSlotDropped(slotIndex, localDrag) == true
            } else intent != null && listener?.onIntentDropped(slotIndex, intent) == true
            NeXtepLog.info(
                "slot_drag",
                "slot=$slotIndex drop handled=$handled component=${intent?.component}",
            )
            handled
        }
        DragEvent.ACTION_DRAG_ENDED -> {
            setDropHighlighted(false)
            if (!busy) showState(currentState)
            if ((event.localState as? SlotTaskDrag)?.slotIndex == slotIndex) finishDrag()
            true
        }
        else -> true
        }
    }

    private fun SlotState.inDragTargetStates(): Boolean = this is SlotState.Ready || this is SlotState.Occupied

    private fun showReady(animated: Boolean) {
        textureView.animate().cancel()
        if (animated) {
            textureView.animate()
                .alpha(0f)
                .scaleX(CONTENT_EXIT_SCALE)
                .scaleY(CONTENT_EXIT_SCALE)
                .setDuration(TRANSITION_OUT_DURATION_MS)
                .setInterpolator(transitionInterpolator)
                .start()
        } else {
            textureView.alpha = 0f
            textureView.scaleX = 1f
            textureView.scaleY = 1f
        }
        // Empty slots remain actionable when a buffer or animation is interrupted.
        setStatusVisible(true)
    }

    private fun showOccupied(animated: Boolean) {
        statusView.animate().cancel()
        setStatusVisible(false)

        textureView.animate().cancel()
        if (animated) {
            textureView.alpha = 0f
            textureView.scaleX = CONTENT_ENTER_SCALE
            textureView.scaleY = CONTENT_ENTER_SCALE
            textureView.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(TRANSITION_IN_DURATION_MS)
                .setInterpolator(transitionInterpolator)
                .start()
        } else {
            textureView.alpha = 1f
            textureView.scaleX = 1f
            textureView.scaleY = 1f
        }
    }

    private fun setStatusVisible(visible: Boolean) {
        statusView.animate().cancel()
        statusView.visibility = if (visible) VISIBLE else GONE
        statusView.alpha = 1f
        statusView.scaleX = 1f
        statusView.scaleY = 1f
    }

    private fun setAddButtonHighlighted(highlighted: Boolean) {
        addButtonGlass.setHighlight(highlighted)
    }

    private fun createTextureView(): TextureView = TextureView(context)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private val transitionInterpolator = DecelerateInterpolator(1.6f)

    private companion object {
        const val TRANSITION_OUT_DURATION_MS = 120L
        const val TRANSITION_IN_DURATION_MS = 220L
        const val CONTENT_ENTER_SCALE = 0.96f
        const val CONTENT_EXIT_SCALE = 0.98f
    }

}
