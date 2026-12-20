package io.github.lujinxin.nextep.systemserver

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Base64
import io.github.lujinxin.nextep.workspace.BilibiliVideoResize
import io.github.lujinxin.nextep.workspace.ControlAreaVideoButtonBounds
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs

/** Commands are restricted to controls discovered in this exact borrowed window. */
internal object NativeVideoWindowControls {
    const val BILIBILI_PACKAGE = BilibiliVideoResize.PACKAGE

    enum class Action { CLOSE, TOGGLE_PLAYBACK, FULLSCREEN, PREVIOUS, NEXT }
    data class Controls(
        val close: String? = null,
        val playbackToggle: String? = null,
        val seekable: Boolean = false,
        val fullscreen: String? = null,
        val closeChrome: CornerControl? = null,
        val fullscreenChrome: CornerControl? = null,
        val replacedClose: ControlAreaVideoButtonBounds? = null,
        val previous: String? = null,
        val next: String? = null,
    ) {
        // Bilibili can remove its chrome while playing. Remember only the capability
        // for this capture. request() always resolves a fresh, unique click target.
        fun canReturnToApp(packageName: String, previouslyAvailable: Boolean): Boolean =
            fullscreen != null || (packageName == BILIBILI_PACKAGE && previouslyAvailable)
    }
    data class CornerControl(val glyph: String, val visibility: Int, val bounds: ControlAreaVideoButtonBounds,
        val alpha: Float = 1f)

    /** Hide only recognized corner glyphs while our full-resolution controls replace them. */
    class ChromeLease {
        private data class Hidden(val alpha: Float, val execute: (String, String, ParcelFileDescriptor) -> Unit)
        private val hidden = mutableMapOf<String, Hidden>() // Accessed only on worker.
        @Volatile private var closed = false

        fun replace(controls: Controls, isCurrent: () -> Boolean,
            execute: (String, String, ParcelFileDescriptor) -> Unit): Controls {
            if (closed || !isCurrent()) return controls
            // Keep the player's native close button visible and clickable. Only
            // replace fullscreen chrome, for which SystemUI provides a larger hit target.
            val targets = listOfNotNull(controls.fullscreenChrome?.glyph).toSet()
            hidden.keys.filter { it !in targets }.forEach { target ->
                val saved = hidden.remove(target) ?: return@forEach
                runCatching { setAlpha(target, saved.alpha, saved.execute) }
            }
            val fullscreen = controls.fullscreenChrome
            if (fullscreen != null && !closed && isCurrent()) {
                hidden.putIfAbsent(fullscreen.glyph, Hidden(fullscreen.alpha, execute))
                runCatching {
                    // Keep visibility, layout and listener semantics native; only
                    // conceal the scaled glyph beneath our vector replacement.
                    if (fullscreen.alpha != 0f) setAlpha(fullscreen.glyph, 0f, execute)
                    check(!closed && isCurrent())
                }.onFailure {
                    // A timed-out reply may still have changed the view.
                    val saved = hidden.getValue(fullscreen.glyph)
                    runCatching { setAlpha(fullscreen.glyph, saved.alpha, saved.execute) }
                }
            }
            return controls.copy(replacedClose = controls.closeChrome?.bounds)
        }

