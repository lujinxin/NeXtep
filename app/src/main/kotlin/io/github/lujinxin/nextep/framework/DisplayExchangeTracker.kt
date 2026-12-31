package io.github.lujinxin.nextep.framework

import java.util.concurrent.ConcurrentHashMap

/** Shell can report the move long after the task is already on its new display. */
internal class DisplayExchangeTracker(private val durationMs: Long) {
    private class Move(val destination: Int, val until: Long)
    private val moves = ConcurrentHashMap<Int, Move>()

    fun mark(taskId: Int, destination: Int, now: Long) {
        moves.entries.removeIf { it.value.until < now }
        moves[taskId] = Move(destination, now + durationMs)
    }

    fun cancel(taskId: Int) {
        moves.remove(taskId)
    }

    fun active(taskId: Int, now: Long): Boolean = moves[taskId]?.let { now <= it.until } == true

    fun hasMoveAwayFrom(displayId: Int, now: Long): Boolean =
        moves.values.any { it.destination != displayId && now <= it.until }

    // Keep recognizing the exchange for Shell, but let the confirmed destination
    // fit its first frame immediately. Neither intent nor observation alone suffices.
    fun canFit(taskId: Int, observedDisplay: Int, targetDisplay: Int, now: Long): Boolean {
        if (observedDisplay != targetDisplay) return false
        val move = moves[taskId] ?: return true
        return now > move.until || move.destination == targetDisplay
    }
}
