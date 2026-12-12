package io.github.lujinxin.nextep.bilibili

import android.app.Application
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.os.Messenger
import android.view.inspector.WindowInspector
import io.github.lujinxin.nextep.workspace.BilibiliVideoResize as Resize
import io.github.lujinxin.nextep.workspace.ControlAreaVideoContract
import io.github.lujinxin.nextep.xposed.HookGuard
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/** Optional Bilibili scope. No player, decoder or global window layout methods are hooked. */
internal object BilibiliVideoWindowHook {
    fun install(module: XposedModule) {
        val method = Instrumentation::class.java.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val app = chain.getArg(0) as? Application
                val result = chain.proceed()
                if (app?.packageName == Resize.PACKAGE) {
                    HookGuard.run("bilibili_video") {
                        app.registerReceiver(receiver, IntentFilter(Resize.CONNECT),
                            ControlAreaVideoContract.HOST_PERMISSION, null, Context.RECEIVER_EXPORTED)
                    }
                }
                return result
            }
        })
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Resize.CONNECT || intent.`package` != Resize.PACKAGE) return
            HookGuard.run("bilibili_video") {
                val window = intent.extras?.getBinder(Resize.WINDOW) ?: return@run
                val channel = intent.getParcelableExtra(Resize.CHANNEL, Messenger::class.java) ?: return@run
                val root = WindowInspector.getGlobalWindowViews().singleOrNull { it.windowToken === window }
                    ?: return@run
                if (root.handler?.looper == Looper.getMainLooper()) {
                    BilibiliVideoWindow(root, window).connect(channel)
                }
            }
        }
    }
}
