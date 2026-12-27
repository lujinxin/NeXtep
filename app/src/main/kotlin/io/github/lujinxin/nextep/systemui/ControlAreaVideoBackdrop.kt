package io.github.lujinxin.nextep.systemui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.SurfaceControl
import io.github.lujinxin.nextep.logging.NeXtepLog
import java.util.concurrent.Executors

/** Shares a downsampled picture from the video host's own child layers while its controls are visible. */
internal class ControlAreaVideoBackdrop(
    private val scene: WorkspaceSceneBackdrop,
    private val onFrame: () -> Unit,
    private val onCleared: () -> Unit,
) {
    data class Source(
        val layer: SurfaceControl,
        val sourceId: Long,
        val crop: Rect,
        val rotation: Float,
        val pageLeft: Int,
        val pageTop: Int,
        val pageWidth: Int,
        val pageHeight: Int,
        val fill: Boolean,
    )

    private val main = Handler(Looper.getMainLooper())
    private val readFrame = Runnable { read() }
    private var source: Source? = null
    private var inFlight = false
    private var scheduled = false
    private var playing = false
    private var refreshPending = false
    private var revision = 0L
    private var lastRequestAt = 0L
    private var misses = 0

    fun update(next: Source?, playing: Boolean = false, revision: Long = 0L) {
        if (source != next) {
            if (source != null) clear()
            source = next
            refreshPending = next != null
        }
        if (next == null) return
        if (this.revision != revision) refreshPending = true
        this.revision = revision
        this.playing = playing
        schedule()
    }

    private fun clear() {
        source = null
        scene.clear()
        onCleared()
        main.removeCallbacks(readFrame)
        scheduled = false
        refreshPending = false
        misses = 0
        lastRequestAt = 0L
    }

    private fun schedule() {
        if (scheduled || inFlight || source == null || misses >= MAX_MISSES ||
            (!playing && !refreshPending)) return
        scheduled = true
        val wait = (lastRequestAt + FRAME_INTERVAL_MS - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        main.postDelayed(readFrame, wait)
    }

    private fun read() {
        scheduled = false
        val current = source ?: return
        if (!playing && !refreshPending) return
        inFlight = true
        refreshPending = false
        lastRequestAt = SystemClock.uptimeMillis()
        val crop = current.crop
        val downsample = minOf(0.60f, 520f / maxOf(crop.width(), crop.height()))
        // The host may be released on the UI thread while this read is in flight.
        val readHandle = runCatching { retainLayer(current.layer) }.getOrNull()
        worker.execute {
            val result = runCatching {
                if (readHandle == null) null
                else try {
                    if (readHandle.isValid) readLayer(readHandle, crop, downsample) else null
                } finally {
                    readHandle.release()
                }
            }
            main.post {
                inFlight = false
                val frame = result.getOrNull()
                if (source !== current) {
                    frame?.recycle()
                } else if (frame != null) {
                    misses = 0
                    publish(current, frame)
                } else {
                    // A disappearing or unreadable layer must never be replaced with a black rectangle.
                    misses++
                    if (misses >= MAX_MISSES) {
                        scene.clear()
                        onCleared()
                        result.exceptionOrNull()?.let {
                            NeXtepLog.debug("control_video_glass",
                                "Video layer sampling unavailable: " + it.javaClass.simpleName)
                        }
                    } else refreshPending = true
                }
                schedule()
            }
        }
    }

    private fun publish(source: Source, bitmap: Bitmap) {
        val crop = source.crop
        val placement = Matrix().apply {
            setScale(crop.width().toFloat() / bitmap.width, crop.height().toFloat() / bitmap.height)
            postTranslate(crop.left.toFloat(), crop.top.toFloat())
            // The video viewport is in display axes; the controls sit in the rotated page.
            postRotate(-source.rotation)
            val x = source.pageLeft + if (source.rotation < 0f) source.pageWidth else 0
            val y = source.pageTop + if (source.rotation > 0f) source.pageHeight else 0
            postTranslate(x.toFloat(), y.toFloat())
        }
        scene.publish(bitmap, placement, crop.width().toFloat(), crop.height().toFloat())
        onFrame()
    }

    private companion object {
        const val FRAME_INTERVAL_MS = 50L
        const val MAX_MISSES = 3
        val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "NeXtep-VideoGlass").apply { isDaemon = true }
        }

        // As in task previews, use the platform's default exclusion of secure and protected layers.
        // PixelCopy on the parent SurfaceView would only see its own buffer, not the borrowed child.
        val capture by lazy {
            sequenceOf("android.window.ScreenCaptureInternal", "android.window.ScreenCapture")
                .firstNotNullOfOrNull { name ->
                    runCatching { Class.forName(name).getMethod("captureLayers", SurfaceControl::class.java,
                        Rect::class.java, Float::class.javaPrimitiveType, Int::class.javaPrimitiveType) }.getOrNull()
                }
        }

        fun retainLayer(layer: SurfaceControl): SurfaceControl {
            val parcel = Parcel.obtain()
            return try {
                layer.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                SurfaceControl.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        }

        fun readLayer(layer: SurfaceControl, crop: Rect, scale: Float): Bitmap? {
            val result = capture?.invoke(null, layer, crop, scale, PixelFormat.RGBA_8888) ?: return null
            val type = result.javaClass
            val buffer = type.getMethod("getHardwareBuffer").invoke(result) as? HardwareBuffer ?: return null
            buffer.use {
                if ((buffer.usage and HardwareBuffer.USAGE_PROTECTED_CONTENT) != 0L ||
                    type.getMethod("containsSecureLayers").invoke(result) != false) return null
                val image = type.getMethod("asBitmap").invoke(result) as? Bitmap ?: return null
                try {
                    return image.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    image.recycle()
                }
            }
        }
    }
}
