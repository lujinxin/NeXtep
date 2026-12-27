package io.github.lujinxin.nextep.systemui

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.PowerManager
import android.view.View
import androidx.core.graphics.ColorUtils
import com.qyin.liquidglass.GlassLens
import io.github.lujinxin.nextep.logging.NeXtepLog
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

object WorkspaceWallpaperBackdrop {
    fun canCapture(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
    }.getOrDefault(false)

    // This code executes inside the hooked SystemUI process, whose Context owns wallpaper access.
    @SuppressLint("MissingPermission")
    fun identity(context: Context): String? = runCatching {
        val manager = WallpaperManager.getInstance(context)
        "${manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)}:${manager.wallpaperInfo?.component}"
    }.getOrNull()

    @SuppressLint("MissingPermission")
    fun capture(context: Context, width: Int, height: Int): Bitmap? = runCatching {
        // The wallpaper surface on keyguard may be a different lock-screen image.
        // Never replace the desktop cache with it or with a screen-off frame.
        if (!canCapture(context)) return@runCatching null
        // ColorOS 17 uses a live service even for some desktop wallpaper presets.
        // WallpaperManager.drawable can then contain the previous static wallpaper.
        // Capture only the wallpaper surface, never the screen's apps or overlays.
        captureRenderedWallpaper()?.let { snapshot ->
            try {
                val software = if (snapshot.config == Bitmap.Config.HARDWARE) {
                    snapshot.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching null
                } else snapshot
                try {
                    return@runCatching fit(software, width, height)
                } finally {
                    if (software !== snapshot) software.recycle()
                }
            } finally {
                snapshot.recycle()
            }
        }
        val manager = WallpaperManager.getInstance(context)
        // A live service may need a few frames after FLAG_SHOW_WALLPAPER is set.
        // Retain the last rendered frame while the controller retries, rather than
        // displaying WallpaperManager's unrelated previous static image.
        if (manager.wallpaperInfo != null) return@runCatching null
        manager.forgetLoadedWallpaper()
        val wallpaper = manager.drawable?.constantState?.newDrawable(context.resources)?.mutate()
            ?: return@runCatching null
        val sampleWidth = width.coerceAtLeast(1)
        val sampleHeight = height.coerceAtLeast(1)
        val sampled = Bitmap.createBitmap(sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888)
        val sourceWidth = wallpaper.intrinsicWidth.takeIf { it > 0 } ?: width
        val sourceHeight = wallpaper.intrinsicHeight.takeIf { it > 0 } ?: height
        val scale = maxOf(
            sampleWidth.toFloat() / sourceWidth,
            sampleHeight.toFloat() / sourceHeight,
        )
        val drawWidth = (sourceWidth * scale).toInt()
        val drawHeight = (sourceHeight * scale).toInt()
        val left = (sampleWidth - drawWidth) / 2
        val top = (sampleHeight - drawHeight) / 2
        wallpaper.setBounds(left, top, left + drawWidth, top + drawHeight)
        wallpaper.draw(Canvas(sampled))
        sampled
    }.onFailure { error ->
        NeXtepLog.warn("wallpaper_backdrop", "Unable to capture desktop wallpaper", error)
    }.getOrNull()

