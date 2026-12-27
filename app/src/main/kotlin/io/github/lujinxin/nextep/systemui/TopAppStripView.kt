package io.github.lujinxin.nextep.systemui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.SystemClock
import android.text.InputType
import android.text.format.DateFormat
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import io.github.lujinxin.nextep.R
import io.github.lujinxin.nextep.config.AppLanguage
import io.github.lujinxin.nextep.config.TopContentMode
import io.github.lujinxin.nextep.config.WorkspaceConfigClient
import io.github.lujinxin.nextep.config.WorkspaceTopConfig
import io.github.lujinxin.nextep.logging.NeXtepLog
import io.github.lujinxin.nextep.workspace.SidebarSide
import io.github.lujinxin.nextep.workspace.WorkspaceControlMetrics
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class TopAppStripView(
    context: Context,
    initialSidebarSide: SidebarSide,
    private val onAppClicked: (Intent) -> Unit,
    onSidebarSideRequested: (SidebarSide) -> Unit,
    private val onSettingsRequested: () -> Unit,
    private val onExitRequested: () -> Unit,
    private val onFrostStrengthChanged: (Int) -> Unit,
    private val onAppDragStarting: (View, Intent) -> Boolean,
    private val onAppDragTouch: (View, android.view.MotionEvent) -> Boolean,
    monitorSlots: () -> android.os.Bundle,
    onMediaClicked: (android.media.session.MediaController) -> Unit,
    private val requestSearchWindowFocus: (Boolean) -> Boolean,
) : FrameLayout(context) {
    private val repository = TopAppRepository(context)
    private val titleView = LoopingTitleView(context).apply {
        visibility = View.GONE
        textSize = 16f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        maxLines = 1
        setSingleLine(true)
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val titleIcon = ImageView(context).apply {
        contentDescription = "NeXtep"
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
        }
        outlineProvider = ViewOutlineProvider.BACKGROUND
        clipToOutline = true
        runCatching {
            val packageName = "io.github.lujinxin.nextep"
            val moduleResources = context.packageManager.getResourcesForApplication(packageName)
            val iconId = moduleResources.getIdentifier("ic_launcher_artwork", "drawable", packageName)
            // The circular artwork is already cropped to its visible bounds.
            setImageDrawable(moduleResources.getDrawable(iconId, null))
        }.onFailure { error ->
            NeXtepLog.warn("top_apps", "Unable to load default title icon", error)
            setImageDrawable(context.packageManager.getDefaultActivityIcon())
        }
    }
    private val header = WorkspaceHeaderPager(context, monitorSlots, titleIcon.drawable, onMediaClicked)
    private val appRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(dp(4), 0, dp(4), 0)
    }
    private val appScroll = object : HorizontalScrollView(context) {
        private var downX = 0f
        private var downY = 0f
        private var previousX = 0f
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = event.x
                downY = event.y
                previousX = event.x
            }
            val handled = super.dispatchTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_MOVE && !internalAppDragActive) {
                val dx = event.x - downX
                val dy = event.y - downY
                val direction = if (event.x < previousX) 1 else -1
                if (kotlin.math.abs(dx) > touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy) &&
                    !canScrollHorizontally(direction)) {
                    // HorizontalScrollView owns its scroll until it reaches an edge.
                    // Voluntarily release interception for the pager's next move.
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                previousX = event.x
            }
            return handled
        }
    }.apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        addView(appRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }
    private var appSearchOpen = false
    private val searchIme = SearchImeRequest()
    private val showSearchIme = Runnable { showSearchKeyboard() }
    private var searchProgress = 0f
    private val searchAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        interpolator = PathInterpolator(0.4f, 0f, 0.6f, 1f)
        addUpdateListener { applySearchProgress(it.animatedValue as Float) }
    }
    private var shortcutScrollX = 0
    private var shortcuts = emptyList<TopAppRepository.AppEntry>()
    private var searchableApps = emptyList<TopAppRepository.AppEntry>()
    private val appSearchButton = AppSearchButton(context).apply {
        isFocusable = true
        setOnClickListener {
            if (appSearchOpen) closeAppSearch() else openAppSearch()
        }
    }
    private val appSearchInput = object : EditText(context) {
        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (appSearchOpen && keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) closeAppSearch()
                return true
            }
            return super.onKeyPreIme(keyCode, event)
        }
    }.apply {
        visibility = INVISIBLE
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        textSize = 14f
        setTextColor(Color.WHITE)
        setHintTextColor(Color.argb(210, 255, 255, 255))
        background = null
        setPaddingRelative(dp(16), 0, dp(12), 0)
        doAfterTextChanged { if (appSearchOpen) renderSearchResults(resetScroll = true) }
        setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            hideSearchKeyboard()
            true
        }
    }
    private val exitButton = WorkspaceExitButton(context).apply {
        contentDescription = AppLanguage.string(context, R.string.window_exit)
        setOnClickListener { onExitRequested() }
    }
    private val sideSelector = SidebarSelector(context, onSidebarSideRequested, exitButton::setSidebarPosition)
    private val settingsButton = WorkspaceSettingsButton(context).apply {
        contentDescription = AppLanguage.string(context, R.string.open_settings)
        setOnClickListener { onSettingsRequested() }
    }
    private var videoEmbedded = false
    private var videoCaptureAvailable = false
    private var videoActionListener: (() -> Unit)? = null
    private var controlsChangedListener: (() -> Unit)? = null
    private val videoActionButton = VideoActionButton(context).apply {
        contentDescription = AppLanguage.string(context, R.string.control_video_capture)
        visibility = GONE
        isFocusable = true
        setOnClickListener {
            if ((videoCaptureAvailable || videoEmbedded) && !internalAppDragActive) videoActionListener?.invoke()
        }
    }
    private val appControlsRow = object : FrameLayout(context) {
        private val searchGlass = WorkspaceSearchGlass(resources.displayMetrics.density)
        private val searchWallpaper = WorkspaceGlassWallpaper(this)
        private val editorClip = Rect()
        private var fieldWidth = 0
        private var expandedViewport = false
        private var laidOutFieldWidth = 0
        private var revealedWidth = 0

        init {
            setWillNotDraw(false)
            addView(appSearchButton)
            addView(appSearchInput)
            addView(appScroll)
        }

        fun setExpandedViewport(expanded: Boolean) {
            if (expandedViewport == expanded) return
            expandedViewport = expanded
            requestLayout()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            val buttonWidth = if (appSearchButton.visibility == GONE) 0 else
                minOf(width, dp(WorkspaceControlMetrics.APP_SEARCH_BUTTON_DIAMETER_DP + 4))
            val available = width - buttonWidth
            // Keep the working width on phones and leave room for results on wider panels.
            fieldWidth = if (buttonWidth == 0) 0 else minOf((available / SEARCH_WIDTH_RATIO).roundToInt(), dp(200))
            val fieldHeight = minOf(height, dp(WorkspaceControlMetrics.APP_SEARCH_BUTTON_DIAMETER_DP))
            val viewportWidth = available - if (expandedViewport) fieldWidth else 0

            fun exact(size: Int) = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
            appSearchButton.measure(exact(buttonWidth), exact(height))
            appSearchInput.measure(exact(fieldWidth), exact(fieldHeight))
            appScroll.measure(exact(viewportWidth), exact(height))
            setMeasuredDimension(width, height)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val buttonWidth = appSearchButton.measuredWidth
            laidOutFieldWidth = if (expandedViewport) fieldWidth else 0
            val mirrored = layoutDirection == LAYOUT_DIRECTION_RTL
            fun place(child: View, start: Int) {
                val x = if (mirrored) width - start - child.measuredWidth else start
                val y = (height - child.measuredHeight) / 2
                child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            }
            place(appSearchButton, 0)
            place(appSearchInput, buttonWidth)
            place(appScroll, buttonWidth + laidOutFieldWidth)
            updateSearchDrawing()
        }

        fun updateSearchDrawing() {
            revealedWidth = (fieldWidth * searchProgress).roundToInt()
            val mirrored = layoutDirection == LAYOUT_DIRECTION_RTL
            // Move the strip within the row clip. Only the settled state needs a new scroll viewport.
            val direction = if (mirrored) -1 else 1
            appScroll.translationX = ((revealedWidth - laidOutFieldWidth) * direction).toFloat()
            val clipLeft = if (mirrored) fieldWidth - revealedWidth else 0
            editorClip.set(clipLeft, 0, clipLeft + revealedWidth, appSearchInput.height)
            appSearchInput.clipBounds = editorClip

            val iconOffset = (height - dp(WorkspaceControlMetrics.APP_ICON_SIZE_DP)) / 2f
            appSearchButton.translationY = iconOffset
            appSearchInput.translationY = iconOffset
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (appSearchButton.visibility != VISIBLE) return
            val mirrored = layoutDirection == LAYOUT_DIRECTION_RTL
            val diameter = appSearchButton.lensDiameter
            val start = appSearchButton.left + appSearchButton.width / 2f + (if (mirrored) diameter else -diameter) / 2f
            val atlas = if (canvas.isHardwareAccelerated) {
                val sampledWidth = appSearchButton.width + fieldWidth
                val left = if (mirrored) width - sampledWidth else 0
                searchWallpaper.sampledAtlas(left, 0, left + sampledWidth, height)
            } else null
            val animating = searchGlass.draw(
                canvas, start, appSearchButton.y + appSearchButton.height / 2f,
                diameter, diameter + fieldWidth * searchProgress, mirrored, appSearchButton.isPressed, atlas,
            )
            if (animating) postInvalidateOnAnimation()
        }

        override fun onDetachedFromWindow() {
            searchGlass.release()
            searchWallpaper.releaseAtlas()
            super.onDetachedFromWindow()
        }
    }.also { row ->
        appSearchButton.onPressChanged = { row.invalidate() }
    }
    private var loading = false
    private var refreshPending = false
    private var lastRefreshAt = 0L
    private var refreshGeneration = 0
    private var refreshRetryCount = 0
    private val refreshRetry = Runnable { refresh(force = true) }
    private var internalAppDragActive = false
    private var deferredApps: List<TopAppRepository.AppEntry>? = null
    private val dismissHint = TextView(context).apply {
        text = AppLanguage.string(context, R.string.window_drop_background)
        textSize = 18f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.argb(230, 28, 77, 90))
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), 0, dp(8), dp(WorkspaceControlMetrics.APP_ICON_BOTTOM_INSET_DP))
                addView(
                    header,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f),
                )
                addView(
                    actionRow(),
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(WorkspaceControlMetrics.ACTION_HEIGHT_DP)),
                )
                addView(
                    appControlsRow,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(APP_TILE_HEIGHT_DP)),
                )
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
                topMargin = dp(WorkspaceControlMetrics.STATUS_HEIGHT_DP)
            },
        )
        addView(dismissHint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            topMargin = dp(WorkspaceControlMetrics.STATUS_HEIGHT_DP)
        })
        setSidebarSide(initialSidebarSide)
    }

    private val configChangedReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Read configuration through the explicit module receiver; do not trust broadcast extras.
            if (intent.action == io.github.lujinxin.nextep.config.WorkspaceConfigContract.ACTION_CHANGED ||
                intent.action == android.content.Intent.ACTION_LOCALE_CHANGED) {
                refreshRetryCount = 0
                refresh(force = true)
            }
        }
    }
    private var topConfig = WorkspaceTopConfig()
    private var workspaceVisible = false
    private val titleTick = object : Runnable {
        override fun run() {
            renderTitle()
            if (isAttachedToWindow && workspaceVisible &&
                topConfig.contentMode in listOf(TopContentMode.TIME, TopContentMode.DATE)) {
                postDelayed(this, 1000L - System.currentTimeMillis() % 1000L)
            }
        }
    }

    private fun updateTitle() {
        sideSelector.refreshLanguage()
        exitButton.contentDescription = AppLanguage.string(context, R.string.window_exit)
        settingsButton.contentDescription = AppLanguage.string(context, R.string.open_settings)
        updateVideoActionDescription()
        dismissHint.text = AppLanguage.string(context, R.string.window_drop_background)
        header.refreshLanguage()
        updateSearchLabels()
        removeCallbacks(titleTick)
        titleTick.run()
        controlsChangedListener?.invoke()
    }

    private fun renderTitle() {
        val mode = topConfig.contentMode
        val custom = mode == TopContentMode.TEXT
        val scroll = custom && topConfig.textScroll
        titleView.ellipsize = android.text.TextUtils.TruncateAt.END
        titleView.setScrolling(scroll, workspaceVisible)
        titleView.gravity = Gravity.CENTER
        titleView.textSize = if (custom) topConfig.textSizeSp.toFloat() else 16f
        titleView.typeface = if (custom) io.github.lujinxin.nextep.config.TopTextStyle.typeface(
            topConfig.textFontFamily, topConfig.textBold,
        ) else android.graphics.Typeface.DEFAULT
        titleIcon.visibility = if (mode == TopContentMode.ICON) View.VISIBLE else View.GONE
        titleView.visibility = if (mode == TopContentMode.ICON || mode == TopContentMode.EMPTY) View.GONE else View.VISIBLE
        val displayTitle = when (mode) {
            TopContentMode.TIME -> {
                val skeleton = if (DateFormat.is24HourFormat(context)) {
                    if (topConfig.showSeconds) "Hms" else "Hm"
                } else if (topConfig.showSeconds) "hms" else "hm"
                java.text.SimpleDateFormat(
                    DateFormat.getBestDateTimePattern(AppLanguage.locale(context), skeleton), AppLanguage.locale(context),
                ).format(Date())
            }
            TopContentMode.DATE -> {
                val locale = AppLanguage.locale(context)
                val datePattern = DateFormat.getBestDateTimePattern(locale, "MMMd")
                java.text.SimpleDateFormat("$datePattern  EEE", locale).format(Date())
            }
            else -> topConfig.title
        }
        // App-strip refreshes must not restart a long marquee before its tail
        // becomes visible. Only changing the content should reset its position.
        if (!android.text.TextUtils.equals(titleView.text, displayTitle)) titleView.text = displayTitle
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.registerReceiver(configChangedReceiver,
            android.content.IntentFilter(io.github.lujinxin.nextep.config.WorkspaceConfigContract.ACTION_CHANGED).apply {
                addAction(android.content.Intent.ACTION_LOCALE_CHANGED)
            },
            Context.RECEIVER_EXPORTED)
        updateTitle()
        if (workspaceVisible && appRow.childCount == 0) refresh(force = true)
    }

    override fun onDetachedFromWindow() {
        closeAppSearch(animate = false)
        removeCallbacks(titleTick)
        removeCallbacks(refreshRetry)
        context.unregisterReceiver(configChangedReceiver)
        super.onDetachedFromWindow()
    }

    fun setWorkspaceVisible(visible: Boolean) {
        if (visible && !workspaceVisible) refreshRetryCount = 0
        workspaceVisible = visible
        if (!visible) {
            closeAppSearch(animate = false)
            removeCallbacks(refreshRetry)
        } else if (appRow.childCount == 0) refresh(force = true)
        updateTitle()
        header.setWorkspaceVisible(visible)
    }

    internal fun setMonitorControlsSelected(selected: Boolean) {
        if (!selected) closeAppSearch(animate = false)
        header.setControlsSelected(selected)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        removeCallbacks(showSearchIme)
        if (hasWindowFocus && searchIme.pending) post(showSearchIme)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (searchIme.pending && appSearchInput.isFocused && hasWindowFocus() &&
            insets.isVisible(WindowInsets.Type.ime())
        ) {
            if (searchIme.onImeVisible()) removeCallbacks(showSearchIme)
        }
        return super.onApplyWindowInsets(insets)
    }

    private fun updateSearchLabels() {
        appSearchInput.hint = AppLanguage.string(context, R.string.top_apps_search)
        appSearchButton.contentDescription = AppLanguage.string(context,
            if (appSearchOpen) R.string.top_apps_search_close else R.string.top_apps_search)
    }

    private fun openAppSearch() {
        if (!topConfig.appSearchEnabled || !workspaceVisible || internalAppDragActive ||
            !requestSearchWindowFocus(true)) return
        if (searchProgress == 0f) shortcutScrollX = appScroll.scrollX
        appSearchOpen = true
        appSearchInput.isEnabled = true
        appSearchInput.visibility = VISIBLE
        updateSearchLabels()
        renderSearchResults(resetScroll = true)
        transitionSearch(animate = true)
    }

    private fun closeAppSearch(animate: Boolean = true) {
        if (!appSearchOpen) {
            if (!animate && searchAnimator.isStarted) transitionSearch(animate = false)
            return
        }
        appSearchOpen = false
        hideSearchKeyboard()
        appSearchInput.clearFocus()
        appSearchInput.isEnabled = false
        updateSearchLabels()
        transitionSearch(animate)
    }

    private fun transitionSearch(animate: Boolean) {
        searchAnimator.cancel()
        val target = if (appSearchOpen) 1f else 0f
        if (!animate || !isLaidOut || !isShown || !ValueAnimator.areAnimatorsEnabled() || searchProgress == target) {
            applySearchProgress(target)
            return
        }
        // Keep the current frame when the button is tapped again mid-transition.
        appControlsRow.setExpandedViewport(false)
        searchAnimator.duration = (SEARCH_DURATION_MS * abs(target - searchProgress)).roundToLong().coerceAtLeast(1L)
        searchAnimator.setFloatValues(searchProgress, target)
        searchAnimator.start()
    }

    private fun applySearchProgress(progress: Float) {
        searchProgress = progress
        appSearchButton.progress = progress
        appSearchInput.alpha = ((progress - 0.12f) / 0.55f).coerceIn(0f, 1f)
        for (index in 0 until appRow.childCount) {
            (appRow.getChildAt(index) as? AppTile)?.updateAppearance()
        }
        appControlsRow.updateSearchDrawing()
        if (progress == 1f && appSearchOpen) {
            appControlsRow.setExpandedViewport(true)
            searchIme.begin(SystemClock.uptimeMillis())
            postOnAnimation(showSearchIme)
            refresh(force = true)
        } else if (progress == 0f && !appSearchOpen && appSearchInput.visibility == VISIBLE) {
            appControlsRow.setExpandedViewport(false)
            appSearchInput.visibility = INVISIBLE
            appSearchInput.text.clear()
            requestSearchWindowFocus(false)
            renderApps(shortcuts, scrollX = shortcutScrollX)
        }
    }

    private fun showSearchKeyboard() {
        if (!appSearchOpen || !workspaceVisible || !appSearchInput.isAttachedToWindow) return
        val step = searchIme.next(
            now = SystemClock.uptimeMillis(),
            windowFocused = appSearchInput.hasWindowFocus(),
            laidOut = searchProgress > 0f && appSearchInput.width > 0 && appSearchInput.height > 0,
            editorFocused = appSearchInput.isFocused,
            imeVisible = appSearchInput.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true,
        )
        when (step) {
            SearchImeRequest.Step.IDLE -> return
            SearchImeRequest.Step.WAIT_FOR_LAYOUT -> postOnAnimation(showSearchIme)
            SearchImeRequest.Step.FOCUS -> {
                // Let the editor register its input connection before asking for the IME.
                if (appSearchInput.requestFocus()) postOnAnimation(showSearchIme)
                else postDelayed(showSearchIme, 50L)
            }
            SearchImeRequest.Step.SHOW -> {
                appSearchInput.windowInsetsController?.show(WindowInsets.Type.ime())
                if (searchIme.pending) postDelayed(showSearchIme, 180L)
            }
            SearchImeRequest.Step.RETRY -> {
                context.getSystemService(InputMethodManager::class.java)?.showSoftInput(appSearchInput, 0)
                if (searchIme.pending) postDelayed(showSearchIme, 280L)
            }
        }
    }

    private fun hideSearchKeyboard() {
        searchIme.cancel()
        removeCallbacks(showSearchIme)
        context.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(appSearchInput.windowToken, 0)
    }

    private fun renderSearchResults(resetScroll: Boolean = false) {
        val query = appSearchInput.text.toString().trim()
        val results = if (query.isEmpty()) shortcuts else searchableApps.filter {
            it.label.contains(query, ignoreCase = true) ||
                it.launchIntent.component?.packageName?.contains(query, ignoreCase = true) == true
        }
        renderApps(results, searching = true, scrollX = if (resetScroll) 0 else appScroll.scrollX)
    }

    internal fun setMonitorWallpaperLight(light: Boolean) = header.setWallpaperLight(light)

    fun setVideoActionState(canCapture: Boolean, embedded: Boolean) {
        videoCaptureAvailable = canCapture
        videoEmbedded = embedded
        videoActionButton.isVideoEmbedded = embedded
        videoActionButton.visibility = if (canCapture || embedded) VISIBLE else GONE
        videoActionButton.isEnabled = canCapture || embedded
        updateVideoActionDescription()
    }

    fun setOnVideoActionRequested(listener: () -> Unit) {
        videoActionListener = listener
    }

    fun setOnControlsChanged(listener: () -> Unit) {
        controlsChangedListener = listener
    }

    private fun updateVideoActionDescription() {
        videoActionButton.contentDescription = AppLanguage.string(context,
            if (videoEmbedded) R.string.control_video_release else R.string.control_video_capture)
    }

    fun setSidebarSide(side: SidebarSide) {
        sideSelector.setSide(side)
    }

    fun setDismissTargetHighlighted(highlighted: Boolean) {
        dismissHint.visibility = if (highlighted) VISIBLE else GONE
    }

    fun finishInternalAppDrag() {
        internalAppDragActive = false
        parent?.requestDisallowInterceptTouchEvent(false)
        deferredApps?.let { entries -> deferredApps = null; renderApps(entries) }
    }

    fun isInternalAppDragActive(): Boolean = internalAppDragActive

    fun canScrollHorizontallyAt(x: Float, y: Float, direction: Int): Boolean {
        val stripLeft = appScroll.x.roundToInt()
        val bounds = Rect(
            stripLeft.coerceAtLeast(0), appScroll.top,
            minOf(stripLeft + appScroll.width, appControlsRow.width), appScroll.bottom,
        )
        offsetDescendantRectToMyCoords(appControlsRow, bounds)
        return bounds.contains(x.toInt(), y.toInt()) && appScroll.canScrollHorizontally(direction)
    }

    fun refresh(force: Boolean = false) {
        removeCallbacks(refreshRetry)
        val now = System.currentTimeMillis()
        if (loading) {
            refreshPending = refreshPending || force
            return
        }
        if (!force && now - lastRefreshAt < REFRESH_INTERVAL_MS) return
        loading = true
        val generation = ++refreshGeneration
        val fallbackConfig = topConfig
        Thread({
            val config = WorkspaceConfigClient.queryOrNull(context)
            if (config != null) AppLanguage.updateHostLanguage(config.languageTag)
            val appOrder = config ?: fallbackConfig
            val result = runCatching {
                repository.load(appOrder.appComponents, manualOrder = appOrder.manualAppOrder)
            }
            post {
                if (generation != refreshGeneration) return@post
                loading = false
                if (config != null) {
                    onFrostStrengthChanged(config.frostStrength)
                    topConfig = config
                    if (!config.appSearchEnabled) closeAppSearch(animate = false)
                    appSearchButton.visibility = if (config.appSearchEnabled) VISIBLE else GONE
                    updateTitle()
                    header.setContent(config.headerContent, config.monitorItems)
                } else {
                    // Retain the last verified title and shortcuts when preferences are unavailable.
                    NeXtepLog.warn("top_apps", "Config unavailable; retaining previous top content and App order")
                }
                result.onSuccess { snapshot ->
                    searchableApps = snapshot.searchableApps
                    if (config != null) {
                        refreshRetryCount = 0
                        lastRefreshAt = System.currentTimeMillis()
                        header.setObstacleIcons(snapshot.obstacleIcons)
                        shortcuts = snapshot.visibleApps
                    }
                    if (appSearchOpen) renderSearchResults()
                    else if (config != null && searchProgress == 0f) renderApps(shortcuts)
                }.onFailure { error ->
                    NeXtepLog.error("top_apps", "Unable to load App strip", error)
                }
                if (config == null || result.isFailure) scheduleRefreshRetry()
                if (refreshPending) {
                    refreshPending = false
                    refresh(force = true)
                }
            }
        }, "NeXtep-TopApps").start()
    }

    private fun scheduleRefreshRetry() {
        if (!isAttachedToWindow || !workspaceVisible) return
        removeCallbacks(refreshRetry)
        // A cold or temporarily frozen module can outlast the initial retries.
        // Keep the last successful selection and retry while the panel is visible.
        val delay = minOf(1_000L * (1L shl refreshRetryCount), REFRESH_INTERVAL_MS)
        refreshRetryCount = (refreshRetryCount + 1).coerceAtMost(4)
        postDelayed(refreshRetry, delay)
    }

    private fun actionRow(): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val buttonSize = dp(WorkspaceControlMetrics.ACTION_HEIGHT_DP)
        addView(sideSelector, LinearLayout.LayoutParams(buttonSize * 2, buttonSize))
        addView(
            FrameLayout(context).apply {
                addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                addView(titleIcon, LayoutParams(dp(32), dp(32), Gravity.CENTER))
            },
            LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            },
        )
        addView(
            videoActionButton,
            LinearLayout.LayoutParams(buttonSize, buttonSize),
        )
        addView(
            settingsButton,
            LinearLayout.LayoutParams(buttonSize, buttonSize),
        )
        addView(
            exitButton,
            LinearLayout.LayoutParams(buttonSize, buttonSize),
        )
    }

    private fun renderApps(
        entries: List<TopAppRepository.AppEntry>,
        searching: Boolean = false,
        scrollX: Int = appScroll.scrollX,
    ) {
        // Keep the touch-owning tile attached until its drag finishes.
        if (internalAppDragActive) { deferredApps = entries; return }
        appRow.gravity = if (searching) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
        appRow.removeAllViews()
        if (entries.isEmpty()) {
            val message = if (searching) R.string.top_apps_search_empty else R.string.apps_none_available
            appRow.addView(messageView(AppLanguage.string(context, message)))
        } else {
            entries.forEach { entry -> appRow.addView(appTile(entry, searching)) }
        }
        appScroll.post { appScroll.scrollTo(scrollX, 0) }
        NeXtepLog.info("top_apps", "Rendered ${entries.size} launcher activities")
    }

    private inner class AppTile(context: Context) : FrameLayout(context) {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val iconSize = dp(WorkspaceControlMetrics.APP_ICON_SIZE_DP)
        private val shrink = iconSize - dp(SEARCH_RESULT_ICON_DP)

        init {
            addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            updateAppearance()
        }

        fun updateAppearance() {
            val label = getChildAt(1) ?: return
            val scale = 1f - searchProgress * shrink / iconSize
            icon.scaleX = scale
            icon.scaleY = scale
            // Keep the icon's bottom edge touching the top of the rising label.
            icon.translationY = (shrink * 0.5f - label.height) * searchProgress
            label.translationY = label.height * (1f - searchProgress)
            label.alpha = searchProgress
        }
    }

    private fun appTile(entry: TopAppRepository.AppEntry, searching: Boolean): View = AppTile(context).apply {
        isClickable = true
        isLongClickable = !searching
        contentDescription = entry.label
        icon.setImageDrawable(entry.icon)
        if (searching || searchProgress > 0f) addView(TextView(context).apply {
            text = entry.label
            textSize = 10f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        layoutParams = LinearLayout.LayoutParams(dp(APP_TILE_WIDTH_DP), LayoutParams.MATCH_PARENT)
        setOnClickListener {
            if (searching) closeAppSearch()
            onAppClicked(Intent(entry.launchIntent))
        }
        if (searching) return@apply
        setOnLongClickListener { tile ->
            val started = onAppDragStarting(tile, Intent(entry.launchIntent))
            internalAppDragActive = started
            if (started) parent?.requestDisallowInterceptTouchEvent(true)
            NeXtepLog.info(
                "top_apps",
                "Internal drag started=$started component=${entry.launchIntent.component}",
            )
            started
        }
        setOnTouchListener { tile, event -> onAppDragTouch(tile, event) }
    }

    private fun messageView(message: String) = TextView(context).apply {
        text = message
        setTextColor(Color.LTGRAY)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), 0, dp(16), 0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val SEARCH_WIDTH_RATIO = 2.35f
        const val SEARCH_DURATION_MS = 300f
        const val SEARCH_RESULT_ICON_DP = 26
        const val APP_TILE_WIDTH_DP = WorkspaceControlMetrics.APP_ICON_SIZE_DP + 8
        const val APP_TILE_HEIGHT_DP = 44
        const val REFRESH_INTERVAL_MS = 15_000L
    }
}

