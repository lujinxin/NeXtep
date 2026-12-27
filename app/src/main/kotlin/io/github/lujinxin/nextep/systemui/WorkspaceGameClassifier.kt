package io.github.lujinxin.nextep.systemui

import android.app.GameManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

internal class WorkspaceGameClassifier(private val context: Context) {
    private val gameManager by lazy {
        runCatching { context.getSystemService(GameManager::class.java) }.getOrNull()
    }
    private val gameModeMethod by lazy {
        runCatching { gameManager?.javaClass?.getMethod("getGameMode", String::class.java) }.getOrNull()
    }

    @Suppress("DEPRECATION")
    fun isGame(packageName: String): Boolean {
        val application = runCatching {
            context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        }.getOrNull()
        if (application?.category == ApplicationInfo.CATEGORY_GAME ||
            (application != null && application.flags and ApplicationInfo.FLAG_IS_GAME != 0)
        ) return true
        // Query the app's game mode, not SystemUI's mode.
        val mode = runCatching { gameModeMethod?.invoke(gameManager, packageName) as? Int }.getOrNull()
        return mode != null && mode != GameManager.GAME_MODE_UNSUPPORTED
    }
}
