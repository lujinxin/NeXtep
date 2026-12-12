package io.github.lujinxin.nextep.systemui

import io.github.lujinxin.nextep.systemui.SearchImeRequest.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchImeRequestTest {
    private val request = SearchImeRequest().apply { begin(0L) }

    @Test fun focusBeforeAnimatedWidthDoesNotConsumeTheShowRequest() {
        assertEquals(Step.WAIT_FOR_LAYOUT, request.next(0, true, false, true, false))
        assertEquals(Step.FOCUS, request.next(16, true, true, false, false))
        assertEquals(Step.SHOW, request.next(32, true, true, true, false))
    }

    @Test fun lateWindowFocusStillTargetsTheNewEditorEvenWithAnOldKeyboardVisible() {
        assertEquals(Step.IDLE, request.next(16, false, true, false, true))
        assertTrue(request.pending)
        assertFalse(request.onImeVisible())
        assertEquals(Step.SHOW, request.next(100, true, true, true, true))
        assertEquals(Step.IDLE, request.next(280, true, true, true, true))
        assertFalse(request.pending)
    }

    @Test fun lateKeyboardIsRetriedButManualDismissalAfterVisibilityIsRespected() {
        assertEquals(Step.SHOW, request.next(40, true, true, true, false))
        assertEquals(Step.RETRY, request.next(220, true, true, true, false))
        assertTrue(request.onImeVisible())
        assertEquals(Step.IDLE, request.next(500, true, true, true, false))
    }

    @Test fun closingCancelsRetriesAndReopeningGetsAFreshRequest() {
        assertEquals(Step.SHOW, request.next(30, true, true, true, false))
        request.cancel()
        assertEquals(Step.IDLE, request.next(100, true, true, true, false))
        request.begin(120)
        assertEquals(Step.SHOW, request.next(150, true, true, true, false))
    }

    @Test fun unavailableKeyboardAndLostWindowFocusAreBounded() {
        assertEquals(Step.SHOW, request.next(20, true, true, true, false))
        repeat(2) { assertEquals(Step.RETRY, request.next(200L + it * 280, true, true, true, false)) }
        assertFalse(request.pending)
        request.begin(500)
        assertEquals(Step.IDLE, request.next(2200, true, true, true, false))
        assertFalse(request.pending)
    }
}