private abstract class ActionGlyphButton(
    context: Context,
    inset: Int = 5,
    verticalInset: Int = inset,
    drawGlass: Boolean = true,
) : View(context) {
    private val glass = if (drawGlass) WorkspaceGlassDrawable(
        resources.displayMetrics.density, wallpaper = WorkspaceGlassWallpaper(this),
    ) else null
    protected val glassInset = (inset * resources.displayMetrics.density).roundToInt()
    protected val glassVerticalInset = (verticalInset * resources.displayMetrics.density).roundToInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        isClickable = true
        if (glass != null) {
            background = InsetDrawable(glass, glassInset, glassVerticalInset, glassInset, glassVerticalInset)
        }
    }

    final override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = minOf(width.toFloat(), height.toFloat(), dp(40f)) * 0.28f
        val cx = width / 2f + (glass?.contentOffsetX ?: 0f)
        val cy = height / 2f + (glass?.contentOffsetY ?: 0f)
        drawGlyph(canvas, paint, cx, cy, radius * (glass?.contentScale ?: 1f))
    }

    abstract fun drawGlyph(canvas: Canvas, paint: Paint, cx: Float, cy: Float, radius: Float)

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}

private class AppSearchButton(context: Context) :
    ActionGlyphButton(context, inset = 2, verticalInset = 4, drawGlass = false) {
    val lensDiameter: Float get() = minOf(width - 2 * glassInset, height - 2 * glassVerticalInset).toFloat()

    var onPressChanged: (() -> Unit)? = null
    var progress = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        onPressChanged?.invoke()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Button"
    }

    override fun drawGlyph(canvas: Canvas, paint: Paint, cx: Float, cy: Float, radius: Float) {
        // Extend the handle into one stroke of the close glyph as the lens recedes.
        val remaining = 1f - progress
        if (remaining > 0f) {
            val offset = radius * 0.17f * remaining
            paint.alpha = (255 * remaining).toInt()
            canvas.drawCircle(cx - offset, cy - offset, radius * 0.57f * remaining, paint)
        }
        paint.alpha = 255
        val start = radius * (0.23f - 0.79f * progress)
        val end = radius * (0.73f - 0.17f * progress)
        canvas.drawLine(cx + start, cy + start, cx + end, cy + end, paint)
        if (progress > 0f) {
            val extent = radius * 0.56f * progress
            canvas.drawLine(cx + extent, cy - extent, cx - extent, cy + extent, paint)
        }
    }
}

private class VideoActionButton(context: Context) : ActionGlyphButton(context) {
    var isVideoEmbedded = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun drawGlyph(canvas: Canvas, paint: Paint, cx: Float, cy: Float, radius: Float) {
        val left = cx - radius
        val top = cy - radius * 0.75f
        val right = cx + radius
        val bottom = cy + radius * 0.75f
        val corner = radius * 0.12f
        canvas.drawRoundRect(left, top, right, bottom, corner, corner, paint)

        if (isVideoEmbedded) {
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(
                cx, cy, right - radius * 0.2f, bottom - radius * 0.2f,
                corner, corner, paint,
            )
            paint.style = Paint.Style.STROKE
        } else {
            val arrowX = cx + radius * 0.45f
            val arrowY = cy - radius * 0.3f
            canvas.drawLine(cx - radius * 0.45f, cy + radius * 0.3f, arrowX, arrowY, paint)
            canvas.drawLine(arrowX - radius * 0.45f, arrowY, arrowX, arrowY, paint)
            canvas.drawLine(arrowX, arrowY, arrowX, arrowY + radius * 0.45f, paint)
        }
    }
}
