package io.github.lujinxin.nextep.systemserver

import android.graphics.Rect
import android.os.SystemClock
import android.view.SurfaceControl
import android.view.WindowManager
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.SystemServerWorkspaceBridge
import java.util.function.Consumer

/** Accessed under the WM lock, from ActivityRecord and display 0's surface pass. */
internal class BilibiliSlotOverlayGuard {
    private class Move(val task: Any, val destination: Any, val deadline: Long, val existing: Set<Any>)
    private val moves = mutableMapOf<Int, Move>()
    private val deferred = mutableMapOf<Any, SurfaceControl>()

    fun begin(display: Any, task: Any, destination: Any, uid: Int): Long? {
        val now = SystemClock.uptimeMillis()
        val current = moves[uid]
        if (current != null && current.task === task && current.destination === destination &&
            now < current.deadline
        ) return null

        val existing = mutableSetOf<Any>()
        forEachOverlay(display) { window, owner ->
            // A retained but invisible player can be reused when the app loses focus.
            if (owner == uid && !isDeferred(window) && visible(window)) existing.add(window)
        }
        // The live player can first appear several frames AFTER the slot swap finishes.
        val deadline = now + 750L
        moves[uid] = Move(task, destination, deadline, existing)
        return deadline
    }

    fun isDeferred(window: Any): Boolean = deferred.containsKey(window)

    fun prepare(display: Any, transaction: SurfaceControl.Transaction) {
        if (moves.isEmpty() && deferred.isEmpty()) return
        val geometry = SystemServerWorkspaceBridge.observedActiveGeometry()
        val now = SystemClock.uptimeMillis()
        moves.entries.removeIf { (_, move) ->
            geometry == null || now >= move.deadline ||
                ControlVideoReflect.call(move.task, "getDisplayContent") !== move.destination
        }

        val held = mutableSetOf<Any>()
        if (moves.isNotEmpty() && geometry != null) {
            runCatching {
                forEachOverlay(display) { window, uid ->
                    val move = moves[uid] ?: return@forEachOverlay
                    if (window in move.existing || (!isDeferred(window) && !visible(window))) return@forEachOverlay
                    val frame = ControlVideoReflect.call(window, "getFrame") as? Rect ?: return@forEachOverlay
                    if (frame.width() !in 2 until geometry.screenWidth ||
                        frame.height() !in 2 until geometry.screenHeight
                    ) return@forEachOverlay
                    val surface = surfaceOf(window) ?: return@forEachOverlay
                    // Hide in the same transaction as the first buffer. Never close
                    // the player or send input to the live room in the slot.
                    transaction.setVisibility(surface, false)
                    deferred[window] = surface
                    held.add(window)
                }
            }.onFailure {
                moves.clear()
                held.clear()
                NeXtepLog.warn("slot_video_overlay", "Cannot defer automatic player", it)
            }
        }
        deferred.entries.removeIf { (window, surface) ->
            if (window in held) return@removeIf false
            // Never show a removed window, a replacement surface or a hidden child.
            if (surface.isValid && surfaceOf(window) === surface && visible(window)) {
                transaction.setVisibility(surface, true)
            }
            true
        }
    }

    private fun visible(window: Any): Boolean = ControlVideoReflect.call(window, "isVisible") == true

    private fun surfaceOf(window: Any): SurfaceControl? =
        (ControlVideoReflect.call(window, "getSurfaceControl") as? SurfaceControl)?.takeIf { it.isValid }

    private fun forEachOverlay(display: Any, visit: (Any, Int) -> Unit) {
        ControlVideoReflect.callRequired(display, "forAllWindows", Consumer<Any> { window ->
            val attrs = ControlVideoReflect.field(window, "mAttrs") as? WindowManager.LayoutParams ?: return@Consumer
            if (attrs.type != WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY ||
                attrs.packageName != NativeVideoWindowControls.BILIBILI_PACKAGE
            ) return@Consumer
            val uid = ControlVideoReflect.field(window, "mOwnerUid") as? Int ?: return@Consumer
            visit(window, uid)
        }, true)
    }
}