    fun fit(source: Bitmap, width: Int, height: Int): Bitmap? = runCatching {
        val fitted = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            val scale = maxOf(fitted.width.toFloat() / source.width, fitted.height.toFloat() / source.height)
            val canvas = Canvas(fitted)
            canvas.translate((fitted.width - source.width * scale) / 2f, (fitted.height - source.height * scale) / 2f)
            canvas.scale(scale, scale)
            canvas.drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            fitted
        } catch (error: Throwable) {
            fitted.recycle()
            throw error
        }
    }.onFailure { error ->
        NeXtepLog.warn("wallpaper_backdrop", "Unable to fit wallpaper snapshot", error)
    }.getOrNull()

    private fun captureRenderedWallpaper(): Bitmap? = runCatching {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val service = global.getDeclaredMethod("getWindowManagerService").apply {
            isAccessible = true
        }.invoke(null) ?: return@runCatching null
        Class.forName("android.view.IWindowManager")
            .getDeclaredMethod("screenshotWallpaper")
            .apply { isAccessible = true }
            .invoke(service) as? Bitmap
    }.onFailure { error ->
        NeXtepLog.warn("wallpaper_backdrop", "Wallpaper surface capture unavailable", error)
    }.getOrNull()

    fun crop(bitmap: Bitmap?, originX: Int, originY: Int, strength: Int,
        sourceRotation: Int = 0, targetRotation: Int = 0): Drawable =
        WallpaperCropDrawable(bitmap, originX, originY, strength.coerceIn(0, 100),
            (targetRotation - sourceRotation + 4) % 4)

    fun isLight(bitmap: Bitmap?, originX: Int, originY: Int, width: Int, height: Int): Boolean =
        runCatching {
            if (bitmap == null || bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) {
                return@runCatching false
            }
            var luminance = 0.0
            // The cached frame is software-backed; a small grid avoids copying or scanning it.
            for (y in 0 until 4) {
                for (x in 0 until 8) {
                    val sampleX = (originX + (x + 0.5f) * width / 8).toInt().coerceIn(0, bitmap.width - 1)
                    val sampleY = (originY + (y + 0.5f) * height / 4).toInt().coerceIn(0, bitmap.height - 1)
                    luminance += ColorUtils.calculateLuminance(ColorUtils.setAlphaComponent(
                        bitmap.getPixel(sampleX, sampleY), 255,
                    ))
                }
            }
            luminance / 32 > 0.3
        }.getOrDefault(false)

}

/** Maps the existing wallpaper layer into the glass view's coordinates without drawing other views. */
internal class WorkspaceGlassWallpaper(private val view: View) {
    private val localToPanel = Matrix()
    private val panelToLocal = Matrix()
    private val sampledTransform = Matrix()
    private val sampledBounds = Rect()
    private var sampledWallpaper: WeakReference<WallpaperCropDrawable>? = null
    private var atlas: GlassLens.Atlas? = null
    private var wallpaper: WeakReference<WallpaperCropDrawable>? = null
    private val painter = GlassLens.Backdrop { canvas ->
        wallpaper?.get()?.let { source ->
            val save = canvas.save()
            canvas.concat(panelToLocal)
            canvas.clipRect(source.bounds)
            source.draw(canvas)
            canvas.restoreToCount(save)
        }
    }

    fun sampledAtlas(left: Int, top: Int, right: Int, bottom: Int): GlassLens.Atlas? {
        if (right <= left || bottom <= top) return null
        val sameBounds = sampledBounds.left == left && sampledBounds.top == top &&
            sampledBounds.right == right && sampledBounds.bottom == bottom
        if (source() == null) return atlas.takeIf { sameBounds }
        val source = wallpaper?.get() ?: return null
        if (sameBounds && sampledWallpaper?.get() === source && sampledTransform == panelToLocal) return atlas

        val density = view.resources.displayMetrics.density
        val padding = (32f * density).roundToInt()
        val width = right - left + padding * 2
        val height = bottom - top + padding * 2
        if (width > 4096 || height > 4096 || width.toLong() * height > 2_097_152L) return null
        val x = left - padding
        val y = top - padding
        val patch = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(patch).apply {
            translate(-x.toFloat(), -y.toFloat())
            concat(panelToLocal)
            source.drawSample(this)
        }
        // Keep both textures stable after handing them to the render thread.
        val divisor = (18f * density).roundToInt().coerceAtLeast(1)
        val frosted = Bitmap.createScaledBitmap(patch, (width / divisor).coerceAtLeast(1),
            (height / divisor).coerceAtLeast(1), true)
        return GlassLens.Atlas(patch, frosted, x.toFloat(), y.toFloat()).also {
            sampledBounds.set(left, top, right, bottom)
            sampledTransform.set(panelToLocal)
            sampledWallpaper = WeakReference(source)
            atlas = it
        }
    }

    fun releaseAtlas() {
        atlas = null
        sampledWallpaper = null
    }

