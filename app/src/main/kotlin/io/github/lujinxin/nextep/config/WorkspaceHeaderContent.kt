package io.github.lujinxin.nextep.config

data class WorkspaceHeaderContent(
    val showsMonitor: Boolean = true,
    val showsMedia: Boolean = false,
    val showsGame: Boolean = true,
    val order: List<Page> = Page.entries,
) {
    enum class Page(val id: String) {
        MONITOR("monitor"), MEDIA("media"), GAME("game"),
    }

    fun isEnabled(page: Page): Boolean = when (page) {
        Page.MONITOR -> showsMonitor
        Page.MEDIA -> showsMedia
        Page.GAME -> showsGame
    }

    fun withEnabled(page: Page, enabled: Boolean): WorkspaceHeaderContent = when (page) {
        Page.MONITOR -> copy(showsMonitor = enabled)
        Page.MEDIA -> copy(showsMedia = enabled)
        Page.GAME -> copy(showsGame = enabled)
    }

    val id: String
        get() = Page.entries.filter(::isEnabled).joinToString(",", prefix = "pages:") { it.id }

    val orderId: String
        get() = order.joinToString(",") { it.id }

    companion object {
        fun resolve(id: String?, monitorWasHidden: Boolean = false, orderId: String? = null): WorkspaceHeaderContent {
            val storedOrder = orderId.orEmpty().split(',').mapNotNull { token ->
                Page.entries.firstOrNull { it.id == token }
            }
            val order = (storedOrder + Page.entries).distinct()
            return resolvePages(id, monitorWasHidden).copy(order = order)
        }

        private fun resolvePages(id: String?, monitorWasHidden: Boolean): WorkspaceHeaderContent {
            if (id?.startsWith("pages:") == true) {
                val pages = id.removePrefix("pages:").split(',')
                return WorkspaceHeaderContent(Page.MONITOR.id in pages, Page.MEDIA.id in pages, Page.GAME.id in pages)
            }
            // Older versions always enabled the game, even when the information area was hidden.
            return when (id) {
                "monitor" -> WorkspaceHeaderContent()
                "media" -> WorkspaceHeaderContent(showsMonitor = false, showsMedia = true)
                "both" -> WorkspaceHeaderContent(showsMedia = true)
                "empty" -> WorkspaceHeaderContent(showsMonitor = false)
                else -> WorkspaceHeaderContent(showsMonitor = !monitorWasHidden)
            }
        }
    }
}
