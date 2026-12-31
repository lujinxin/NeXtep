package io.github.lujinxin.nextep.systemui

import android.os.SystemClock
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.systemui.AppVolumePlayback.Id
import io.github.lujinxin.nextep.systemui.AppVolumePlayback.Player

/** Worker-confined delivery of the product of the app and individual player levels. */
internal class AppVolumeDelivery(private val playback: AppVolumePlayback) {
    private class Delivery(val gain: Int) {
        var sent = false
        var attempts = 0
        var nextCheck = 0L
        var warning = false
    }

    private val deliveries = mutableMapOf<Id, Delivery>()
    val active get() = deliveries.isNotEmpty()
    val nextCheck get() = deliveries.values.minOfOrNull { it.nextCheck } ?: Long.MAX_VALUE

    fun retain(live: Set<Id>) {
        deliveries.keys.retainAll(live)
    }

    // An unresolvable owner must not slow down retries for unrelated players.
    fun defer(players: List<Player>) {
        val retry = SystemClock.uptimeMillis() + 1_500L
        for (player in players) deliveries[player.key]?.nextCheck = retry
    }

    fun warning(player: Player) = deliveries[player.key]?.warning == true ||
        (player.supportsGain && player.proxy == null)

    fun update(player: Player, gain: Int, restart: Boolean = false) {
        val id = player.key
        val previous = deliveries[id]
        if (previous == null && (gain == UNITY || !player.supportsGain)) return
        // Discard a previous success *before* retrying, even when the target is unchanged.
        val delivery = if (previous == null || previous.gain != gain || (restart && gain != UNITY)) {
            Delivery(gain).also { deliveries[id] = it }
        } else previous
        val now = SystemClock.uptimeMillis()
        if (delivery.sent && gain == 0 && player.started && player.shaperMuted == true) {
            // This flag can also come from another shaper. It is a hint, not an
            // acknowledgement of our specific ID. A restart always resends first.
            delivery.warning = false
            delivery.attempts = 0
            delivery.nextCheck = Long.MAX_VALUE
            return
        }
        val lostMute = delivery.sent && gain == 0 && player.started &&
            player.shaperMuted == false && delivery.nextCheck == Long.MAX_VALUE
        if (!lostMute && now < delivery.nextCheck) return

        val missingMute = delivery.sent && gain == 0 && player.started && player.shaperMuted == false
        val wasWarning = delivery.warning
        val releasingAgain = gain == UNITY && delivery.sent
        delivery.sent = false
        delivery.attempts++
        val result = runCatching { playback.send(player, gain) }
        if (result.isSuccess && gain == UNITY) {
            // A terminate request has no acknowledgement either. Keep this ID
            // alive for one follow-up, even if the panel has already closed.
            if (releasingAgain) deliveries.remove(id) else {
                delivery.sent = true
                delivery.warning = false
                delivery.nextCheck = now + RECHECK_MS
            }
            return
        }

        // PlayerProxy returns void. Only record that the request was dispatched.
        delivery.sent = result.isSuccess
        delivery.warning = result.isFailure || missingMute
        if (delivery.warning && !wasWarning) {
            NeXtepLog.warn("app_volume",
                "Gain not confirmed uid=${id.uid} player=${id.id} gain=$gain", result.exceptionOrNull())
        } else if (result.isSuccess && (restart || wasWarning || previous == null)) {
            NeXtepLog.debug("app_volume", "Sent gain uid=${id.uid} player=${id.id} gain=$gain")
        }
        delivery.nextCheck = when {
            delivery.warning -> now + (RETRY_MS.getOrNull(delivery.attempts - 1) ?: RECOVERY_MS)
            !player.started -> Long.MAX_VALUE
            // One delayed pass covers players whose native track was not ready at STARTED.
            delivery.attempts == 1 -> now + RECHECK_MS
            else -> now + RECOVERY_MS
        }
    }

    companion object {
        const val UNITY = 10_000
        private val RETRY_MS = longArrayOf(150, 450, 1_200)
        private const val RECHECK_MS = 220L
        private const val RECOVERY_MS = 30_000L
    }
}
