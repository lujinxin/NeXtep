package io.github.lujinxin.nextep.systemui

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.VolumeShaper

/** Privileged playback access from the SystemUI volume worker. */
@SuppressLint("BlockedPrivateApi")
internal class AppVolumePlayback(private val context: Context) {
    data class Id(val uid: Int, val id: Int)
    data class Player(
        val key: Id,
        val proxy: Any?,
        val started: Boolean,
        val media: Boolean,
        val supportsGain: Boolean,
        val sessionId: Int?,
        // Android reports all shapers together. This is a hint, never proof of ownership.
        val shaperMuted: Boolean?,
    )

    private val configClass = AudioPlaybackConfiguration::class.java
    private val clientUid by lazy { configClass.getMethod("getClientUid") }
    private val playerId by lazy { configClass.getMethod("getPlayerInterfaceId") }
    private val playerState by lazy { configClass.getMethod("getPlayerState") }
    private val playerType by lazy { configClass.getMethod("getPlayerType") }
    private val startedState by lazy { configClass.getField("PLAYER_STATE_STARTED").getInt(null) }
    private val playerProxy by lazy { runCatching { configClass.getMethod("getPlayerProxy") }.getOrNull() }
    private val sessionId by lazy { runCatching { configClass.getMethod("getSessionId") }.getOrNull() }
    private val mutedBy by lazy { runCatching { configClass.getMethod("getMutedBy") }.getOrNull() }
    private val shaperFlag by lazy {
        runCatching { configClass.getField("MUTED_BY_VOLUME_SHAPER").getInt(null) }.getOrNull()
    }
    private val shaperTypes by lazy {
        listOf("PLAYER_TYPE_JAM_AUDIOTRACK", "PLAYER_TYPE_JAM_MEDIAPLAYER",
            "PLAYER_TYPE_SLES_AUDIOPLAYER_BUFFERQUEUE", "PLAYER_TYPE_SLES_AUDIOPLAYER_URI_FD")
            .mapNotNull { name -> runCatching { configClass.getField(name).getInt(null) }.getOrNull() }
            .toSet()
    }
    private val writer by lazy { GainWriter() }

    private fun key(config: AudioPlaybackConfiguration): Id? {
        val uid = clientUid.invoke(config) as Int
        if (uid < 0 || uid % USER_RANGE < FIRST_APP_ID) return null
        val id = playerId.invoke(config) as Int
        return if (id >= 0) Id(uid, id) else null
    }

    /** Only a successful current snapshot may retire players. Include non-media for gain cleanup. */
    fun read(): List<Player> {
        check(context.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING") ==
            PackageManager.PERMISSION_GRANTED) { "Audio playback identity unavailable" }
        val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
        return audio.activePlaybackConfigurations.mapNotNull { config ->
            val id = key(config) ?: return@mapNotNull null
            Player(
                key = id,
                proxy = runCatching { playerProxy?.invoke(config) }.getOrNull(),
                // isActive() can exclude a player precisely because it is muted.
                started = playerState.invoke(config) == startedState,
                media = config.audioAttributes.usage in MEDIA_USAGES,
                supportsGain = (playerType.invoke(config) as Int) in shaperTypes,
                sessionId = runCatching { sessionId?.invoke(config) as? Int }.getOrNull()?.takeIf { it > 0 },
                shaperMuted = runCatching {
                    val mask = shaperFlag ?: return@runCatching null
                    val reasons = mutedBy?.invoke(config) as? Int ?: return@runCatching null
                    (reasons and mask) != 0
                }.getOrNull(),
            )
        }
    }

    /** A queued pause can reveal a restart even when the live read already sees STARTED again. */
    fun inactive(configurations: List<AudioPlaybackConfiguration>): Set<Id> =
        configurations.mapNotNullTo(mutableSetOf()) { config ->
            runCatching {
                if (playerState.invoke(config) == startedState) null else key(config)
            }.getOrNull()
        }

    /** Gain is the product of two integer percentages. The proxy only acknowledges dispatch. */
    fun send(player: Player, gain: Int) {
        require(gain in 0..UNITY)
        check(player.supportsGain || gain == UNITY) { "Player does not support volume shaping" }
        writer.send(checkNotNull(player.proxy) { "Player proxy unavailable" }, gain)
    }

    private class GainWriter {
        private val applyShaper = Class.forName("android.media.PlayerProxy").getMethod("applyVolumeShaper",
            VolumeShaper.Configuration::class.java, VolumeShaper.Operation::class.java)
        private val setId = VolumeShaper.Configuration.Builder::class.java
            .getMethod("setId", Int::class.javaPrimitiveType!!)
        private val terminateOperation = Class.forName("android.media.VolumeShaper\$Operation\$Builder").let { type ->
            val builder = type.getConstructor().newInstance()
            type.getMethod("terminate").invoke(builder)
            type.getMethod("build").invoke(builder) as VolumeShaper.Operation
        }
        private val terminateConfiguration = VolumeShaper.Configuration::class.java
            .getDeclaredConstructor(Int::class.javaPrimitiveType!!).apply { isAccessible = true }.newInstance(SHAPER_ID)

        fun send(proxy: Any, gain: Int) {
            if (gain == UNITY) {
                applyShaper.invoke(proxy, terminateConfiguration, terminateOperation)
                return
            }
            val scale = gain.toFloat() / UNITY
            val builder = VolumeShaper.Configuration.Builder()
                .setCurve(floatArrayOf(0f, 1f), floatArrayOf(scale, scale))
                .setDuration(1L)
            // A full curve with the same ID replaces our previous curve, including after a retry.
            setId.invoke(builder, SHAPER_ID)
            applyShaper.invoke(proxy, builder.build(), VolumeShaper.Operation.PLAY)
        }
    }

    private companion object {
        const val USER_RANGE = 100_000
        const val FIRST_APP_ID = 10_000
        const val UNITY = 10_000
        // Keep clear of Android's 0..15 system IDs and the player's sequential app IDs.
        const val SHAPER_ID = 0x4E585450
        val MEDIA_USAGES = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)
    }
}
