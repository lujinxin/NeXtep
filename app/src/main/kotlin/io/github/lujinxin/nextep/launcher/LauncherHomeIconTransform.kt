package io.github.lujinxin.nextep.launcher

import io.github.lujinxin.nextep.workspace.WorkspaceGeometry

/** Maps Launcher layout coordinates to the display coordinates used by app surfaces. */
internal class LauncherHomeIconTransform(
    private val scaleX: Float,
    private val scaleY: Float,
    private val offsetX: Float,
    private val offsetY: Float,
) {
    val isValid: Boolean
        get() = scaleX.isFinite() && scaleY.isFinite() && scaleX > 0f && scaleY > 0f &&
            offsetX.isFinite() && offsetY.isFinite()

    fun toDisplayX(x: Float): Float = x * scaleX + offsetX
    fun toDisplayY(y: Float): Float = y * scaleY + offsetY
    fun toLauncherX(x: Float): Float = (x - offsetX) / scaleX
    fun toLauncherY(y: Float): Float = (y - offsetY) / scaleY

    companion object {
        fun fromWorkspace(geometry: WorkspaceGeometry, layerLeft: Float, layerTop: Float): LauncherHomeIconTransform {
            val scale = geometry.contentScale
            return LauncherHomeIconTransform(
                scale, scale, geometry.contentTranslationX + layerLeft * scale,
                geometry.contentTranslationY + layerTop * scale,
            )
        }
    }
}
