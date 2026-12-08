package com.yyh.aiphone.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.yyh.aiphone.debug.AppLog

/**
 * Lightweight, side-effect free representation of an accessibility node.
 *
 * Deliberately uses plain ints for bounds instead of android.graphics.Rect so the formatting and
 * normalization logic can be unit tested on the JVM.
 */
data class UiNode(
    val index: Int,
    val text: String,
    val className: String,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    val selected: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val centerX: Int,
    val centerY: Int,
    val normX: Int,
    val normY: Int,
)

/**
 * A pruned page snapshot. [formatForPrompt] is the only representation sent to the model: a short
 * header followed by one line per actionable/meaningful node.
 */
data class ScreenSnapshot(
    val packageName: String?,
    val windowClassName: String?,
    val width: Int,
    val height: Int,
    val nodes: List<UiNode>,
    val truncated: Boolean,
    val timestampMillis: Long,
) {
    fun formatForPrompt(): String = buildString {
        append("app: ${packageName ?: "(未知)"} | screen ${width}x$height")
        for (node in nodes) {
            append('\n')
            append(UiTreePruner.formatNode(node))
        }
    }
}

/**
 * Converts the current AccessibilityNodeInfo tree into a compact text list.
 *
 * This is intentionally the only place that walks an accessibility tree. It is never called from
 * onAccessibilityEvent; the agent/debug UI asks for a snapshot explicitly.
 */
object UiTreePruner {

    private const val MAX_VISITED_NODES = 800
    internal const val MAX_TEXT_LENGTH = 60
    private const val MAX_MERGE_DEPTH = 3
    private const val MAX_MERGED_TEXTS = 24

