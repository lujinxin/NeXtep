package io.github.lujinxin.nextep.systemui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.systemui.AppVolumePlayback.Id
import io.github.lujinxin.nextep.systemui.AppVolumePlayback.Player
import kotlin.math.ceil
import kotlin.math.roundToInt

/** All mixer state and Android playback calls are serialized on the volume worker. */
internal class AppVolumeController private constructor(private val context: Context) {
    data class Key(val uid: Int, val packageName: String, val playerId: Int? = null)
    data class Entry(
        val key: Key, val label: String, val icon: Drawable?, val volume: Int,
        val controllable: Boolean, val playerNumber: Int? = null, val warning: Boolean = false,
        val limited: Boolean = false,
    )
    data class SystemVolume(val min: Int, val max: Int, val index: Int, val adjustable: Boolean) {
        private val range get() = (max - min).coerceAtLeast(1)
        val muted: Boolean get() = index <= min
        val percent: Int get() = ((index - min) * 100f / range).roundToInt().coerceIn(0, 100)
        val step: Int get() = ceil(100f / range).toInt()
        fun indexFor(percent: Int): Int = min + (percent.coerceIn(0, 100) * range / 100f).roundToInt()
    }

    data class Snapshot(val available: Boolean, val entries: List<Entry>, val systemVolume: SystemVolume?)

