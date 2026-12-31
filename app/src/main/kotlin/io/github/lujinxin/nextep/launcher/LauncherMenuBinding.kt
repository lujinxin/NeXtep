package io.github.lujinxin.nextep.launcher

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.PopupWindow
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Resolve the menu root and placement override from the same Launcher popup. */
internal class LauncherMenuBinding private constructor(
    val rootType: Class<out FrameLayout>,
    val placement: Method,
) {
    companion object {
        private const val POPLIST = "com.coui.appcompat.poplist."

        fun locationHelper(placement: Method): Class<*> {
            val owner = placement.declaringClass
            if (!PopupWindow::class.java.isAssignableFrom(owner)) return owner
            // The popup base owns the locator. Both its prepare and measure methods
            // take the same (anchor, x, y) arguments as the popup's placement override.
            return checkNotNull(owner.superclass).declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .map { it.type }
                .single { type ->
                    type.name.startsWith(POPLIST) && !View::class.java.isAssignableFrom(type) &&
                        type.declaredMethods.count {
                            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                                it.parameterTypes.contentEquals(placement.parameterTypes)
                        } == 2
                }
        }

        fun resolve(loader: ClassLoader): LauncherMenuBinding? = runCatching {
            // Launcher 17.6.3 renamed both COUIPopupMenuRootView and its location helper.
            // The concrete popup still overrides one root factory and one placement method.
            val popup = loader.loadClass("com.android.launcher3.popup.view.BasePopupListWindowContainer")
                .getDeclaredMethod("getMPopupListWindow").returnType.asSubclass(PopupWindow::class.java)
            check(popup.name.startsWith(POPLIST))
            val methods = popup.declaredMethods.filterNot { Modifier.isStatic(it.modifiers) }
            val root = methods.single {
                it.parameterTypes.contentEquals(arrayOf(Context::class.java)) &&
                    it.returnType.name.startsWith(POPLIST) &&
                    FrameLayout::class.java.isAssignableFrom(it.returnType)
            }.returnType.asSubclass(FrameLayout::class.java)
            val placement = methods.single {
                it.returnType == Void.TYPE &&
                    it.parameterTypes.contentEquals(arrayOf(View::class.java, Integer.TYPE, Integer.TYPE))
            }
            LauncherMenuBinding(root, placement)
        }.getOrNull()
    }
}
