package io.github.lujinxin.nextep.systemserver

import android.media.session.MediaSession
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.WeakHashMap

/** Observes playback records that may be absent from the active-session list. */
internal object ControlAreaVideoMediaSessions {
    // Keep only weak references. A session token's local binder can retain the record.
    private val records = WeakHashMap<Any, Unit>()

    fun install(module: XposedModule, classLoader: ClassLoader) {
        val service = classLoader.loadClass("com.android.server.media.MediaSessionService")
        val recordClass = classLoader.loadClass("com.android.server.media.MediaSessionRecord")
        val callbacks = service.declaredMethods.filter { method ->
            method.name == "onSessionPlaybackStateChanged" &&
                method.parameterTypes.firstOrNull()?.isAssignableFrom(recordClass) == true
        }
        check(callbacks.isNotEmpty()) { "No compatible media playback callback" }
        for (callback in callbacks) {
            module.hook(callback.apply { isAccessible = true }).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    runCatching {
                        val record = chain.getArg(0)
                        if (record != null && recordClass.isInstance(record)) {
                            synchronized(records) { records[record] = Unit }
                        }
                    }
                    return result
                }
            })
        }
    }

    fun tokensFor(packageName: String, ownerUid: Int): List<MediaSession.Token> {
        val observed = synchronized(records) { ArrayList(records.keys) }
        return observed.mapNotNull { record ->
            if (ControlVideoReflect.call(record, "getUid") != ownerUid ||
                ControlVideoReflect.call(record, "getPackageName") != packageName ||
                ControlVideoReflect.call(record, "isClosed") != false) return@mapNotNull null
            ControlVideoReflect.call(record, "getSessionToken") as? MediaSession.Token
        }
    }
}
