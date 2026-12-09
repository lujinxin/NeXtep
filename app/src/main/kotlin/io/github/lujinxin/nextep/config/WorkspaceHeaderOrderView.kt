package io.github.lujinxin.nextep.config

import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.checkbox.MaterialCheckBox
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.WorkspaceHeaderContent.Page
import kotlin.math.abs

internal class WorkspaceHeaderOrderView(
    context: Context,
    initialContent: WorkspaceHeaderContent,
    private val onChanged: (WorkspaceHeaderContent) -> Unit,
) : LinearLayout(context) {
    private var content = initialContent
    private var dropTarget: View? = null

    init {
        orientation = VERTICAL
        content.order.forEach { addView(optionRow(it), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
        setOnDragListener { _, event ->
            val page = event.localState as? Page ?: return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_LOCATION -> highlightDropTarget(rowAt(event.y))
                DragEvent.ACTION_DROP -> {
                    val index = rowAt(event.y)
                    highlightDropTarget(-1)
                    if (index == -1) return@setOnDragListener false
                    move(page, index)
                }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> highlightDropTarget(-1)
            }
            true
        }
    }

    private fun optionRow(page: Page) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        val label = when (page) {
            Page.MONITOR -> R.string.workspace_header_monitor
            Page.MEDIA -> R.string.media_control_title
            Page.GAME -> R.string.workspace_header_game
        }
        addView(MaterialCheckBox(context).apply {
            setText(label)
            setTextColor(SettingsPalette.text(context))
            minimumHeight = dp(38)
            isChecked = content.isEnabled(page)
            setOnCheckedChangeListener { _, checked ->
                content = content.withEnabled(page, checked)
                onChanged(content)
            }
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(dragHandle(this, page, label), LayoutParams(dp(44), dp(38)))
    }

    private fun dragHandle(row: View, page: Page, label: Int) = ImageView(context).apply {
        setImageResource(R.drawable.ic_drag_handle)
        scaleType = ImageView.ScaleType.CENTER
        setColorFilter(SettingsPalette.secondary(context))
        contentDescription = context.getString(R.string.app_drag_position, context.getString(label))
        isFocusable = true
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var downY: Float? = null
        setOnTouchListener { handle, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    handle.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val startY = downY
                    if (startY != null && abs(event.rawY - startY) > touchSlop) {
                        downY = null
                        handle.startDragAndDrop(ClipData.newPlainText("NeXtep", page.id),
                            View.DragShadowBuilder(row), page, 0)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP && downY != null) handle.performClick()
                    downY = null
                    handle.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }
        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.isScrollable = true
                val index = content.order.indexOf(page)
                if (index > 0) info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_UP)
                if (index < content.order.lastIndex) {
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_DOWN)
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, arguments: android.os.Bundle?): Boolean {
                val index = content.order.indexOf(page)
                return when (action) {
                    AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_UP.id -> move(page, index - 1)
                    AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_DOWN.id -> move(page, index + 1)
                    else -> super.performAccessibilityAction(host, action, arguments)
                }
            }
        })
    }

    private fun rowAt(y: Float): Int = (0 until childCount).firstOrNull { index ->
        val row = getChildAt(index)
        y >= row.top && y < row.bottom
    } ?: -1

    private fun highlightDropTarget(index: Int) {
        val target = if (index >= 0) getChildAt(index) else null
        if (target === dropTarget) return
        dropTarget?.setBackgroundColor(Color.TRANSPARENT)
        dropTarget = target
        target?.setBackgroundColor(SettingsPalette.container(context))
    }

    private fun move(page: Page, to: Int): Boolean {
        val from = content.order.indexOf(page)
        if (from < 0 || to !in 0 until childCount || from == to) return false
        val order = content.order.toMutableList().apply { add(to, removeAt(from)) }
        val row = getChildAt(from)
        removeViewAt(from)
        addView(row, to)
        content = content.copy(order = order)
        onChanged(content)
        return true
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()
}
