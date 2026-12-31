package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.provider.Settings
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.systemui.AppVolumeController.Key
import io.github.lujinxin.nextep.systemui.AppVolumePlayback.Id

/** User choices only. No playback or delivery state is used to infer a slider's value. */
internal class AppVolumeLevels(private val context: Context) {
    private data class Level(val percent: Int, val restore: Int)

    private val levels = mutableMapOf<Key, Level>()
    private val adjustments = mutableMapOf<Key, Int>()
    private val preferences by lazy { openStore(context) }
    private val boot by lazy {
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }
            .getOrNull()
    }

    val configured get() = levels.isNotEmpty()
    fun preferredPackage(uid: Int) = levels.keys.firstOrNull { it.uid == uid }?.packageName
    fun percent(key: Key) = levels[key]?.percent ?: 100
    fun gain(app: Key, id: Id) = percent(app) * percent(app.copy(playerId = id.id))

    fun begin(key: Key) {
        adjustments[key] = levels[key]?.restore ?: 100
    }

    fun adjusting(key: Key) = key in adjustments

    fun end(key: Key) {
        if (adjustments.remove(key) != null) save(key)
    }

    fun toggle(key: Key) {
        adjustments.remove(key)
        set(key, if (percent(key) == 0) levels[key]?.restore ?: 100 else 0)
    }

    fun set(key: Key, percent: Int) {
        val restore = if (percent > 0) percent else adjustments[key] ?: levels[key]?.restore ?: 100
        if (percent == 100) levels.remove(key) else levels[key] = Level(percent, restore)
        // Avoid a preferences write for every pixel of a drag. Save mute immediately.
        if (key !in adjustments || percent == 0) save(key)
    }

    // Player IDs only have meaning while the corresponding player exists. Never let
    // the volume of a numbered slider become the app's default for new players.
    fun retainPlayers(live: Set<Id>) {
        fun expired(key: Key) = key.playerId?.let { Id(key.uid, it) !in live } == true
        forget(::expired)
    }

    fun forgetApp(uid: Int, packageName: String) {
        forget { it.uid == uid && it.packageName == packageName }
    }

    private fun forget(matches: (Key) -> Boolean) {
        adjustments.keys.removeAll(matches)
        levels.keys.filter(matches).forEach { key ->
            levels.remove(key)
            save(key)
        }
    }

    fun restore() {
        runCatching {
            val store = preferences
            for ((name, raw) in store.all) {
                val parts = name.split(':')
                val uid = parts.firstOrNull()?.toIntOrNull()
                val player = parts.getOrNull(2)?.toIntOrNull()
                val encoded = raw as? Int
                // App keys survive restarts. A surviving player can be reattached
                // after SystemUI restarts, but never carry its ID across a reboot.
                if (uid == null || uid < 0 || parts.getOrNull(1).isNullOrBlank() ||
                    !(parts.size == 2 || (parts.size == 4 && player != null && boot != null &&
                        parts[3].toIntOrNull() == boot)) ||
                    encoded == null || encoded !in -100..99 || encoded == 0) {
                    store.edit().remove(name).apply()
                    continue
                }
                // A negative value stores the level to restore when unmuting.
                levels[Key(uid, parts[1], player)] = Level(encoded.coerceAtLeast(0), kotlin.math.abs(encoded))
            }
        }.onFailure { NeXtepLog.warn("app_volume", "Unable to restore mixer preferences", it) }
    }

    private fun save(key: Key) {
        runCatching {
            val name = "${key.uid}:${key.packageName}" + (key.playerId?.let {
                ":$it:${boot ?: return}"
            } ?: "")
            val level = levels[key]
            val editor = preferences.edit()
            if (level == null) editor.remove(name)
            else editor.putInt(name, if (level.percent == 0) -level.restore else level.percent)
            editor.apply()
        }.onFailure { NeXtepLog.warn("app_volume", "Unable to save mixer preference", it) }
    }

    companion object {
        fun hasSaved(context: Context) = openStore(context).all.isNotEmpty()

        private fun openStore(context: Context) = context.createDeviceProtectedStorageContext()
            .getSharedPreferences("nextep_app_volume_v1", Context.MODE_PRIVATE)
    }
}
