package io.github.lujinxin.nextep.systemserver

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.UserHandle
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.BilibiliVideoResize as Resize

/** One optional connection per capture. Never call into an app while holding the WM lock. */
internal class BilibiliResizeLink(
    private val context: Context,
    private val handler: Handler,
    private val ownerUid: Int,
    private val window: IBinder,
) {
    private data class Panel(val width: Int, val height: Int, val fill: Boolean)

    @Volatile private var closed = false
    private var requested: Panel? = null // WM lock
    private var panel: Panel? = null // Main handler only, like the peer below.
    private var peer: Messenger? = null

    fun update(width: Int, height: Int, fill: Boolean) {
        val old = requested
        if (old != null && old.width == width && old.height == height && old.fill == fill) return
        val next = Panel(width, height, fill)
        requested = next
        handler.post {
            if (closed) return@post
            panel = next
            if (old == null) connect() else sendSize()
        }
    }

    private fun connect() {
        // Only the process that owns this exact IWindow should respond. Without the optional
        // LSPosed scope there is no receiver and the existing whole-window dock is unchanged.
        val channel = Messenger(Handler(handler.looper) { reply ->
            if (!closed && reply.what == Resize.READY && reply.sendingUid == ownerUid && peer == null) {
                peer = reply.replyTo
                sendSize()
            }
            true
        })
        val request = Intent(Resize.CONNECT).setPackage(Resize.PACKAGE)
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtras(Bundle().apply {
                putBinder(Resize.WINDOW, window)
                putParcelable(Resize.CHANNEL, channel)
            })
        runCatching { context.sendBroadcastAsUser(request, UserHandle.getUserHandleForUid(ownerUid)) }
            .onFailure { NeXtepLog.warn("control_video", "Bilibili resize connection unavailable", it) }
    }

    private fun sendSize() {
        val size = panel ?: return
        send(if (size.fill) Resize.FILL else Resize.FIT, size.width, size.height)
    }

    private fun send(command: Int, width: Int = 0, height: Int = 0) {
        val recipient = peer ?: return
        runCatching { recipient.send(Message.obtain(null, command, width, height)) }
            .onFailure { NeXtepLog.warn("control_video", "Bilibili size request unavailable", it) }
    }

    fun close() {
        closed = true
        handler.post {
            send(Resize.RELEASE)
            peer = null
        }
    }
}
