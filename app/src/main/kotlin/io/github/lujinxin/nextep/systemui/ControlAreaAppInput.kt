package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.content.pm.PackageManager
import android.view.Display
import android.view.InputEvent
import android.view.MotionEvent
import io.github.lujinxin.nextep.logging.NeXtepLog

/** The panel receives the real touch stream. Send a copy only to the app's private display. */
internal class ControlAreaAppInput(private val context: Context) {
    private val dispatcher by lazy {
        runCatching {
            val type = Class.forName("android.hardware.input.InputManagerGlobal")
            Dispatcher(
                checkNotNull(type.getMethod("getInstance").invoke(null)) { "Input manager unavailable" },
                type.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType),
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType),
            )
        }.onFailure { NeXtepLog.warn("control_app", "App touch dispatcher unavailable", it) }.getOrNull()
    }
    private var streamDisplay: Int? = null
    private var lastEvent: MotionEvent? = null
    private var properties = emptyArray<MotionEvent.PointerProperties>()
    private var coordinates = emptyArray<MotionEvent.PointerCoords>()

    fun isAvailable(): Boolean =
        context.checkSelfPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED &&
            dispatcher != null

    /** Frame-local coordinates already account for the workspace panel's rotation. */
    fun forward(event: MotionEvent, displayId: Int, scale: Float, offsetX: Float, offsetY: Float): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            cancel()
            streamDisplay = displayId
        } else if (streamDisplay != displayId || lastEvent == null) {
            return true
        }
        val mapped = copyToDisplayCoordinates(event, scale, offsetX, offsetY)
        return try {
            if (!send(mapped, displayId)) {
                cancel()
                return false
            }
            lastEvent?.recycle()
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                lastEvent = null
                streamDisplay = null
            } else {
                lastEvent = MotionEvent.obtainNoHistory(mapped)
            }
            true
        } finally {
            mapped.recycle()
        }
    }

    fun cancel() {
        val event = lastEvent
        val displayId = streamDisplay
        lastEvent = null
        streamDisplay = null
        if (event != null) {
            event.action = MotionEvent.ACTION_CANCEL
            try {
                if (displayId != null) send(event, displayId)
            } finally {
                event.recycle()
            }
        }
    }

    private fun copyToDisplayCoordinates(
        event: MotionEvent,
        scale: Float,
        offsetX: Float,
        offsetY: Float,
    ): MotionEvent {
        val count = event.pointerCount
        if (properties.size != count) {
            properties = Array(count) { MotionEvent.PointerProperties() }
            coordinates = Array(count) { MotionEvent.PointerCoords() }
        }
        for (index in 0 until count) event.getPointerProperties(index, properties[index])
        // Building from local PointerCoords avoids copying the original window/display transform.
        val historySize = if (event.actionMasked == MotionEvent.ACTION_MOVE) event.historySize else 0
        fun populate(position: Int) {
            for (index in 0 until count) {
                val point = coordinates[index]
                if (position < historySize) event.getHistoricalPointerCoords(index, position, point)
                else event.getPointerCoords(index, point)
                point.x = point.x * scale + offsetX
                point.y = point.y * scale + offsetY
            }
        }
        populate(0)
        val mapped = MotionEvent.obtain(event.downTime,
            if (historySize == 0) event.eventTime else event.getHistoricalEventTime(0),
            event.action, count, properties, coordinates, event.metaState, event.buttonState,
            event.xPrecision * scale, event.yPrecision * scale, event.deviceId, event.edgeFlags,
            event.source, event.flags)
        for (position in 1..historySize) {
            populate(position)
            val time = if (position < historySize) event.getHistoricalEventTime(position) else event.eventTime
            mapped.addBatch(time, coordinates, event.metaState)
        }
        return mapped
    }

    private fun send(event: MotionEvent, displayId: Int): Boolean {
        if (displayId <= Display.DEFAULT_DISPLAY) return false
        val input = dispatcher ?: return false
        return runCatching {
            input.setDisplayId.invoke(event, displayId)
            input.inject.invoke(input.manager, event, 0) == true // Asynchronous input dispatch.
        }.onFailure { NeXtepLog.warn("control_app", "Unable to send touch to display=$displayId", it) }
            .getOrDefault(false)
    }

    private data class Dispatcher(val manager: Any, val inject: java.lang.reflect.Method,
        val setDisplayId: java.lang.reflect.Method)
}
