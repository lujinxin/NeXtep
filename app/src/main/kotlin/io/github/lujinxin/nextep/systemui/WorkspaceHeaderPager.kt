package io.github.lujinxin.nextep.systemui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.media.session.MediaController
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.config.WorkspaceHeaderContent
import kotlin.math.abs

internal class WorkspaceHeaderPager(
    context: Context,
    slotSnapshot: () -> Bundle,
    playerIcon: Drawable?,
    onMediaClicked: (MediaController) -> Unit,
) : FrameLayout(context) {
    private enum class Page(val title: Int) {
        MONITOR(R.string.workspace_monitor_title),
        MEDIA(R.string.media_control_title),
        GAME(R.string.workspace_game_title),
        EMPTY(R.string.workspace_monitor_empty),
    }

    private val monitor = WorkspaceMonitorView(context, slotSnapshot)
    private val media = MediaControlView(context, onMediaClicked)
    private val game = WorkspaceJumpGameView(context, playerIcon)
    private val pageViews = mapOf(
        Page.MONITOR to FrameLayout(context).apply { addView(monitor, pageParams()) },
        Page.MEDIA to FrameLayout(context).apply { addView(media, pageParams()) },
        Page.GAME to game,
        Page.EMPTY to View(context),
    )
    private val swipeThreshold = ViewConfiguration.get(context).scaledTouchSlop * 2f
    private var pageOrder: List<WorkspaceHeaderContent.Page> = WorkspaceHeaderContent.Page.entries
    private var pages = listOf(Page.MONITOR, Page.GAME)
    private var selectedPage = Page.MONITOR
    private var workspaceVisible = false
    private var controlsSelected = true
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var swiping = false

    init {
        pageViews.values.forEach { addView(it, pageParams()) }
        renderPage(0)
    }

    fun setContent(content: WorkspaceHeaderContent, ids: List<String>) {
        monitor.setItems(ids)
        val orderChanged = pageOrder != content.order
        pageOrder = content.order
        val enabledPages = content.order.filter(content::isEnabled).map { page ->
            when (page) {
                WorkspaceHeaderContent.Page.MONITOR -> Page.MONITOR
                WorkspaceHeaderContent.Page.MEDIA -> Page.MEDIA
                WorkspaceHeaderContent.Page.GAME -> Page.GAME
            }
        }.ifEmpty { listOf(Page.EMPTY) }
        if (pages == enabledPages) return
        pages = enabledPages
        tracking = false
        if (orderChanged || selectedPage !in pages) {
            selectedPage = pages.first()
            renderPage(0)
        }
    }

    fun setObstacleIcons(icons: Map<String, Bitmap>) = game.setObstacleIcons(icons)
    fun refreshLanguage() = media.refreshLanguage()

    fun setWallpaperLight(light: Boolean) {
        monitor.setWallpaperLight(light)
        media.setWallpaperLight(light)
    }

    fun setWorkspaceVisible(visible: Boolean) {
        workspaceVisible = visible
        monitor.setWorkspaceVisible(visible)
        if (!visible) tracking = false
        if (!visible && selectedPage != pages.first()) {
            selectedPage = pages.first()
            renderPage(0)
        } else updateActivePages()
    }

    fun setControlsSelected(selected: Boolean) {
        if (controlsSelected == selected) return
        controlsSelected = selected
        if (!selected) tracking = false
        updateActivePages()
    }

    private fun updateActivePages() {
        val active = workspaceVisible && controlsSelected
        monitor.setControlsSelected(active && selectedPage == Page.MONITOR)
        media.setPageActive(active && selectedPage == Page.MEDIA)
        game.setPageActive(active && selectedPage == Page.GAME)
    }

    private fun renderPage(direction: Int) {
        pageViews.forEach { (page, view) ->
            view.animate().cancel()
            view.visibility = if (page == selectedPage) VISIBLE else INVISIBLE
        }
        val shown = pageViews.getValue(selectedPage)
        shown.translationY = -direction * height * 0.32f
        shown.alpha = if (direction == 0) 1f else 0f
        if (direction != 0) {
            shown.animate().alpha(1f).translationY(0f).setDuration(170L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    // Refresh the media glass sample after the page reaches its final position.
                    if (shown === pageViews[Page.MEDIA]) media.invalidateGlassBackdrop()
                }.start()
        }
        isClickable = selectedPage == Page.GAME
        updateActivePages()
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = workspaceVisible && controlsSelected && selectedPage != Page.EMPTY
                swiping = false
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_MOVE -> if (tracking && pages.size > 1 && isVerticalSwipe(event)) {
                startSwipe()
                // Cancel a pending click when the gesture starts on a media button.
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tracking = false
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!workspaceVisible || !controlsSelected || selectedPage == Page.EMPTY) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tracking = false
            MotionEvent.ACTION_MOVE -> if (tracking && pages.size > 1 && isVerticalSwipe(event)) startSwipe()
            MotionEvent.ACTION_UP -> if (tracking) {
                tracking = false
                if (pages.size > 1 && isVerticalSwipe(event)) {
                    switchPage(if (event.y > downY) 1 else -1)
                } else if (!swiping && selectedPage == Page.GAME && abs(event.x - downX) < swipeThreshold &&
                    abs(event.y - downY) < swipeThreshold) {
                    performClick()
                }
            }
        }
        return true
    }

    private fun startSwipe() {
        if (swiping) return
        swiping = true
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun switchPage(direction: Int) {
        val next = (pages.indexOf(selectedPage) - direction + pages.size) % pages.size
        selectedPage = pages[next]
        renderPage(direction)
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (selectedPage != Page.GAME) return false
        game.tap()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable = pages.size > 1
        if (!info.isScrollable) return
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val scrollUp = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        val scrollDown = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        if (workspaceVisible && controlsSelected && pages.size > 1 && (action == scrollUp || action == scrollDown)) {
            switchPage(if (action == scrollUp) -1 else 1)
            announceForAccessibility(AppLanguage.string(context, selectedPage.title))
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onDetachedFromWindow() {
        tracking = false
        pageViews.values.forEach { it.animate().cancel() }
        game.setPageActive(false)
        super.onDetachedFromWindow()
    }

    private fun isVerticalSwipe(event: MotionEvent): Boolean {
        val dy = abs(event.y - downY)
        return dy >= swipeThreshold && dy > abs(event.x - downX) * 1.25f
    }

    private fun pageParams() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
}
