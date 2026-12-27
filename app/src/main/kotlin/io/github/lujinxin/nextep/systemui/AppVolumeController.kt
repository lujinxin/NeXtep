package io.github.lujinxin.nextep.systemui

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Drawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.VolumeShaper
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.UserHandle
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.apps.LauncherAppRepository
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.logging.NeXtepLog
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Uses SystemUI's privileged playback configurations, including the full UID of each player. */
@SuppressLint("BlockedPrivateApi")
internal class AppVolumeController private constructor(private val context: Context) {
    data class Key(val uid: Int, val packageName: String)
    data class Entry(val key: Key, val label: String, val icon: Drawable, val volume: Int,
        val controllable: Boolean)
    data class SystemVolume(val min: Int, val max: Int, val index: Int, val adjustable: Boolean) {
        private val range get() = (max - min).coerceAtLeast(1)
        val muted: Boolean get() = index <= min
        val percent: Int get() = ((index - min) * 100f / range).roundToInt().coerceIn(0, 100)
        val step: Int get() = ceil(100f / range).toInt()
        fun indexFor(percent: Int): Int = min + (percent.coerceIn(0, 100) * range / 100f).roundToInt()
    }

    data class Snapshot(val available: Boolean, val entries: List<Entry>, val systemVolume: SystemVolume?)

    private data class App(val key: Key, val label: String, val icon: Drawable)
    private data class PlayerKey(val uid: Int, val id: Int)
    private data class Player(val key: PlayerKey, val proxy: Any?, val started: Boolean,
        val media: Boolean, val supportsGain: Boolean)
    private data class Group(val app: App, val players: List<Player>)

    private val audio = context.getSystemService(AudioManager::class.java)
    private val apps = LauncherAppRepository(context)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Handler(HandlerThread("NeXtep-AppVolume").apply { start() }.looper)
    private val listeners = mutableSetOf<(Snapshot) -> Unit>()
    private val metadata = mutableMapOf<Int, App>()
    private val volumes = mutableMapOf<Key, Int>()
    private val beforeMute = mutableMapOf<Key, Int>()
    private val adjustmentStarts = mutableMapOf<Key, Int>()
    private var systemAdjustmentStart: Int? = null
    private var systemBeforeMute: Int? = null
    private val applied = mutableMapOf<PlayerKey, Int>()
    private var startedPlayers = emptySet<PlayerKey>()
    private var groups = emptyMap<Key, Group>()
    private var registered = false
    private var volumeReceiverRegistered = false
    private var playbackAvailable = false
    private var readFailureLogged = false
    @Volatile private var publishVersion = 0L
    private val failedPlayers = mutableSetOf<PlayerKey>()

