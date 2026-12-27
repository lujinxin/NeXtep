package io.github.lujinxin.nextep.launcher

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.View
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.HomeWallpaperFrame
import io.github.lujinxin.nextep.workspace.RecentTaskSelectionContract
import io.github.lujinxin.nextep.workspace.SystemServerWorkspaceBridge
import io.github.lujinxin.nextep.workspace.WorkspaceGeometry

/** ColorOS presents portrait HOME before rotating the live wallpaper back from a game. */
internal object LauncherReturnWallpaper : DisplayManager.DisplayListener {
    private val handler = Handler(Looper.getMainLooper())
    private var manager: DisplayManager? = null
    private var landscape = false
    private var releaseRetries = 0
    private var generation = 0
    private var frame: Bitmap? = null
    private var installed: Backdrop? = null
    private var fade: ValueAnimator? = null

    fun update(decor: View, published: WorkspaceGeometry?) {
        if (!RecentTaskSelectionContract.supportsLauncher(decor.context.packageName) ||
            decor !== LauncherTransformController.homeDecor() || !LauncherTransformController.isActive()
        ) return
        if (manager == null) {
            val displays = decor.context.applicationContext.getSystemService(DisplayManager::class.java) ?: return
            runCatching { displays.registerDisplayListener(this, handler) }.onFailure {
                NeXtepLog.warn("home_wallpaper", "Cannot observe display rotation", it)
                return
            }
            manager = displays
        }
        // A fixed-rotation HOME window can already report portrait while the
        // workspace and the wallpaper service still use landscape coordinates.
        updateRotation(published?.isLandscape == true)
        attach(decor)
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit
    override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY) updateRotation(false)
    }

    private fun updateRotation(workspaceLandscape: Boolean) {
        val rotation = manager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return
        val sideways = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        if (sideways) handler.removeCallbacks(revealLiveWallpaper)
        if (!landscape && (sideways || workspaceLandscape)) {
            landscape = true
            prepareFrame()
        }
        if (landscape && !sideways && !handler.hasCallbacks(revealLiveWallpaper)) {
            releaseRetries = 0
            handler.postDelayed(revealLiveWallpaper, HomeWallpaperFrame.SETTLE_MS)
        }
    }

    private fun prepareFrame() {
        fade?.cancel()
        fade = null
        installed?.alpha = 255
        val decor = LauncherTransformController.homeDecor() ?: return
        // Fetch on the way INTO landscape, while the game covers HOME. Waiting for
        // onResume would expose the sideways wallpaper underneath the icon spring.
        val ticket = ++generation
        runCatching {
            HomeWallpaperFrame.request(decor.context.applicationContext, handler) { bitmap ->
                if (generation != ticket || bitmap.isRecycled || bitmap.width >= bitmap.height) return@request
                bitmap.prepareToDraw()
                frame = bitmap
                LauncherTransformController.homeDecor()?.let(::attach)
            }
        }.onFailure { NeXtepLog.warn("home_wallpaper", "Cannot request portrait wallpaper", it) }
    }

    private fun attach(decor: View) {
        val bitmap = frame ?: return
        if (!decor.isAttachedToWindow || decor.width != bitmap.width || decor.height <= decor.width) return
        val content = decor.findViewById<View>(android.R.id.content) ?: return
        val current = installed
        if (current != null && current.content === content && current.bitmap === bitmap && current.ownsBackground()) {
            current.invalidateSelf()
            return
        }
        current?.restore()
        installed = Backdrop(content, bitmap).also { it.install() }
    }

    private val revealLiveWallpaper = object : Runnable {
        override fun run() {
            val decor = LauncherTransformController.homeDecor()
            // A late geometry publication need not trigger another Launcher layout.
            // Bound the wait in case SystemUI restarts during the handoff.
            if (decor != null && releaseRetries < 3 &&
                SystemServerWorkspaceBridge.activeGeometry(decor.context)?.isLandscape == true
            ) {
                releaseRetries++
                handler.postDelayed(this, HomeWallpaperFrame.SETTLE_MS)
                return
            }
            landscape = false
            reveal()
        }
    }

    private fun reveal() {
        generation++
        frame = null
        val current = installed ?: return
        fade = ValueAnimator.ofInt(255, 0).apply {
            duration = 120L
            addUpdateListener {
                current.alpha = it.animatedValue as Int
                if (it.animatedFraction >= 1f && installed === current) {
                    current.restore()
                    installed = null
                    fade = null
                }
            }
            start()
        }
    }

    fun clear() {
        manager?.unregisterDisplayListener(this)
        manager = null
        landscape = false
        generation++
        handler.removeCallbacks(revealLiveWallpaper)
        fade?.cancel()
        fade = null
        frame = null
        installed?.restore()
        installed = null
    }

    /** Only paint below the icons. Invert the fitted HOME transform so the mountain
     * stays at the same physical pixels as the unscaled wallpaper in the panels. */
    private class Backdrop(val content: View, val bitmap: Bitmap) : Drawable(), View.OnAttachStateChangeListener {
        private val original = content.background
        private val background: Drawable = original?.let { LayerDrawable(arrayOf(this, it)) } ?: this
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val localToScreen = Matrix()
        private val screenToLocal = Matrix()

        fun install() {
            content.background = background
            content.addOnAttachStateChangeListener(this)
        }
        fun ownsBackground() = content.background === background
        fun restore() {
            content.removeOnAttachStateChangeListener(this)
            if (ownsBackground()) content.background = original
        }

        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            restore()
            if (installed === this) installed = null
        }

        override fun draw(canvas: Canvas) {
            if (bitmap.isRecycled || content.rootView.width != bitmap.width) return
            localToScreen.reset()
            content.transformMatrixToGlobal(localToScreen)
            if (localToScreen.invert(screenToLocal)) canvas.drawBitmap(bitmap, screenToLocal, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
