package io.github.lujinxin.nextep.framework

import android.hardware.display.DisplayManager
import io.github.lujinxin.nextep.logging.NeXtepLog

object VirtualDisplayFlagsCompat {
    data class Resolved(val value: Int, val names: List<String>)

    fun resolveCandidates(supportsTouch: Boolean = false): List<Resolved> {
        val fallbackValue = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        var value = fallbackValue
        val names = mutableListOf("OWN_CONTENT_ONLY", "PRESENTATION")

        listOf(
            "VIRTUAL_DISPLAY_FLAG_TRUSTED" to "TRUSTED",
            "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS" to "OWN_FOCUS",
        ).forEach { (fieldName, label) ->
            readFlag(fieldName)?.let { flag ->
                value = value or flag
                names += label
            }
        }
        // Sidebar previews follow the primary screen's sleep/wake cycle, including
        // proximity blanking during calls. Only the interactive app display has its own group.
        if (supportsTouch) {
            readFlag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP")?.let { flag ->
                value = value or flag
                names += "OWN_DISPLAY_GROUP"
            }
        }

        val ownFocus = Resolved(value, names.toList())
        // Slots render previews and receive selections through display 0. Keep
        // their local focus without letting a moved editor take the global IME
        // focus from MAIN during an exchange.
        if ("OWN_FOCUS" in names) {
            readFlag("VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED")?.let { flag ->
                value = value or flag
                names += "STEAL_TOP_FOCUS_DISABLED"
            }
        }
        val preferred = Resolved(value, names.toList())
        val fallback = Resolved(
            fallbackValue,
            listOf("OWN_CONTENT_ONLY", "PRESENTATION"),
        )
        val baseCandidates = listOf(preferred, ownFocus, fallback)
        val touchFlag = if (supportsTouch) readFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH") else null
        val touchCandidates = touchFlag?.let { flag ->
            baseCandidates.map { Resolved(it.value or flag, it.names + "SUPPORTS_TOUCH") }
        }.orEmpty()
        return (touchCandidates + baseCandidates).distinctBy { it.value }.also { candidates ->
            NeXtepLog.info(
                "virtual_display_flags",
                "Resolved candidates=${candidates.joinToString { "${it.value}:${it.names}" }}",
            )
        }
    }

    private fun readFlag(name: String): Int? = runCatching {
        DisplayManager::class.java.getDeclaredField(name).apply { isAccessible = true }.getInt(null)
    }.onFailure { error ->
        NeXtepLog.debug("virtual_display_flags", "Hidden flag unavailable name=$name error=${error.javaClass.simpleName}")
    }.getOrNull()
}