    private val clientUid by lazy { AudioPlaybackConfiguration::class.java.getMethod("getClientUid") }
    private val playerId by lazy { AudioPlaybackConfiguration::class.java.getMethod("getPlayerInterfaceId") }
    private val playerState by lazy { AudioPlaybackConfiguration::class.java.getMethod("getPlayerState") }
    private val playerType by lazy { AudioPlaybackConfiguration::class.java.getMethod("getPlayerType") }
    private val playerProxy by lazy { AudioPlaybackConfiguration::class.java.getMethod("getPlayerProxy") }
    private val startedState by lazy { AudioPlaybackConfiguration::class.java.getField("PLAYER_STATE_STARTED").getInt(null) }
    private val shaperTypes by lazy {
        listOf("PLAYER_TYPE_JAM_AUDIOTRACK", "PLAYER_TYPE_JAM_MEDIAPLAYER",
            "PLAYER_TYPE_SLES_AUDIOPLAYER_BUFFERQUEUE", "PLAYER_TYPE_SLES_AUDIOPLAYER_URI_FD")
            .mapNotNull { name -> runCatching { AudioPlaybackConfiguration::class.java.getField(name).getInt(null) }.getOrNull() }
            .toSet()
    }
    private val playerGain by lazy { PlayerGain() }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            refresh(configs)
        }
    }
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(VOLUME_STREAM_EXTRA, -1) == AudioManager.STREAM_MUSIC) publish()
        }
    }
    private val refreshTimer = object : Runnable {
        override fun run() {
            if (!needsRefreshTimer()) return
            refresh()
            if (needsRefreshTimer()) worker.postDelayed(this, REFRESH_MS)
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
            if (!registered) {
                registered = runCatching {
                    checkNotNull(audio).registerAudioPlaybackCallback(playbackCallback, worker)
                    true
                }.getOrElse {
                    NeXtepLog.warn("app_volume", "Playback callback unavailable", it)
                    false
                }
            }
            worker.removeCallbacks(refreshTimer)
            refreshTimer.run()
        }
    }

    fun removeObserver(listener: (Snapshot) -> Unit) {
        worker.post {
            listeners.remove(listener)
            if (listeners.isEmpty()) {
                if (volumeReceiverRegistered) {
                    context.unregisterReceiver(volumeReceiver)
                    volumeReceiverRegistered = false
                }
                stopIdleCallback()
                if (!needsRefreshTimer()) worker.removeCallbacks(refreshTimer)
            }
        }
    }

    fun refreshNow() {
        worker.post { refresh() }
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
        worker.post {
            val volume = volumes[key] ?: 100
            adjustmentStarts[key] = if (volume > 0) volume else beforeMute[key] ?: 100
        }
    }

    fun endAdjustment(key: Key) {
        worker.post { adjustmentStarts.remove(key) }
    }

    fun toggleMute(key: Key) {
        worker.post {
            val volume = volumes[key] ?: 100
            adjustmentStarts.remove(key)
            changeVolume(key, if (volume > 0) 0 else beforeMute[key] ?: 100)
        }
    }

    private fun changeVolume(key: Key, percent: Int) {
        val previous = volumes[key] ?: 100
        if (percent == previous) return
        // A player can disappear while the app switches media. Keep the user's
        // requested gain by app identity and apply it to the replacement player.
        if (percent == 0 && previous > 0) beforeMute[key] = adjustmentStarts[key] ?: previous
        if (percent == 100) volumes.remove(key) else volumes[key] = percent
        groups[key]?.players?.forEach { applyVolume(it, percent) }
        publish()
    }

    private fun refresh(configurations: List<AudioPlaybackConfiguration>? = null) {
        val result = runCatching {
            check(context.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING") ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) { "Audio playback identity unavailable" }
            // A callback can be queued before a newer synchronous read. Use the
            // current list for player ownership and the event only for lifecycle hints.
            val configs = checkNotNull(audio).activePlaybackConfigurations
            val allPlayers = configs.mapNotNull { config ->
                val uid = clientUid.invoke(config) as Int
                if (uid < 0 || uid % USER_RANGE < FIRST_APP_ID) return@mapNotNull null
                val id = playerId.invoke(config) as Int
                if (id < 0) return@mapNotNull null
                // isActive() also excludes muted players on newer Android versions.
                val started = playerState.invoke(config) == startedState
                val media = config.audioAttributes.usage in MEDIA_USAGES
                val supportsGain = (playerType.invoke(config) as Int) in shaperTypes
                Player(PlayerKey(uid, id), playerProxy.invoke(config), started, media, supportsGain)
            }
            val live = allPlayers.mapTo(mutableSetOf()) { it.key }
            applied.keys.retainAll(live)
            failedPlayers.retainAll(live)
            // If an existing player changes to a non-media usage, release our gain.
            allPlayers.filter { !it.media && it.key in applied }.forEach { applyVolume(it, 100) }
            val players = allPlayers.filter { it.media }
            val currentlyStarted = players.filter { it.started }.mapTo(mutableSetOf()) { it.key }
            val observedInactive = configurations.orEmpty().mapNotNull { config ->
                if (playerState.invoke(config) == startedState) null else
                    PlayerKey(clientUid.invoke(config) as Int, playerId.invoke(config) as Int)
            }.toSet()
            val resumed = (currentlyStarted - startedPlayers) + currentlyStarted.intersect(observedInactive)
            startedPlayers = currentlyStarted
            val byUid = players.groupBy { it.key.uid }
            metadata.keys.retainAll(byUid.keys)
            val configuredUids = volumes.keys.mapTo(mutableSetOf()) { it.uid }
            groups = byUid.mapNotNull { (uid, group) ->
                // Prepare idle/paused players of an already configured app as soon
                // as Android registers them, before a new video starts playing.
                if (group.none { it.started } && uid !in configuredUids && uid !in metadata)
                    return@mapNotNull null
                val app = metadata[uid] ?: resolveApp(uid)?.also { metadata[uid] = it }
                app?.let { it.key to Group(it, group) }
            }.toMap()
            // The dedicated shaper survives native volume updates. Restore it on
            // new players and playback restarts, without writing the system multiplier.
            groups.values.forEach { group ->
                val percent = volumes[group.app.key] ?: 100
                group.players.forEach { player ->
                    val old = applied[player.key]
                    if ((percent == 100 && old != null) || (percent != 100 && (old != percent || player.key in resumed))) {
                        applyVolume(player, percent)
                    }
                }
            }
        }
        if (result.isFailure) {
            groups = emptyMap()
            if (!readFailureLogged) {
                readFailureLogged = true
                NeXtepLog.warn("app_volume", "Unable to read privileged playback configurations", result.exceptionOrNull())
            }
        } else readFailureLogged = false
        playbackAvailable = result.isSuccess
        publish()
        stopIdleCallback()
    }

    private fun needsRefreshTimer() = listeners.isNotEmpty() ||
        (!registered && (volumes.isNotEmpty() || applied.isNotEmpty()))

    private fun stopIdleCallback() {
        if (!registered || listeners.isNotEmpty() || volumes.isNotEmpty() || applied.isNotEmpty()) return
        runCatching { checkNotNull(audio).unregisterAudioPlaybackCallback(playbackCallback) }
            .onSuccess { registered = false }
            .onFailure { NeXtepLog.warn("app_volume", "Unable to unregister playback callback", it) }
    }

    private fun applyVolume(player: Player, percent: Int) {
        val proxy = player.proxy ?: return
        if (!player.supportsGain) return
        val previous = applied[player.key]
        if (percent == 100 && previous == null) return
        runCatching {
            playerGain.apply(proxy, percent, previous != null)
            if (percent == 100) applied.remove(player.key) else applied[player.key] = percent
            failedPlayers.remove(player.key)
            if (percent == 0 || percent == 100 || previous == null) {
                NeXtepLog.debug("app_volume", "Applied mixer gain uid=${player.key.uid} id=${player.key.id} percent=$percent")
            }
        }.onFailure {
            if (failedPlayers.add(player.key)) {
                NeXtepLog.warn("app_volume", "Player gain unavailable uid=${player.key.uid} id=${player.key.id}", it)
            }
        }
    }

    /** A separate constant VolumeShaper multiplies the OS and application's own volume. */
    private class PlayerGain {
        private val apply = Class.forName("android.media.PlayerProxy").getMethod("applyVolumeShaper",
            VolumeShaper.Configuration::class.java, VolumeShaper.Operation::class.java)
        private val setId = VolumeShaper.Configuration.Builder::class.java.getMethod("setId", Int::class.javaPrimitiveType!!)
        private val operationBuilder = Class.forName("android.media.VolumeShaper\$Operation\$Builder")
        private val replaceOperation = operationBuilder.getConstructor(VolumeShaper.Operation::class.java)
            .newInstance(VolumeShaper.Operation.PLAY).let { builder ->
                operationBuilder.getMethod("replace", Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
                    .invoke(builder, SHAPER_ID, false)
                operationBuilder.getMethod("build").invoke(builder) as VolumeShaper.Operation
            }
        private val terminateOperation = operationBuilder.getConstructor().newInstance().let { builder ->
            operationBuilder.getMethod("terminate").invoke(builder)
            operationBuilder.getMethod("build").invoke(builder) as VolumeShaper.Operation
        }
        private val terminateConfiguration = VolumeShaper.Configuration::class.java
            .getDeclaredConstructor(Int::class.javaPrimitiveType!!).apply { isAccessible = true }.newInstance(SHAPER_ID)

        fun apply(proxy: Any, percent: Int, replace: Boolean) {
            if (percent == 100) {
                apply.invoke(proxy, terminateConfiguration, terminateOperation)
                return
            }
            val gain = percent / 100f
            val builder = VolumeShaper.Configuration.Builder()
                .setCurve(floatArrayOf(0f, 1f), floatArrayOf(gain, gain))
                .setDuration(1L)
            setId.invoke(builder, SHAPER_ID)
            apply.invoke(proxy, builder.build(), if (replace) replaceOperation else VolumeShaper.Operation.PLAY)
        }

        private companion object {
            // Android reserves IDs below 16 for system shapers. IDs 1–4 are
            // used for native ducking/fading/muting; app shapers start at 16.
            const val SHAPER_ID = 15
        }
    }

    private fun resolveApp(uid: Int): App? = runCatching {
        val userId = uid / USER_RANGE
        val manager = apps.contextForUser(userId)?.packageManager ?: context.packageManager
        val names = manager.getPackagesForUid(uid).orEmpty().toSet()
        // ColorOS clone users can be absent from ordinary package queries. Reuse
        // the existing catalogue's validated user, alias and badged icon in that case.
        if (userId != apps.currentUserId) {
            val candidates = names.ifEmpty { context.packageManager.getPackagesForUid(uid % USER_RANGE).orEmpty().toSet() }
            val clone = apps.load().firstOrNull { it.userId == userId && it.component.packageName in candidates }
            if (clone != null) return@runCatching App(Key(uid, clone.component.packageName), clone.label, clone.icon)
        }
        val packageName = names.firstOrNull() ?: return@runCatching null
        val info = manager.getApplicationInfo(packageName, 0)
        val label = info.loadLabel(manager).toString()
        val icon = info.loadUnbadgedIcon(manager)
        val badged = runCatching { manager.getUserBadgedIcon(icon, UserHandle.getUserHandleForUid(uid)) }
            .getOrDefault(icon)
        App(Key(uid, packageName), if (userId == apps.currentUserId) label else
            AppLanguage.string(context, R.string.app_user_label, label, userId), badged)
    }.getOrNull()

    private fun publish() {
        if (listeners.isEmpty()) return
        val entries = groups.values.filter { group -> group.players.any { it.started } }.map { group ->
            val app = group.app
            Entry(app.key, app.label, app.icon, volumes[app.key] ?: 100,
                group.players.any { it.started && it.supportsGain && it.proxy != null && it.key !in failedPlayers })
        }.sortedWith(compareBy<Entry> { it.label }.thenBy { it.key.uid })
        val systemVolume = runCatching { audio?.let(::readSystemVolume) }.getOrNull()
        val snapshot = Snapshot(playbackAvailable, entries, systemVolume)
        val version = ++publishVersion
        listeners.toList().forEach { listener -> main.post { if (version == publishVersion) listener(snapshot) } }
    }

    companion object {
        private const val USER_RANGE = 100_000
        private const val FIRST_APP_ID = 10_000
        private const val REFRESH_MS = 1_500L
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val VOLUME_STREAM_EXTRA = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private val MEDIA_USAGES = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)
        private var instance: AppVolumeController? = null

        @Synchronized
        fun get(context: Context): AppVolumeController = instance ?: AppVolumeController(
            context.applicationContext ?: context).also { instance = it }
    }
}