    private data class Group(val app: Key, val players: List<Player>)

    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Handler(HandlerThread("NeXtep-AppVolume").apply { start() }.looper)
    private val listeners = mutableSetOf<(Snapshot) -> Unit>()
    private val playback = AppVolumePlayback(context)
    private val delivery = AppVolumeDelivery(playback)
    private val levels = AppVolumeLevels(context)
    private val apps = AppVolumeApps(context, worker, ::publish)
    private val numbers = mutableMapOf<Id, Int>()
    private var groups = emptyMap<Int, Group>()
    private var systemAdjustmentStart: Int? = null
    private var systemBeforeMute: Int? = null
    private var registered = false
    private var registerAfter = 0L
    private var volumeReceiverRegistered = false
    private var playbackAvailable = false
    private var readFailures = 0
    private var unresolved = false
    private var nextRefresh = Long.MAX_VALUE
    @Volatile private var lastTaskCheck = 0L
    @Volatile private var publishVersion = 0L
    @Volatile private var watchingLevels = false

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            if (monitoring()) refresh(playback.inactive(configs))
        }
    }
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(VOLUME_STREAM_EXTRA, -1) == AudioManager.STREAM_MUSIC) publish()
        }
    }
    private val removalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_PACKAGE_FULLY_REMOVED) return
            val uid = intent.getIntExtra(Intent.EXTRA_UID, -1)
            val name = intent.data?.schemeSpecificPart ?: return
            if (uid < 0 || levels.preferredPackage(uid) != name) return
            levels.forgetApp(uid, name)
            if (monitoring()) refresh() else schedule()
        }
    }
    private val timer = Runnable {
        nextRefresh = Long.MAX_VALUE
        if (monitoring()) refresh()
    }
    private val taskCheck = Runnable {
        lastTaskCheck = SystemClock.uptimeMillis()
        if (watchingLevels) refresh(reassert = true)
    }

    init {
        worker.post {
            // Process-wide, like the mixer itself. A package update keeps its settings.
            runCatching {
                val filter = IntentFilter(Intent.ACTION_PACKAGE_FULLY_REMOVED).apply { addDataScheme("package") }
                context.registerReceiver(removalReceiver, filter, null, worker, Context.RECEIVER_NOT_EXPORTED)
            }.onFailure { NeXtepLog.warn("app_volume", "Package removal listener unavailable", it) }
            levels.restore()
            if (levels.configured) refresh()
        }
    }

    fun observe(listener: (Snapshot) -> Unit) {
        worker.post {
            if (!listeners.add(listener)) return@post
            if (!volumeReceiverRegistered) {
                volumeReceiverRegistered = runCatching {
                    context.registerReceiver(volumeReceiver, IntentFilter(VOLUME_CHANGED_ACTION), null, worker,
                        Context.RECEIVER_NOT_EXPORTED)
                    true
                }.onFailure { NeXtepLog.warn("app_volume", "System volume receiver unavailable", it) }
                    .getOrDefault(false)
            }
            refresh(reassert = true)
        }
    }

    fun removeObserver(listener: (Snapshot) -> Unit) {
        worker.post {
            listeners.remove(listener)
            if (listeners.isEmpty()) {
                ++publishVersion
                if (volumeReceiverRegistered) {
                    runCatching { context.unregisterReceiver(volumeReceiver) }
                    volumeReceiverRegistered = false
                }
                schedule()
            }
        }
    }

    private fun monitoring() = listeners.isNotEmpty() || levels.configured || delivery.active

    private fun registerPlayback() {
        if (registered || SystemClock.uptimeMillis() < registerAfter) return
        runCatching {
            checkNotNull(audio).registerAudioPlaybackCallback(playbackCallback, worker)
            registered = true
        }.onFailure {
            registerAfter = SystemClock.uptimeMillis() + 30_000L
            NeXtepLog.warn("app_volume", "Playback callback unavailable", it)
        }
    }

    /** One timer for UI updates, short retries and sparse checks when the panel is closed. */
    private fun schedule() {
        watchingLevels = levels.configured || delivery.active
        if (!monitoring()) {
            worker.removeCallbacks(timer)
            worker.removeCallbacks(taskCheck)
            nextRefresh = Long.MAX_VALUE
            if (registered) {
                runCatching { checkNotNull(audio).unregisterAudioPlaybackCallback(playbackCallback) }
                    .onSuccess { registered = false }
                    .onFailure { NeXtepLog.warn("app_volume", "Unable to unregister playback callback", it) }
            }
            groups = emptyMap()
            numbers.clear()
            apps.retain(emptySet())
            return
        }
        val now = SystemClock.uptimeMillis()
        val interval = when {
            readFailures in 1..3 -> 200L * readFailures
            listeners.isNotEmpty() || !registered -> 1_500L
            unresolved || readFailures > 0 || delivery.active -> 6_000L
            else -> 30_000L
        }
        // If the last scan failed, an overdue delivery must not create a zero-delay loop.
        val due = if (readFailures > 0) now + interval
            else minOf(now + interval, delivery.nextCheck)
        if (due >= nextRefresh) return
        worker.removeCallbacks(timer)
        nextRefresh = maxOf(now + 50L, due)
        worker.postAtTime(timer, nextRefresh)
    }

    fun refreshNow() {
        worker.post { if (monitoring()) refresh() }
    }

    fun setVolume(key: Key, percent: Int) {
        worker.post { changeVolume(key, percent.coerceIn(0, 100)) }
    }

    fun beginSystemAdjustment() {
        worker.post {
            systemAdjustmentStart = runCatching {
                audio?.let(::readSystemVolume)?.takeUnless { it.muted }?.index
            }.getOrNull()
        }
    }

    fun endSystemAdjustment() {
        worker.post {
            systemAdjustmentStart = null
            publish()
        }
    }

    fun setSystemVolume(percent: Int) = changeSystemVolume { manager, volume ->
        val index = volume.indexFor(percent)
        if (index != volume.index) {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
            // A drag to zero should restore the level at touch-down, not the last tick.
            systemBeforeMute = if (index == volume.min) systemAdjustmentStart ?: volume.index else null
        }
    }

    fun toggleSystemMute() = changeSystemVolume { manager, volume ->
        val stream = AudioManager.STREAM_MUSIC
        if (!volume.muted) {
            manager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
            systemBeforeMute = volume.index
        } else {
            // Prefer Android's retained level for the current output device. A
            // stream explicitly dragged to zero may have no audible level left.
            manager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            if (manager.getStreamVolume(stream) <= volume.min) {
                val restore = (systemBeforeMute ?: (volume.min + 1)).coerceIn(volume.min + 1, volume.max)
                manager.setStreamVolume(stream, restore, 0)
            }
            systemBeforeMute = null
        }
    }

    private fun changeSystemVolume(change: (AudioManager, SystemVolume) -> Unit) {
        worker.post {
            runCatching {
                val manager = audio ?: return@runCatching
                val volume = readSystemVolume(manager)
                if (volume.adjustable) change(manager, volume)
            }.onFailure { NeXtepLog.warn("app_volume", "Unable to set system media volume", it) }
            publish()
        }
    }

    private fun readSystemVolume(manager: AudioManager): SystemVolume {
        val min = manager.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val index = if (manager.isStreamMute(AudioManager.STREAM_MUSIC)) min
            else manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return SystemVolume(min, max, index, max > min && !manager.isVolumeFixed)
    }

    fun beginAdjustment(key: Key) {
        worker.post { if (target(key) != null) levels.begin(key) }
    }

    fun endAdjustment(key: Key) {
        worker.post { levels.end(key) }
    }

    fun toggleMute(key: Key) {
        worker.post { changeVolume(key, null) }
    }

    private fun target(key: Key): Group? {
        val group = groups[key.uid] ?: return null
        if (group.app.packageName != key.packageName) return null
        // The card may still be under the finger during a track switch.
        return group.takeIf { key.playerId == null || it.players.any { p -> p.key.id == key.playerId } }
    }

    private fun changeVolume(key: Key, percent: Int?) {
        val group = target(key)
        // Finish an app gesture through a gap between tracks. Never redirect
        // a numbered card's gesture to its replacement.
        if (group == null && (key.playerId != null || listeners.isEmpty() ||
                (percent != null && !levels.adjusting(key)))) return
        val retry = percent == levels.percent(key)
        if (percent == null) levels.toggle(key) else levels.set(key, percent)
        if (group != null) {
            for (player in group.players) {
                if (key.playerId != null && key.playerId != player.key.id) continue
                delivery.update(player, levels.gain(group.app, player.key), restart = retry)
            }
        }
        publish()
        schedule()
    }

    private fun refresh(inactive: Set<Id> = emptySet(), reassert: Boolean = false) {
        registerPlayback()
        val result = runCatching {
            // Never retire a player based on a queued callback or an unsuccessful read.
            val all = playback.read()
            val live = all.mapTo(mutableSetOf()) { it.key }
            delivery.retain(live)
            val media = all.filter { it.media }
            val ids = media.mapTo(mutableSetOf()) { it.key }
            levels.retainPlayers(ids)
            numbers.keys.retainAll(ids)
            for (player in all) {
                if (!player.media) delivery.update(player, AppVolumeDelivery.UNITY)
            }

            val next = linkedMapOf<Int, Group>()
            unresolved = false
            val byUid = media.groupBy { it.key.uid }
            // Keep existing cards in place, appending only newly seen UIDs.
            for (uid in groups.keys + byUid.keys) {
                val players = byUid[uid] ?: continue
                val previous = groups[uid]
                val preferred = levels.preferredPackage(uid)
                // A live player whose owner was already checked retains that identity.
                // A wholly new set of players must pass the package check before restore.
                val retained = previous?.takeIf { old -> old.players.any { it.key in ids } }
                if (preferred == null && (listeners.isEmpty() || players.none { it.started })) {
                    // A previous terminate can still be pending, even after a change of usage.
                    for (player in players) delivery.update(player, AppVolumeDelivery.UNITY)
                    continue
                }
                val app = retained?.app ?: apps.identify(uid, preferred)
                if (app == null) {
                    unresolved = true
                    delivery.defer(players)
                    continue
                }
                next[uid] = Group(app, players)
                for (player in players) {
                    val last = retained?.players?.firstOrNull { it.key == player.key }
                    val restart = player.started && (last == null || !last.started ||
                        player.key in inactive || player.sessionId != last.sessionId ||
                        (last.proxy == null && player.proxy != null) || reassert || readFailures > 0)
                    if (restart && preferred != null && !reassert) {
                        NeXtepLog.debug("app_volume", "Player started uid=$uid player=${player.key.id} session=${player.sessionId}")
                    }
                    delivery.update(player, levels.gain(app, player.key), restart)
                }
            }
            groups = next
            apps.retain(next.keys)
        }
        if (result.isFailure) {
            if (readFailures++ == 0) {
                NeXtepLog.warn("app_volume", "Unable to read playback configurations", result.exceptionOrNull())
            }
        } else readFailures = 0
        playbackAvailable = result.isSuccess
        publish()
        schedule()
    }

    private fun entries(): List<Entry> = buildList {
        for ((uid, group) in groups) {
            val active = group.players.filter { it.started }
            if (active.isEmpty()) continue
            val app = group.app
            val info = apps.info(app)
            val volume = levels.percent(app)
            val supported = active.count { it.supportsGain }
            add(Entry(app, info.label, info.icon, volume, supported > 0 || volume != 100,
                warning = active.any { delivery.warning(it) }, limited = supported < active.size))

            // Keep the remaining numbered slider reachable if it still attenuates the app.
            if (active.size == 1 && levels.percent(app.copy(playerId = active.first().key.id)) == 100) continue
            val used = numbers.filterKeys { it.uid == uid }.values.toMutableSet()
            for (player in active.sortedBy { it.key.id }) {
                numbers.getOrPut(player.key) {
                    (1..(used.size + 1)).first { it !in used }.also { used.add(it) }
                }
            }
            for (player in active.sortedBy { numbers[it.key] }) {
                val key = app.copy(playerId = player.key.id)
                val percent = levels.percent(key)
                add(Entry(key, info.label, info.icon, percent, player.supportsGain || percent != 100,
                    numbers[player.key], delivery.warning(player), limited = !player.supportsGain))
            }
        }
    }

    private fun publish() {
        if (listeners.isEmpty()) return
        val entries = if (playbackAvailable) entries() else emptyList()
        val systemVolume = runCatching { audio?.let(::readSystemVolume) }.getOrNull()
        val snapshot = Snapshot(playbackAvailable, entries, systemVolume)
        val version = ++publishVersion
        listeners.toList().forEach { listener -> main.post { if (version == publishVersion) listener(snapshot) } }
    }

    companion object {
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val VOLUME_STREAM_EXTRA = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        @Volatile private var instance: AppVolumeController? = null

        @Synchronized
        fun get(context: Context): AppVolumeController = instance ?: AppVolumeController(
            context.applicationContext ?: context).also { instance = it }

        /** Wake only an existing mixer. Task notifications can arrive every animation frame. */
        fun onTasksChanged() {
            val mixer = instance ?: return
            if (!mixer.watchingLevels || mixer.worker.hasCallbacks(mixer.taskCheck)) return
            mixer.worker.postAtTime(mixer.taskCheck,
                maxOf(SystemClock.uptimeMillis() + 80L, mixer.lastTaskCheck + 750L))
        }
    }
}