        fun close() {
            closed = true
            worker.execute {
                hidden.forEach { (target, saved) -> runCatching { setAlpha(target, saved.alpha, saved.execute) } }
                hidden.clear()
            }
        }
    }
    class NotInvokedException(cause: Throwable) : RuntimeException("Native control was not invoked", cause)
    private val nonTimelineId = Regex("(?i)volume|brightness|speed|rate")
    private val timelineId = Regex("(?i)seek|timeline|playback_position")
    private val playerTimelineType = Regex("(?i)(?:video|player|media|playback|timeline).*SeekBar$")
    private val previousVideoId = Regex("(?i)(?:.*_)?(?:previous|prev)_(?:episode|video)(?:_(?:button|view|icon))?|" +
        "(?:.*_)?(?:previous|prev)(?:Episode|Video)(?:Button|View|Icon)?|(?:.*_)?skip_to_previous(?:_(?:button|view|icon))?")
    private val nextVideoId = Regex("(?i)(?:.*_)?next_(?:episode|video)(?:_(?:button|view|icon))?|" +
        "(?:.*_)?next(?:Episode|Video)(?:Button|View|Icon)?|(?:.*_)?skip_to_next(?:_(?:button|view|icon))?")

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NeXtep-NativeVideoControls").apply { isDaemon = true }
    }

    fun inspect(
        isCurrent: () -> Boolean,
        execute: (String, String, ParcelFileDescriptor) -> Unit,
        chrome: ChromeLease? = null,
        onFinished: (Result<Controls>) -> Unit,
    ) {
        worker.execute {
            onFinished(runCatching {
                check(isCurrent()) { "Video source changed before inspection" }
                val controls = findControls(command("DUMP", "", execute))
                check(isCurrent()) { "Video source changed during inspection" }
                chrome?.replace(controls, isCurrent, execute) ?: controls
            })
        }
    }

    fun request(
        action: Action,
        isCurrent: () -> Boolean,
        execute: (String, String, ParcelFileDescriptor) -> Unit,
        onFinished: (Result<Unit>) -> Unit,
    ) {
        worker.execute {
            var invocationAttempted = false
            val result = runCatching {
                check(isCurrent()) { "Video source changed before $action" }
                val controls = findControls(command("DUMP", "", execute))
                val target = checkNotNull(when (action) {
                    Action.CLOSE -> controls.close
                    Action.TOGGLE_PLAYBACK -> controls.playbackToggle
                    Action.FULLSCREEN -> controls.fullscreen
                    Action.PREVIOUS -> controls.previous
                    Action.NEXT -> controls.next
                }) { "No unambiguous native $action control" }
                check(isCurrent()) { "Video source changed while locating $action" }
                // Never retry: some frameworks invoke the listener and then fail
                // to serialize performClick's primitive return value.
                invocationAttempted = true
                val reply = command("INVOKE_METHOD", "$target performClick AAAAAA==", execute)
                check(reply.lineSequence().firstOrNull() == "1") {
                    "Native $action click returned no confirmation: ${reply.take(160)}"
                }
            }
            // A caller may safely choose another backend only before invocation.
            // An uncertain reply after performClick must never cause a second toggle.
            onFinished(if (!invocationAttempted && result.isFailure) {
                Result.failure(NotInvokedException(checkNotNull(result.exceptionOrNull())))
            } else result)
        }
    }

    private fun setAlpha(target: String, alpha: Float,
        execute: (String, String, ParcelFileDescriptor) -> Unit) {
        val args = ByteBuffer.allocate(10).putInt(1).putChar('F').putFloat(alpha).array()
        val reply = command("INVOKE_METHOD", "$target setAlpha ${Base64.encodeToString(args, Base64.NO_WRAP)}", execute)
        check(reply.lineSequence().firstOrNull() == "1") { "Native glyph replacement was not confirmed" }
    }

    private fun command(
        name: String,
        parameters: String,
        execute: (String, String, ParcelFileDescriptor) -> Unit,
    ): String {
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            execute(name, parameters, pipe[1])
            pipe[1].close()
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val poll = StructPollfd().apply { fd = pipe[0].fileDescriptor; events = OsConstants.POLLIN.toShort() }
            val deadline = SystemClock.uptimeMillis() + 1500L
            while (true) {
                val remaining = (deadline - SystemClock.uptimeMillis()).toInt()
                check(remaining > 0 && Os.poll(arrayOf(poll), remaining) > 0) { "Native window request timed out" }
                val count = Os.read(pipe[0].fileDescriptor, buffer, 0, buffer.size)
                if (count == 0) break
                check(output.size() + count <= 1024 * 1024) { "Native window hierarchy exceeded limit" }
                output.write(buffer, 0, count)
            }
            return output.toString(Charsets.UTF_8.name())
        } finally {
            runCatching { pipe[0].close() }
            runCatching { pipe[1].close() }
        }
    }

    internal fun findControls(hierarchy: String): Controls {
        val nodes = mutableListOf<Node>()
        val parents = mutableListOf<Node>()
        for (line in hierarchy.lineSequence()) {
            val indent = line.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: continue
            val body = line.substring(indent)
            val target = body.substringBefore(' ')
            if (!target.matches(Regex("[\\w.$]+@[0-9a-fA-F]+"))) continue
            val node = Node(target, indent, readProperties(body.substringAfter(' ', "")))
            while (parents.isNotEmpty() && parents.last().indent >= indent) parents.removeAt(parents.lastIndex)
            node.parent = parents.lastOrNull()
            parents.lastOrNull()?.children?.add(node)
            parents.add(node)
            nodes.add(node)
        }
        val root = nodes.firstOrNull() ?: return Controls()
        if (root.properties["getVisibility"] !in setOf("VISIBLE", "0", "0x0")) return Controls()
        val close = nodes.filter { it.actionable && it.id.matches(
            Regex("(?i)(?:.*_)?(?:close|dismiss)(?:_.*)?|close(?:Window|Button|View)")) }
        val playback = nodes.filter { it.actionable && !previousVideoId.matches(it.id) && !nextVideoId.matches(it.id) && it.id.matches(
            Regex("(?i)(?:.*_)?(?:play|pause|play_pause|playback_toggle)(?:_.*)?|(?:playPause|pausePlay)(?:Button|View)?")) }
        val profiled = dragonPlayerControls(root)
        val fullscreen = nodes.filter { node ->
            node.actionable && (isBilibiliLiveReturn(node) ||
                (node.id.matches(Regex("(?i)outside_resume_detail|(?:.*_)?(?:fullscreen|full_screen|expand|maximize)(?:_.*)?|(?:fullScreen|fullscreen|expand)(?:Button|View)")) &&
                    cornerBounds(node, root, right = true) != null))
        }
        val closeTarget = if (close.isEmpty()) profiled.close else close.singleOrNull()?.target
        val fullscreenTarget = if (fullscreen.isEmpty()) profiled.fullscreen else fullscreen.singleOrNull()?.target
        val seekControls = nodes.filter { node ->
            // Inspect capabilities, including controls hidden until the first tap.
            // Do not confuse a brightness/volume slider or a read-only ProgressBar
            // with the player's timeline. Unknown custom-drawn controls remain unknown.
            node.properties["isEnabled"] == "true" &&
                !nonTimelineId.containsMatchIn(node.id) &&
                (node.type.endsWith("TimeBar") || playerTimelineType.containsMatchIn(node.type.substringAfterLast('.')) ||
                    (timelineId.containsMatchIn(node.id) && (node.type.endsWith("SeekBar") || node.actionable)))
        }
        return Controls(
            close = closeTarget,
            playbackToggle = if (playback.isEmpty()) profiled.playbackToggle else playback.singleOrNull()?.target,
            seekable = seekControls.size == 1,
            fullscreen = fullscreenTarget,
            closeChrome = nodes.singleOrNull { it.target == closeTarget }?.let { cornerControl(it, root, right = false) },
            fullscreenChrome = nodes.singleOrNull { it.target == fullscreenTarget }?.let { cornerControl(it, root, right = true) },
            previous = nodes.singleOrNull { it.actionable && previousVideoId.matches(it.id) }?.target,
            next = nodes.singleOrNull { it.actionable && nextVideoId.matches(it.id) }?.target,
        )
    }

    private fun isBilibiliLiveReturn(node: Node): Boolean {
        val chrome = node.parent ?: return false
        // The live player uses a generic back ID. Match it only in its own floating-window chrome.
        return node.id == "iv_back" && node.type.endsWith("ImageView") && chrome.id == "video_rect" &&
            chrome.parent?.type == "com.bilibili.bililive.room.roomplayer.window.view.WindowRootConstraintLayout"
    }

    private fun isBilibiliUgcReturn(node: Node): Boolean =
        node.id == "outside_resume_detail" &&
            node.type == "com.bilibili.app.comm.ugc.miniplayer.common.widget.UgcMiniPlayerFullScreenWidget"

    private fun dragonPlayerControls(root: Node): Controls {
        // Recognize this player's complete native chrome structure. Obfuscated IDs
        // and screen coordinates are not used to select its close/fullscreen buttons.
        if (root.type != "com.dragon.read.component.shortvideo.impl.floatwindow.FloatingWindowLayout" ||
            root.width <= 0 || root.height <= 0
        ) return Controls()
        val chrome = root.children.filter {
            it.type == "androidx.constraintlayout.widget.ConstraintLayout" &&
                it.width == root.width && it.height == root.height
        }.singleOrNull() ?: return Controls()
        val buttons = chrome.children.filter { it.actionable }
        if (buttons.size != 3 || buttons.any { button -> button.children.none { it.type.endsWith("ImageView") } }) {
            return Controls()
        }
        fun topButton(node: Node) = node.top >= 0 && node.top + node.height <= root.height * 0.3f &&
            node.width <= root.width * 0.35f && node.height <= root.height * 0.3f
        val close = buttons.singleOrNull { topButton(it) && it.left >= 0 && it.left <= root.width * 0.1f }
            ?: return Controls()
        val fullscreen = buttons.singleOrNull {
            topButton(it) && it.left >= root.width * 0.5f && it.left + it.width >= root.width * 0.9f
        } ?: return Controls()
        val toggle = buttons.singleOrNull {
            it !== close && it !== fullscreen && it.width >= close.width && it.height >= close.height &&
                abs(it.left + it.width / 2f - root.width / 2f) <= root.width * 0.1f &&
                abs(it.top + it.height / 2f - root.height / 2f) <= root.height * 0.1f
        } ?: return Controls()
        return Controls(close.target, toggle.target, fullscreen = fullscreen.target)
    }

    private fun cornerControl(node: Node, root: Node, right: Boolean): CornerControl? {
        val bounds = cornerBounds(node, root, right) ?: return null
        val glyph = if (node.type.endsWith("ImageView")) node else
            node.children.filter { it.type.endsWith("ImageView") }.singleOrNull() ?: return null
        val visibility = when (glyph.properties["getVisibility"]) {
            "VISIBLE", "0", "0x0" -> 0
            "INVISIBLE", "4", "0x4" -> 4
            "GONE", "8", "0x8" -> 8
            else -> return null
        }
        return CornerControl(glyph.target, visibility, bounds,
            glyph.properties["getAlpha"]?.toFloatOrNull()?.takeIf { it.isFinite() && it in 0f..1f } ?: 1f)
    }

    private fun cornerBounds(node: Node, root: Node, right: Boolean): ControlAreaVideoButtonBounds? {
        if (root.width <= 0 || root.height <= 0 || node.width <= 0 || node.height <= 0) return null
        val path = generateSequence(node) { it.parent }.takeWhile { it !== root }.toList()
        if (path.any { it.left < 0 || it.top < 0 }) return null
        val left = path.sumOf { it.left }
        val top = path.sumOf { it.top }
        // The UGC button keeps a fixed touch area even in a short 16:9 window.
        // Still require the entire widget to be inside the upper right corner.
        val maxHeight = if (right && isBilibiliUgcReturn(node)) 0.5f else 0.35f
        if (left < 0 || top < 0 || left + node.width > root.width || top + node.height > root.height ||
            node.width > root.width * 0.4f || node.height > root.height * maxHeight ||
            top + node.height / 2f > root.height * 0.3f) return null
        val centre = left + node.width / 2f
        if (if (right) centre < root.width * 0.7f else centre > root.width * 0.3f) return null
        return ControlAreaVideoButtonBounds(left, top, node.width, node.height, root.width, root.height)
    }

    private class Node(val target: String, val indent: Int, val properties: Map<String, String>) {
        var parent: Node? = null
        val children = mutableListOf<Node>()
        val type: String get() = target.substringBefore('@')
        val id: String get() = properties["mID"]?.substringAfter("id/", "").orEmpty()
        val left: Int get() = properties["getLeft"]?.toIntOrNull() ?: properties["mLeft"]?.toIntOrNull() ?: -1
        val top: Int get() = properties["getTop"]?.toIntOrNull() ?: properties["mTop"]?.toIntOrNull() ?: -1
        val width: Int get() = properties["getWidth"]?.toIntOrNull() ?: 0
        val height: Int get() = properties["getHeight"]?.toIntOrNull() ?: 0
        val actionable: Boolean get() = properties["isClickable"] == "true" &&
            properties["isEnabled"] == "true" && width > 0 && height > 0
    }

    /** Labels may themselves contain property-looking text; consume each length-prefixed value. */
    private fun readProperties(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var cursor = 0
        while (cursor < text.length) {
            val equals = text.indexOf('=', cursor).takeIf { it >= 0 } ?: break
            val comma = text.indexOf(',', equals + 1).takeIf { it >= 0 } ?: break
            val length = text.substring(equals + 1, comma).toIntOrNull() ?: break
            val end = comma.toLong() + 1L + length
            if (length < 0 || end > text.length) break
            val key = text.substring(cursor, equals).trim().substringAfterLast(':').removeSuffix("()")
            result[key] = text.substring(comma + 1, end.toInt())
            cursor = end.toInt() + 1
        }
        return result
    }
}
