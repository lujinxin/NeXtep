package io.github.lujinxin.nextep.display

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.view.Surface
import io.github.lujinxin.nextep.framework.VirtualDisplayFlagsCompat
import io.github.lujinxin.nextep.logging.NeXtepLog

internal const val CONTROL_AREA_APP_DISPLAY_NAME = "NeXtep-control-game"

class VirtualDisplayFactory(context: Context) {
    private val displayManager = context.getSystemService(DisplayManager::class.java)

    fun create(index: Int, geometry: SlotGeometry, surface: Surface): Result<VirtualDisplay> =
        createDisplay("NeXtep-slot-$index", geometry, surface, supportsTouch = false)

    internal fun createControlAreaApp(geometry: SlotGeometry, surface: Surface): Result<VirtualDisplay> =
        createDisplay(CONTROL_AREA_APP_DISPLAY_NAME, geometry, surface, supportsTouch = true)

    private fun createDisplay(
        name: String,
        geometry: SlotGeometry,
        surface: Surface,
        supportsTouch: Boolean,
    ): Result<VirtualDisplay> =
        runCatching {
            val manager = checkNotNull(displayManager) { "DisplayManager unavailable" }
            var lastFailure: Throwable? = null
            VirtualDisplayFlagsCompat.resolveCandidates(supportsTouch).forEach { flags ->
                try {
                    // Preview displays need no 120/144 Hz mode simply because
                    // the physical display is fast. The main display stays native.
                    val config = VirtualDisplayConfig.Builder(name,
                        geometry.width, geometry.height, geometry.densityDpi)
                        .setSurface(surface)
                        .setFlags(flags.value)
                        .setRequestedRefreshRate(60f)
                        .build()
                    val display = manager.createVirtualDisplay(config)
                    if (display != null) return@runCatching display
                    lastFailure = IllegalStateException("DisplayManager returned null flags=${flags.names}")
                } catch (error: Throwable) {
                    lastFailure = error
                    NeXtepLog.warn(
                        "virtual_display",
                        "Candidate rejected name=$name flags=${flags.names}",
                        error,
                    )
                }
            }
            throw lastFailure ?: IllegalStateException("No VirtualDisplay flag candidate")
        }.onSuccess { display ->
            NeXtepLog.info(
                "virtual_display",
                "Created name=$name displayId=${display.display.displayId} geometry=$geometry",
            )
        }.onFailure { error ->
            NeXtepLog.error("virtual_display", "Creation failed name=$name geometry=$geometry", error)
        }
}
