package io.github.lujinxin.nextep.trigger

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import io.github.lujinxin.nextep.logging.NeXtepLog

/** Only a confirmed repair can enable this one switch. No setting names or values cross the IPC boundary. */
internal object BannerNotificationContract {
    private const val QUERY = "io.github.lujinxin.nextep.action.QUERY_NOTIFICATION_BANNERS"
    private const val REPAIR = "io.github.lujinxin.nextep.action.REPAIR_NOTIFICATION_BANNERS"
    private const val DEADLINE = "io.github.lujinxin.nextep.extra.BANNER_REPAIR_DEADLINE"
    private const val KEY = "heads_up_notifications_enabled"
    private const val TIMEOUT_MS = 3_000L

    enum class Status(val code: Int) {
        ENABLED(1), DISABLED(2), RESTORED(3), UNKNOWN(4), FAILED(5), UNAVAILABLE(0)
    }

    fun register(context: Context, handler: Handler) {
        val filter = IntentFilter(QUERY).apply { addAction(REPAIR) }
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!isOrderedBroadcast || sentFromPackage != TriggerBroadcastContract.MODULE_PACKAGE) return
                val repair = when (intent.action) {
                    QUERY -> false
                    REPAIR -> true
                    else -> return
                }
                resultCode = runCatching {
                    val uid = context.packageManager.getApplicationInfo(TriggerBroadcastContract.MODULE_PACKAGE, 0).uid
                    if (uid != sentFromUid) return
                    val deadline = if (repair) intent.getLongExtra(DEADLINE, 0L) else null
                    inspect(context, deadline)
                }.onFailure {
                    NeXtepLog.warn("notification_banners", "Unable to access the global banner switch", it)
                }.getOrDefault(if (repair) Status.FAILED else Status.UNKNOWN).code
            }
        }, filter, TriggerBroadcastContract.CONTROL_PERMISSION, handler, Context.RECEIVER_EXPORTED)
    }

    private fun inspect(context: Context, repairDeadline: Long?): Status {
        val resolver = context.contentResolver
        val current = Settings.Global.getString(resolver, KEY)
        if (current == "1") return Status.ENABLED
        if (current != "0") return Status.UNKNOWN
        if (repairDeadline == null) return Status.DISABLED
        // A queued request may arrive after the settings page has already timed out.
        if (SystemClock.elapsedRealtime() >= repairDeadline) return Status.FAILED
        val written = Settings.Global.putInt(resolver, KEY, 1)
        return if (written && Settings.Global.getString(resolver, KEY) == "1") Status.RESTORED else Status.FAILED
    }

    fun check(context: Context, result: (Status) -> Unit) = request(context, QUERY, result)

    fun repair(context: Context, result: (Status) -> Unit) = request(context, REPAIR, result)

    private fun request(context: Context, action: String, result: (Status) -> Unit) {
        val handler = Handler(Looper.getMainLooper())
        var completed = false
        fun finish(status: Status) {
            if (completed) return
            completed = true
            result(status)
        }
        val timeout = Runnable { finish(if (action == REPAIR) Status.FAILED else Status.UNAVAILABLE) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                handler.removeCallbacks(timeout)
                finish(Status.entries.firstOrNull { it.code == resultCode } ?: Status.UNAVAILABLE)
            }
        }
        val intent = Intent(action).setPackage(TriggerBroadcastContract.SYSTEM_UI_PACKAGE)
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
        if (action == REPAIR) intent.putExtra(DEADLINE, SystemClock.elapsedRealtime() + TIMEOUT_MS)
        handler.postDelayed(timeout, TIMEOUT_MS)
        runCatching {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            context.applicationContext.sendOrderedBroadcast(
                intent, null, options, receiver, handler, Status.UNAVAILABLE.code, null, null,
            )
        }.onFailure {
            handler.removeCallbacks(timeout)
            finish(Status.UNAVAILABLE)
        }
    }
}
