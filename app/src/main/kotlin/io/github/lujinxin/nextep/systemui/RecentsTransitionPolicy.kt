package io.github.lujinxin.nextep.systemui

internal object RecentsTransitionPolicy {
    fun openingTask(
        requestedId: Int?, openingIds: List<Int>, leavingLauncher: Boolean,
        fromHistory: Boolean, remoteFrom: (String) -> Boolean,
    ): Int? {
        if (requestedId != null && requestedId > 0 && requestedId in openingIds) return requestedId
        val only = openingIds.singleOrNull() ?: return null
        if (remoteFrom("LaunchFromRecents")) return only
        if (!leavingLauncher) return null
        // QuickstepLaunch is shared with ordinary icon launches.
        return only.takeIf {
            (requestedId != null && requestedId > 0) || (fromHistory && remoteFrom("QuickstepLaunch"))
        }
    }
}
