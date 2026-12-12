package io.github.lujinxin.nextep.bilibili

import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.BilibiliVideoResize as Resize
import io.github.lujinxin.nextep.workspace.BilibiliVideoResize.Size

/** Lives on the player's UI thread, bound to exactly one capture and IWindow. */
internal class BilibiliVideoWindow(private val root: View, private val token: IBinder) :
    Handler(Looper.getMainLooper()), View.OnAttachStateChangeListener {
    private var closed = false
    private data class Native(val width: Int, val height: Int, val texture: Size, val views: List<TextureView>)
    private var original: Native? = null
    private var applied: LayoutParams? = null
    private var expected: Size? = null
    private var panel = Size(0, 0)
    private var fill = false
    private var attempts = 0

    fun connect(channel: Messenger) {
        channel.send(Message.obtain(null, Resize.READY).also { it.replyTo = Messenger(this) })
    }

    override fun handleMessage(msg: Message) {
        if (closed || msg.sendingUid != Process.SYSTEM_UID) return
        when (msg.what) {
            Resize.RELEASE -> stop()
            Resize.FIT, Resize.FILL -> {
                if (root.windowToken !== token) return stop(restoreSize = false)
                if (active !== this) {
                    active?.stop()
                    active = this
                    root.addOnAttachStateChangeListener(this)
                    root.addOnLayoutChangeListener(layoutListener)
                }
                panel = Size(msg.arg1, msg.arg2)
                fill = msg.what == Resize.FILL
                attempts = 0
                removeCallbacks(checkResult)
                removeCallbacks(resize)
                postDelayed(resize, 120L)
            }
        }
    }

    private val resize = Runnable {
        runCatching { resizeWindow() }.onFailure {
            NeXtepLog.warn("bilibili_video", "Using native mini-player size", it)
            stop()
        }
    }

    private fun resizeWindow() {
        val params = root.layoutParams as? LayoutParams ?: return stop()
        if (!ownsWindow() || params.type != LayoutParams.TYPE_APPLICATION_OVERLAY ||
            params.flags and LayoutParams.FLAG_SECURE != 0 || params.width <= 0 ||
            (params.height <= 0 && params.height != LayoutParams.WRAP_CONTENT)) return stop()

        val previous = applied
        if (previous != null && !ownsSize(params)) return stop()
        if (original == null) {
            val textures = playerTextures()
            val largest = textures.maxByOrNull { it.height }
            if (largest == null || root.width != params.width) {
                // Window creation may precede the first available texture.
                if (++attempts < 4) postDelayed(resize, 180L) else stop()
                return
            }
            val video = Size(largest.width, largest.height)
            if (params.height > 0 && !video.matches(root.width, root.height)) return stop()
            original = Native(params.width, params.height, video, textures.filter { video.matches(it.width, it.height) })
        }
        val target = Resize.target(checkNotNull(original).texture, panel, fill) ?: return restore()
        if (target == expected) {
            postDelayed(checkResult, 350L)
            return
        }
        // Do not change the LayoutParams kept by the app. A wrap-content player owns
        // its aspect ratio and the extra height of its optional next-up sheet.
        val next = LayoutParams().apply {
            copyFrom(params)
            width = target.width
            if (params.height > 0) height = target.height
        }
        val previousSize = expected
        applied = next
        expected = target
        try {
            update(next)
        } catch (error: RuntimeException) {
            if (root.layoutParams === previous) {
                applied = previous
                expected = previousSize
            }
            throw error
        }
        postDelayed(checkResult, 350L)
    }

    private val checkResult = Runnable {
        val target = expected ?: return@Runnable
        val ok = runCatching {
            val params = root.layoutParams as? LayoutParams ?: return@runCatching false
            if (!ownsWindow() || !ownsSize(params) || params.flags and LayoutParams.FLAG_SECURE != 0) {
                return@runCatching false
            }
            // A second full-size texture can carry overlays. A resize of that layer
            // alone must not count as a successful resize of the video.
            val visible = original?.views.orEmpty().filter { it.isAttachedToWindow && it.isShown }
            visible.isNotEmpty() && visible.all { it.isAvailable && target.matches(it.width, it.height) }
        }.getOrDefault(false)
        if (ok) {
            NeXtepLog.info("bilibili_video", "Mini-player texture resized to $target")
        } else {
            NeXtepLog.info("bilibili_video", "Texture did not follow the window, restoring native size")
            stop()
        }
    }

    private val layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
        if (expected != null && (r - l != oldR - oldL || b - t != oldB - oldT)) {
            removeCallbacks(checkResult)
            postDelayed(checkResult, 350L)
        }
    }

    private fun playerTextures(): List<TextureView> {
        var player = false
        val textures = mutableListOf<TextureView>()
        fun visit(view: View) {
            val name = view.javaClass.name
            if (name.endsWith(".MiniPlayerOutsideControl") || name.endsWith(".UgcMiniPlayerFullScreenWidget") ||
                name == "com.bilibili.bililive.room.roomplayer.window.view.WindowRootConstraintLayout") player = true
            if (view is TextureView && view.isAvailable && view.isShown &&
                view.width == root.width && view.height > 1 && view.height <= root.height) {
                textures.add(view)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) view.getChildAt(i)?.let(::visit)
        }
        visit(root)
        return if (player) textures else emptyList()
    }

    private fun ownsWindow() = !closed && active === this && root.windowToken === token

    private fun ownsSize(params: LayoutParams): Boolean {
        val size = expected ?: return false
        return params === applied && params.width == size.width &&
            params.height == (if (original?.height == LayoutParams.WRAP_CONTENT) LayoutParams.WRAP_CONTENT else size.height)
    }

    private fun update(params: LayoutParams) {
        checkNotNull(root.context.getSystemService(WindowManager::class.java)).updateViewLayout(root, params)
    }

    private fun restore() {
        val params = root.layoutParams as? LayoutParams ?: return
        val saved = original ?: return
        // A native resize or replacement window supersedes our copy.
        if (ownsWindow() && ownsSize(params)) {
            update(LayoutParams().apply {
                copyFrom(params)
                width = saved.width
                height = saved.height
            })
        }
        expected = null
        applied = null
        original = null
    }

    private fun stop(restoreSize: Boolean = true) {
        if (closed) return
        removeCallbacksAndMessages(null)
        root.removeOnLayoutChangeListener(layoutListener)
        if (restoreSize) runCatching { restore() }
            .onFailure { NeXtepLog.warn("bilibili_video", "Mini-player restore failed", it) }
        closed = true
        if (active === this) active = null
        root.removeOnAttachStateChangeListener(this)
    }

    override fun onViewDetachedFromWindow(v: View) = stop(restoreSize = false)
    override fun onViewAttachedToWindow(v: View) = Unit

    private companion object {
        var active: BilibiliVideoWindow? = null
    }
}
