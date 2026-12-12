package io.github.lujinxin.nextep.systemui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentsTransitionPolicyTest {
    @Test fun exactTaskWinsEvenWithOtherOpeningChanges() {
        assertEquals(42, RecentsTransitionPolicy.openingTask(42, listOf(8, 42), false, false) { false })
    }

    @Test fun coldRelaunchUsesTheReplacementTaskWhenLeavingLauncher() {
        assertEquals(83, RecentsTransitionPolicy.openingTask(42, listOf(83), true, false) { false })
        assertNull(RecentsTransitionPolicy.openingTask(42, listOf(83, 84), true, true) { true })
        assertNull(RecentsTransitionPolicy.openingTask(42, listOf(83), false, false) { false })
    }

    @Test fun missingVendorIdRequiresEvidenceOfRecents() {
        fun quickstep(history: Boolean) =
            RecentsTransitionPolicy.openingTask(null, listOf(83), true, history) { it == "QuickstepLaunch" }
        assertEquals(83, quickstep(true))
        assertNull(quickstep(false))
        assertNull(RecentsTransitionPolicy.openingTask(-1, listOf(83), true, true) { false })
        assertEquals(83, RecentsTransitionPolicy.openingTask(null, listOf(83), false, false) {
            it == "LaunchFromRecents"
        })
    }
}
