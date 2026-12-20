package io.github.lujinxin.nextep.framework

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.trigger.TriggerBroadcastContract

object UserTargetedActivityLauncher {
    private const val OPLUS_FLAG_MULTI_APP_SKIP_CHOOSER = 0x800

    fun start(context: Context, source: Intent, options: Bundle? = null): Result<Unit> = runCatching {
        val targetUser = source.getParcelableExtra(
            TriggerBroadcastContract.EXTRA_TARGET_USER,
            UserHandle::class.java,
        )
        val intent = Intent(source).apply {
            removeExtra(TriggerBroadcastContract.EXTRA_TARGET_USER)
            if (targetUser != null) {
                val userId = checkNotNull(TaskInfoCompat.userIdentifier(targetUser)) { "Unknown target user" }
                check(userId >= 0) { "Invalid target user" }
                // Keep this identity through OEM launchers and the system resolver.
                // Starting the resolver as a clone alone does not pin its selected tab.
                putExtra(TriggerBroadcastContract.EXTRA_TARGET_USER_ID, userId)
                putExtra(TriggerBroadcastContract.EXTRA_BYPASS_MULTI_APP_CHOOSER, true)
                if (action == Intent.ACTION_MAIN && hasCategory(Intent.CATEGORY_LAUNCHER) && component != null) {
                    skipColorOsMultiAppChooser(this, userId)
                }
            }
        }
        if (targetUser == null || targetUser == Process.myUserHandle()) {
            context.startActivity(intent, options)
            return@runCatching
        }
        val method = Context::class.java.getMethod(
            "startActivityAsUser",
            Intent::class.java,
            Bundle::class.java,
            UserHandle::class.java,
        )
        method.invoke(context, intent, options, targetUser)
    }

    private fun skipColorOsMultiAppChooser(intent: Intent, userId: Int) {
        runCatching {
            val type = Class.forName("com.oplus.content.OplusIntent")
            val flags = type.getMethod("getOplusFlags", Intent::class.java).invoke(null, intent) as Int
            type.getMethod("setOplusFlags", Intent::class.java, Int::class.javaPrimitiveType)
                .invoke(null, intent, flags or OPLUS_FLAG_MULTI_APP_SKIP_CHOOSER)
            NeXtepLog.info("multi_app_resolver", "Requested direct launch component=${intent.component} user=$userId")
        }.onFailure { error ->
            // Keep the explicit-user resolver handoff available on other OEM versions.
            if (error !is ClassNotFoundException) {
                NeXtepLog.warn("multi_app_resolver", "Unable to set the ColorOS chooser flag", error)
            }
        }
    }
}