    fun prune(service: AccessibilityService, maxNodes: Int = 60): ScreenSnapshot? {
        val limit = maxNodes.coerceAtLeast(1)
        val metrics = service.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        if (width <= 0 || height <= 0) return null

        var root: AccessibilityNodeInfo? = null
        var windows: List<AccessibilityWindowInfo> = emptyList()
        val pendingNodes = ArrayDeque<AccessibilityNodeInfo>()

        try {
            // Prefer a real app window over rootInActiveWindow: while our accessibility overlay
            // panel is open, the active root can be AI Phone itself. service.windows is populated
            // during RUNNING (FLAG_RETRIEVE_INTERACTIVE_WINDOWS) and includes TYPE_APPLICATION
            // windows for the app the user is actually looking at.
            windows = runCatching { service.windows }.getOrDefault(emptyList())
            val ownPackage = service.packageName
            val appWindows = windows
                .filter { window ->
                    safe(-1) { window.type } == AccessibilityWindowInfo.TYPE_APPLICATION
                }
                .sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { window ->
                        safe(false) { window.isActive }
                    }.thenByDescending { window ->
                        safe(0) { window.layer }
                    },
                )
            for (window in appWindows) {
                val candidate = runCatching { window.root }.getOrNull() ?: continue
                val candidatePackage = runCatching {
                    candidate.packageName?.toString()
                }.getOrNull()
                if (candidatePackage == ownPackage) {
                    // Never treat our own settings activity as the target app.
                    recycleNode(candidate)
                    continue
                }
                root = candidate
                AppLog.d(
                    "UiTree",
                    "选中应用窗口 pkg=$candidatePackage " +
                        "active=${safe(false) { window.isActive }} " +
                        "layer=${safe(0) { window.layer }}",
                )
                break
            }

            if (root == null) {
                // Fallback: no other application window is visible, keep the old behavior.
                root = runCatching { service.rootInActiveWindow }.getOrNull()
                val fallbackPackage = root?.let {
                    runCatching { it.packageName?.toString() }.getOrNull()
                }
                AppLog.d("UiTree", "回退 rootInActiveWindow pkg=$fallbackPackage")
            }

            val activeRoot = root ?: return null
            val packageName = runCatching { activeRoot.packageName?.toString() }.getOrNull()
            val windowClassName = runCatching { activeRoot.className?.toString() }.getOrNull()

            val nodes = ArrayList<UiNode>(limit)
            var truncated = false
            var visited = 0
            var scheduled = 1
            pendingNodes.addLast(activeRoot)

            while (pendingNodes.isNotEmpty()) {
                if (visited >= MAX_VISITED_NODES) {
                    truncated = true
                    break
                }
                val node = pendingNodes.removeLast()
                visited++

                try {
                    val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
                    if (visible) {
                        val actionable = isActionable(node)
                        val rawText = extractRawText(node)
                        if (actionable || rawText.isNotBlank()) {
                            val bounds = clippedBounds(node, width, height)
                            if (bounds != null) {
                                if (nodes.size >= limit) {
                                    truncated = true
                                    break
                                }
                                val text = if (actionable && rawText.isBlank()) {
                                    cleanText(collectChildText(node))
                                } else {
                                    cleanText(rawText)
                                }
                                val centerX = (bounds.left + bounds.right) / 2
                                val centerY = (bounds.top + bounds.bottom) / 2
                                // Skip a duplicate label painted inside the same actionable parent
                                // (e.g. a Button and its inner TextView), but keep real repeated
                                // controls such as several "删除" buttons.
                                val duplicate = text.isNotBlank() && nodes.any { existing ->
                                    existing.text == text &&
                                        existing.left <= bounds.right &&
                                        existing.right >= bounds.left &&
                                        existing.top <= bounds.bottom &&
                                        existing.bottom >= bounds.top &&
                                        (existing.clickable || existing.editable ||
                                            existing.scrollable || existing.checkable || !actionable)
                                }
                                if (!duplicate) {
                                    nodes.add(
                                        UiNode(
                                            index = nodes.size + 1,
                                            text = text,
                                            className = runCatching { node.className?.toString() }
                                                .getOrNull().orEmpty(),
                                            clickable = safe(false) { node.isClickable },
                                            longClickable = safe(false) { node.isLongClickable },
                                            editable = safe(false) { node.isEditable },
                                            scrollable = safe(false) { node.isScrollable },
                                            checkable = safe(false) { node.isCheckable },
                                            checked = safe(false) { node.isChecked },
                                            enabled = safe(false) { node.isEnabled },
                                            password = safe(false) { node.isPassword },
                                            selected = safe(false) { node.isSelected },
                                            left = bounds.left,
                                            top = bounds.top,
                                            right = bounds.right,
                                            bottom = bounds.bottom,
                                            centerX = centerX,
                                            centerY = centerY,
                                            normX = normalize(centerX, width),
                                            normY = normalize(centerY, height),
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    val childCount = safe(0) { node.childCount }
                    for (i in childCount - 1 downTo 0) {
                        if (scheduled >= MAX_VISITED_NODES) {
                            truncated = true
                            break
                        }
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        pendingNodes.addLast(child)
                        scheduled++
                    }
                } finally {
                    recycleNode(node)
                }
            }

            return ScreenSnapshot(
                packageName = packageName,
                windowClassName = windowClassName,
                width = width,
                height = height,
                nodes = nodes,
                truncated = truncated,
                timestampMillis = System.currentTimeMillis(),
            )
        } finally {
            // Recycle nodes that were queued but never visited (including the root after early exit).
            while (pendingNodes.isNotEmpty()) {
                recycleNode(pendingNodes.removeLast())
            }
            root?.let(::recycleNode)
            windows.forEach(::recycleWindow)
        }
    }

    /** Maps a screen coordinate to 0..999, inclusive. Values outside the screen are clamped. */
    fun normalize(value: Int, size: Int): Int {
        if (size <= 1) return 0
        return ((value.toLong() * 999L) / (size - 1).toLong()).toInt().coerceIn(0, 999)
    }

    /**
     * Compact one-line node format used in prompts:
     * `[3] 密码 (Edit,password, 500,700)`.
     */
    fun formatNode(node: UiNode): String {
        val type = if (node.editable) {
            "Edit"
        } else {
            buildList {
                if (node.clickable) add("Click")
                if (node.longClickable) add("Long")
                if (node.scrollable) add("Scroll")
                if (node.checkable) add("Check")
            }.ifEmpty { listOf("Text") }.joinToString(",")
        }
        val flags = if (node.password) ",password" else ""
        val textPart = if (node.text.isBlank()) "" else " ${node.text}"
        return "[${node.index}]$textPart ($type$flags, ${node.normX},${node.normY})"
    }

    /** Folds whitespace, removes quotes, and truncates text for token efficiency. */
    internal fun cleanText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var text = raw.replace(Regex("\\s+"), " ").trim()
        text = text.replace("\"", "").replace("“", "").replace("”", "")
        text = text.trim()
        return if (text.length > MAX_TEXT_LENGTH) text.take(MAX_TEXT_LENGTH) else text
    }

    private fun isActionable(node: AccessibilityNodeInfo): Boolean =
        safe(false) { node.isClickable } ||
            safe(false) { node.isLongClickable } ||
            safe(false) { node.isEditable } ||
            safe(false) { node.isScrollable } ||
            safe(false) { node.isCheckable }

    private fun extractRawText(node: AccessibilityNodeInfo): String {
        val candidates = listOf(
            runCatching { node.text }.getOrNull(),
            runCatching { node.contentDescription }.getOrNull(),
            runCatching { node.hintText }.getOrNull(),
        )
        return candidates.firstOrNull { !it.isNullOrBlank() }?.toString().orEmpty()
    }

    /**
     * Collects text from a non-actionable subtree so an icon-only button still has a label.
     * Actionable children are intentionally skipped here; they become their own snapshot entries.
     */
    private fun collectChildText(node: AccessibilityNodeInfo): String {
        val texts = LinkedHashSet<String>()

        fun visit(parent: AccessibilityNodeInfo, depth: Int) {
            if (depth >= MAX_MERGE_DEPTH || texts.size >= MAX_MERGED_TEXTS) return
            val count = safe(0) { parent.childCount }
            for (i in 0 until count) {
                if (texts.size >= MAX_MERGED_TEXTS) return
                val child = runCatching { parent.getChild(i) }.getOrNull() ?: continue
                try {
                    if (isActionable(child)) continue
                    if (safe(false) { child.isVisibleToUser }) {
                        val text = cleanText(extractRawText(child))
                        if (text.isNotBlank()) texts.add(text)
                    }
                    visit(child, depth + 1)
                } finally {
                    recycleNode(child)
                }
            }
        }

        visit(node, 0)
        return texts.joinToString(" ")
    }

    /** Returns screen-clamped bounds, or null when the node is empty or fully off-screen. */
    private fun clippedBounds(
        node: AccessibilityNodeInfo,
        width: Int,
        height: Int,
    ): Rect? {
        val bounds = Rect()
        val ok = runCatching { node.getBoundsInScreen(bounds) }.isSuccess
        if (!ok) return null
        if (bounds.width() <= 0 || bounds.height() <= 0) return null
        if (bounds.right <= 0 || bounds.bottom <= 0 || bounds.left >= width || bounds.top >= height) {
            return null
        }
        bounds.left = bounds.left.coerceIn(0, width - 1)
        bounds.top = bounds.top.coerceIn(0, height - 1)
        bounds.right = bounds.right.coerceIn(bounds.left + 1, width)
        bounds.bottom = bounds.bottom.coerceIn(bounds.top + 1, height)
        return bounds
    }

    private inline fun <T> safe(default: T, block: () -> T): T =
        try {
            block()
        } catch (_: RuntimeException) {
            default
        }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo?) {
        if (node == null) return
        runCatching { node.recycle() }
    }

    @Suppress("DEPRECATION")
    private fun recycleWindow(window: AccessibilityWindowInfo?) {
        if (window == null) return
        runCatching { window.recycle() }
    }
}
