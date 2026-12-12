package io.github.lujinxin.nextep.launcher

import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal class RecentTaskLockBinding private constructor(val manager: Method, val data: Method) {
    companion object {
        // 17.5.4 and 17.6.3. The old class still exists in 17.6.3, but b() now returns
        // a boolean for the launcher overlay. Validate the entire read path before invoking it.
        fun resolve(handler: Class<*>, load: (String) -> Class<*>): RecentTaskLockBinding? =
            listOf("ti7", "uj7").firstNotNullOfOrNull { name ->
                runCatching {
                    val manager = load(name).getDeclaredMethod("b")
                    if (!Modifier.isStatic(manager.modifiers) || manager.returnType.isPrimitive) return@runCatching null
                    val data = manager.returnType.declaredMethods.singleOrNull {
                        !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == handler
                    } ?: return@runCatching null
                    manager.isAccessible = true
                    data.isAccessible = true
                    RecentTaskLockBinding(manager, data)
                }.getOrNull()
            }
    }
}
