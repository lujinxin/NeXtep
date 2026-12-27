package io.github.lujinxin.nextep.workspace

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.ResultReceiver
import io.github.lujinxin.nextep.trigger.TriggerBroadcastContract

/** Request only the existing desktop wallpaper frame, never a screenshot of the display. */
internal object HomeWallpaperFrame {
    const val ACTION = "io.github.lujinxin.nextep.action.HOME_WALLPAPER_FRAME"
    // The wallpaper engine can still be resizing after the first portrait HOME frame.
    const val SETTLE_MS = 260L
    private const val REPLY = "reply"
    private const val FRAME = "wallpaper"

    fun request(context: Context, handler: Handler, receive: (Bitmap) -> Unit) {
        val reply = object : ResultReceiver(handler) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                resultData?.getParcelable(FRAME, Bitmap::class.java)?.let(receive)
            }
        }
        context.sendBroadcast(
            Intent(ACTION).setPackage(TriggerBroadcastContract.SYSTEM_UI_PACKAGE)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(REPLY, reply),
            null,
            BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
        )
    }

    fun verifiedReply(context: Context, receiver: BroadcastReceiver, intent: Intent): ResultReceiver? {
        val home = receiver.sentFromPackage ?: return null
        if (!RecentTaskSelectionContract.supportsLauncher(home) ||
            !RecentTaskLockContract.isFrom(context, receiver, home) ||
            TriggerBroadcastContract.resolveHomePackage(context) != home
        ) return null
        return intent.getParcelableExtra(REPLY, ResultReceiver::class.java)
    }

    fun send(reply: ResultReceiver, bitmap: Bitmap) {
        // Only the callback travels in the broadcast. Send read-only shared pixels
        // on its private Binder channel, off both processes' UI threads.
        reply.send(1, Bundle().apply { putParcelable(FRAME, bitmap.asShared()) })
    }
}