    fun source(): GlassLens.Backdrop? {
        localToPanel.reset()
        var child = view
        while (true) {
            val parent = child.parent as? View ?: return null
            if (parent is WorkspacePanelHost) {
                parent.trackGlassBackdrop(view)
                val backdrop = child.background as? WallpaperCropDrawable ?: return null
                if (!backdrop.canSample || backdrop.bounds.isEmpty || !localToPanel.invert(panelToLocal)) return null
                if (wallpaper?.get() !== backdrop) wallpaper = WeakReference(backdrop)
                return painter
            }
            localToPanel.postConcat(child.matrix)
            // A retained page can record its glass while still outside the panel.
            // Sample at its settled position so the sliding display list never captures empty pixels.
            val pageTranslationX = if (parent is ControlAreaPager) child.translationX else 0f
            localToPanel.postTranslate(
                child.left - parent.scrollX - pageTranslationX,
                (child.top - parent.scrollY).toFloat(),
            )
            child = parent
        }
    }
}

private class WallpaperCropDrawable(
    private val bitmap: Bitmap?,
    private val originX: Int,
    private val originY: Int,
    private val strength: Int,
    private val quarterTurns: Int,
) : Drawable() {
    val canSample: Boolean
        get() = bitmap != null && !bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = null
    }

    private val samplePaint by lazy {
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(checkNotNull(bitmap), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
    }

    // Blur the original full-resolution wallpaper with Android's GPU blur.
    // A quadratic curve preserves detail in the first half of the slider.
    private val blurredWallpaper = bitmap?.takeIf { strength > 0 }?.let { source ->
        android.graphics.RenderNode("NeXtep-FrostedWallpaper").apply {
            setPosition(0, 0, source.width, source.height)
            val recording = beginRecording(source.width, source.height)
            recording.drawBitmap(source, 0f, 0f, paint)
            endRecording()
            val fraction = strength / 100f
            val radius = 32f * fraction * fraction * android.content.res.Resources.getSystem().displayMetrics.density
            setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                radius.coerceAtLeast(0.01f), radius.coerceAtLeast(0.01f), android.graphics.Shader.TileMode.CLAMP,
            ))
        }
    }

    override fun draw(canvas: Canvas) {
        val source = bitmap ?: run {
            // Until the first capture, let the requested system wallpaper show
            // through instead of covering the control area and empty slots in black.
            drawTint(canvas)
            return
        }
        val save = canvas.save()
        canvas.clipRect(bounds)
        positionWallpaper(canvas, source)
        val node = blurredWallpaper
        if (node != null && canvas.isHardwareAccelerated) {
            node.alpha = paint.alpha / 255f
            canvas.drawRenderNode(node)
        } else {
            canvas.drawBitmap(source, 0f, 0f, paint)
        }
        canvas.restoreToCount(save)
        drawTint(canvas)
    }

    fun drawSample(canvas: Canvas) {
        val source = bitmap ?: return
        val save = canvas.save()
        positionWallpaper(canvas, source)
        // Extend wallpaper pixels at the screen edge so refraction never reads an empty patch.
        canvas.drawPaint(samplePaint)
        canvas.restoreToCount(save)
        drawTint(canvas)
    }

    private fun positionWallpaper(canvas: Canvas, source: Bitmap) {
        canvas.translate((bounds.left - originX).toFloat(), (bounds.top - originY).toFloat())
        when (quarterTurns) {
            1 -> { canvas.translate(0f, source.width.toFloat()); canvas.rotate(-90f) }
            2 -> { canvas.translate(source.width.toFloat(), source.height.toFloat()); canvas.rotate(180f) }
            3 -> { canvas.translate(source.height.toFloat(), 0f); canvas.rotate(90f) }
        }
    }

    private fun drawTint(canvas: Canvas) {
        // Neutral translucent layers soften contrast without blurring foreground content.
        if (strength > 0) {
            canvas.drawColor(Color.argb(strength * 32 / 100, 16, 23, 34))
            canvas.drawColor(Color.argb(strength * 20 / 100, 235, 241, 248))
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
