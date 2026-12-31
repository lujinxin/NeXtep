package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.SystemClock
import android.os.UserHandle
import io.github.lujinxin.nextep.apps.LauncherAppRepository
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.systemui.AppVolumeController.Key
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Package ownership is checked on the mixer worker. Presentation must never delay a mute. */
internal class AppVolumeApps(
    private val context: Context,
    private val worker: Handler,
    private val onChanged: () -> Unit,
) {
    data class Info(val label: String, val icon: Drawable?)
    private class Cached(val language: String, val info: Info, val retryAt: Long = Long.MAX_VALUE)

    private val apps = LauncherAppRepository(context)
    private val decorations = mutableMapOf<Key, Cached>()
    private val loader = ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()) { task ->
        Thread(task, "NeXtep-VolumeIcons")
    }

    fun identify(uid: Int, preferred: String?): Key? {
        val user = uid / USER_RANGE
        val packages = context.packageManager.names(uid).ifEmpty {
            if (user == apps.currentUserId) return null
            apps.contextForUser(user)?.packageManager?.names(uid).orEmpty().ifEmpty {
                // The primary UID alone cannot prove that a clone exists in this user.
                val clones = apps.createdClones(user)
                if (clones.isEmpty()) return null
                context.packageManager.names(uid % USER_RANGE).intersect(clones)
            }
        }
        val name = preferred?.takeIf { it in packages } ?: packages.minOrNull() ?: return null
        return Key(uid, name)
    }

    private fun PackageManager.names(uid: Int): Set<String> =
        runCatching { getPackagesForUid(uid).orEmpty().toSet() }.getOrDefault(emptySet())

    fun info(key: Key): Info {
        val language = AppLanguage.locale(context).toLanguageTag()
        val cached = decorations[key]
        if (cached != null && cached.language == language && cached.retryAt > SystemClock.uptimeMillis())
            return cached.info

        val loading = Cached(language, Info(key.packageName, null))
        decorations[key] = loading
        loader.execute {
            val loaded = runCatching { load(key) }
                .onFailure { NeXtepLog.warn("app_volume", "Cannot load player icon uid=${key.uid}", it) }
                .getOrDefault(loading.info)
            worker.post {
                // The player may have left, or the language changed, while the icon was loading.
                if (decorations[key] !== loading) return@post
                decorations[key] = Cached(language, loaded,
                    if (loaded.icon == null) SystemClock.uptimeMillis() + 30_000L else Long.MAX_VALUE)
                onChanged()
            }
        }
        return loading.info
    }

    private fun load(key: Key): Info {
        val user = key.uid / USER_RANGE
        val profile = apps.contextForUser(user)?.packageManager
        val (manager, source) = profile?.let {
            runCatching { it to it.getApplicationInfo(key.packageName, 0) }.getOrNull()
        } ?: context.packageManager.let { it to it.getApplicationInfo(key.packageName, 0) }
        val label = runCatching { source.loadLabel(manager).toString() }.getOrDefault(key.packageName)
        val icon = runCatching { source.loadUnbadgedIcon(manager) }.getOrNull()?.let {
            runCatching { manager.getUserBadgedIcon(it, UserHandle.getUserHandleForUid(key.uid)) }.getOrDefault(it)
        }
        val display = runCatching { apps.profileLabel(key.packageName, user, label) }.getOrDefault(label)
        return Info(display, icon)
    }

    fun retain(uids: Set<Int>) {
        decorations.keys.removeAll { it.uid !in uids }
    }

    private companion object {
        const val USER_RANGE = 100_000
    }
}
