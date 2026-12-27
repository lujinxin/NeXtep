package io.github.lujinxin.nextep.systemui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.View
import com.qyin.liquidglass.GlassLens
import kotlin.math.roundToInt

/** One immutable picture patch shared by the controls above an owned media surface. UI thread only. */
internal class WorkspaceSceneBackdrop(private val host: View) {
    private class Frame(val sharp: Bitmap, val frosted: Bitmap, val textureToHost: Matrix)
    private var frame: Frame? = null

    fun publish(bitmap: Bitmap, textureToHost: Matrix, viewWidth: Float, viewHeight: Float) {
        val cell = 18f * host.resources.displayMetrics.density
        val width = (viewWidth / cell).roundToInt().coerceIn(1, bitmap.width)
        val height = (viewHeight / cell).roundToInt().coerceIn(1, bitmap.height)
        val frosted = Bitmap.createScaledBitmap(bitmap, width, height, true)
        frame = Frame(bitmap, frosted, textureToHost)
    }

    fun clear() {
        frame = null
    }

    fun sourceFor(view: View): () -> GlassLens.Atlas? {
        val viewToHost = Matrix()
        val hostToView = Matrix()
        val textureToView = Matrix()
        val previousTransform = Matrix()
        var previousFrame = java.lang.ref.WeakReference<Frame>(null)
        // The renderer retains the textures. This cache can be reclaimed when the view stops drawing.
        var atlas = java.lang.ref.WeakReference<GlassLens.Atlas>(null)
        return source@{
            val current = frame ?: return@source null
            viewToHost.reset()
            var child = view
            while (child !== host) {
                val parent = child.parent as? View ?: return@source null
                viewToHost.postConcat(child.matrix)
                viewToHost.postTranslate((child.left - parent.scrollX).toFloat(),
                    (child.top - parent.scrollY).toFloat())
                child = parent
            }
            if (!viewToHost.invert(hostToView)) return@source null
            val cached = atlas.get()
            if (cached != null && previousFrame.get() === current && previousTransform == hostToView) {
                return@source cached
            }
            textureToView.setConcat(hostToView, current.textureToHost)
            GlassLens.Atlas(current.sharp, current.frosted, textureToView).also {
                previousFrame = java.lang.ref.WeakReference(current)
                previousTransform.set(hostToView)
                atlas = java.lang.ref.WeakReference(it)
            }
        }
    }
}
