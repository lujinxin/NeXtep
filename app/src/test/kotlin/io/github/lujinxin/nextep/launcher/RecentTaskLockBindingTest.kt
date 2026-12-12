package io.github.lujinxin.nextep.launcher

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RecentTaskLockBindingTest {
    private object Handler
    private object Manager {
        fun c() = Handler
    }
    private object Access {
        @JvmStatic fun b() = Manager
    }
    private object Overlay {
        @JvmStatic fun b() = false
    }
    private object Unrelated {
        @JvmStatic fun b() = Any()
    }

    private fun resolve(vararg types: Pair<String, Class<*>>): RecentTaskLockBinding? {
        val classes = mapOf(*types)
        return RecentTaskLockBinding.resolve(Handler::class.java) { classes[it] ?: throw ClassNotFoundException(it) }
    }

    @Test fun originalLauncherCanReadWithoutOptionalToggleOrNotificationMethods() {
        val binding = checkNotNull(resolve("ti7" to Access::class.java))
        assertSame(Handler, binding.data.invoke(binding.manager.invoke(null)))
    }

    @Test fun launcher1763SkipsReusedOverlayNameAndReadsTheNativeSingleton() {
        val binding = checkNotNull(resolve("ti7" to Overlay::class.java, "uj7" to Access::class.java))
        assertSame(Manager, binding.manager.invoke(null))
        assertSame(Handler, binding.data.invoke(Manager))
    }

    @Test fun unknownDesktopCannotSupplyAnUnlockedDefault() {
        assertNull(resolve("ti7" to Unrelated::class.java))
        assertNull(resolve())
    }
}
