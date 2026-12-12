package io.github.lujinxin.nextep.systemui

/** One user-initiated keyboard request. Window focus and the field's first layout can arrive in either order. */
internal class SearchImeRequest {
    enum class Step { IDLE, WAIT_FOR_LAYOUT, FOCUS, SHOW, RETRY }

    private var expiresAt = 0L
    private var attempts = 0
    val pending: Boolean get() = expiresAt != 0L

    fun begin(now: Long) {
        expiresAt = now + 1_500L
        attempts = 0
    }

    fun cancel() {
        expiresAt = 0L
    }

    fun onImeVisible(): Boolean {
        // An old keyboard can still be visible while the top bar takes focus.
        if (!pending || attempts == 0) return false
        cancel()
        return true
    }

    fun next(
        now: Long,
        windowFocused: Boolean,
        laidOut: Boolean,
        editorFocused: Boolean,
        imeVisible: Boolean,
    ): Step {
        if (!pending || now >= expiresAt) {
            cancel()
            return Step.IDLE
        }
        if (!windowFocused) return Step.IDLE // onWindowFocusChanged will resume this request.
        if (!laidOut) return Step.WAIT_FOR_LAYOUT
        if (!editorFocused) return Step.FOCUS
        if (imeVisible && onImeVisible()) return Step.IDLE
        attempts++
        if (attempts == 1) return Step.SHOW
        if (attempts >= 3) cancel()
        return Step.RETRY
    }
}
