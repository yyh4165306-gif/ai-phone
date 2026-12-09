package com.yyh.aiphone.agent

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

/**
 * Parses the XML produced by `uiautomator dump` into the same [ScreenSnapshot] used by the
 * accessibility path.
 *
 * Uses only `javax.xml` + plain Kotlin (no Android classes) so the parser can run in JVM unit tests.
 * It is only invoked as a fallback when both accessibility reads returned an empty tree.
 */
object UiautomatorTreeParser {

    internal const val MAX_NODES = 80
    internal const val MAX_VISITED_NODES = 800

    private const val TAG_HIERARCHY = "hierarchy"
    private const val TAG_NODE = "node"
    private const val OWN_PACKAGE = "com.yyh.aiphone"
    private const val OWN_DEBUG_PACKAGE = "com.yyh.aiphone.debug"

    private val OWN_PACKAGES = setOf(OWN_PACKAGE, OWN_DEBUG_PACKAGE)
    private val BOUNDS_REGEX =
        Regex("""\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]\s*\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]""")

    /** Returns null for unreadable XML; an empty snapshot is valid when no node qualifies. */
    fun parse(xml: String, screenWidth: Int, screenHeight: Int): ScreenSnapshot? {
        if (xml.isBlank() || screenWidth <= 0 || screenHeight <= 0) return null

        val document = runCatching {
            newDocumentBuilderFactory()
                .newDocumentBuilder()
                .parse(InputSource(StringReader(xml)))
        }.getOrNull() ?: return null

        val hierarchy = document.documentElement ?: return null
        if (hierarchy.tagName != TAG_HIERARCHY) return null

        val nodes = ArrayList<UiNode>(MAX_NODES)
        var truncated = false
        var visited = 0
        var packageName = hierarchy.attribute("package").takeIf { it.isNotBlank() }
        var windowClassName = hierarchy.attribute("class").takeIf { it.isNotBlank() }
        var firstNode = true

        fun visitNode(element: Element) {
            if (nodes.size >= MAX_NODES || visited >= MAX_VISITED_NODES) {
                truncated = true
                return
            }
            visited++

            val nodePackage = element.attribute("package")
            val className = element.attribute("class")
            if (firstNode) {
                firstNode = false
                if (packageName == null) packageName = nodePackage.takeIf { it.isNotBlank() }
                if (windowClassName == null) windowClassName = className.takeIf { it.isNotBlank() }
            }

            val rawText = element.attribute("text").takeIf { it.isNotBlank() }
                ?: element.attribute("content-desc")
            val text = UiTreePruner.cleanText(rawText)
            val clickable = element.bool("clickable")
            val longClickable = element.bool("long-clickable")
            val scrollable = element.bool("scrollable")
            val checkable = element.bool("checkable")
            val actionable = clickable || longClickable || scrollable || checkable
            val bounds = parseBounds(element.attribute("bounds"))
                ?.let { clipToScreen(it, screenWidth, screenHeight) }

            if (nodePackage !in OWN_PACKAGES && bounds != null && (actionable || text.isNotBlank())) {
                if (nodes.size >= MAX_NODES) {
                    truncated = true
                    return
                }
                val left = bounds[0]
                val top = bounds[1]
                val right = bounds[2]
                val bottom = bounds[3]
                // Same simple rule as UiTreePruner: a label painted inside an actionable parent is
                // a duplicate, while repeated controls with overlapping bounds are kept.
                val duplicate = text.isNotBlank() && nodes.any { existing ->
                    existing.text == text &&
                        existing.left <= right &&
                        existing.right >= left &&
                        existing.top <= bottom &&
                        existing.bottom >= top &&
                        (existing.clickable || existing.editable ||
                            existing.scrollable || existing.checkable || !actionable)
                }
                if (!duplicate) {
                    val centerX = (left + right) / 2
                    val centerY = (top + bottom) / 2
                    nodes.add(
                        UiNode(
                            index = nodes.size + 1,
                            text = text,
                            className = className,
                            clickable = clickable,
                            longClickable = longClickable,
                            // `uiautomator dump` has no editable attribute; EditText is the one
                            // class we can map safely so the model knows it can type here.
                            editable = className.contains("EditText", ignoreCase = true),
                            scrollable = scrollable,
                            checkable = checkable,
                            checked = element.bool("checked"),
                            enabled = element.bool("enabled"),
                            password = element.bool("password"),
                            selected = element.bool("selected"),
                            left = left,
                            top = top,
                            right = right,
                            bottom = bottom,
                            centerX = centerX,
                            centerY = centerY,
                            normX = UiTreePruner.normalize(centerX, screenWidth),
                            normY = UiTreePruner.normalize(centerY, screenHeight),
                            // uiautomator dump has no hint attribute; content-desc/resource-id
                            // still help the executor decide whether this is a search box.
                            contentDescription = UiTreePruner.cleanText(
                                element.attribute("content-desc"),
                            ),
                            viewId = element.attribute("resource-id"),
                        ),
                    )
                }
            }

            val children = element.childNodes
            for (index in 0 until children.length) {
                if (nodes.size >= MAX_NODES || visited >= MAX_VISITED_NODES) {
                    truncated = true
                    break
                }
                val child = children.item(index)
                if (child is Element && child.tagName == TAG_NODE) visitNode(child)
            }
        }

        val hierarchyChildren = hierarchy.childNodes
        for (index in 0 until hierarchyChildren.length) {
            val child = hierarchyChildren.item(index)
            if (child is Element && child.tagName == TAG_NODE) visitNode(child)
        }

        return ScreenSnapshot(
            packageName = packageName,
            windowClassName = windowClassName,
            width = screenWidth,
            height = screenHeight,
            nodes = nodes,
            truncated = truncated,
            timestampMillis = System.currentTimeMillis(),
            source = "uiautomator",
        )
    }

    private fun newDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isExpandEntityReferences = false
            runCatching {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
        }

    private fun Element.attribute(name: String): String = getAttribute(name).orEmpty()

    private fun Element.bool(name: String): Boolean =
        attribute(name).equals("true", ignoreCase = true)

    /** Parses `[l,t][r,b]`; returns null for malformed or non-positive rectangles. */
    private fun parseBounds(raw: String): IntArray? {
        if (raw.isBlank()) return null
        val match = BOUNDS_REGEX.matchEntire(raw.trim()) ?: return null
        val left = match.groupValues[1].toIntOrNull() ?: return null
        val top = match.groupValues[2].toIntOrNull() ?: return null
        val right = match.groupValues[3].toIntOrNull() ?: return null
        val bottom = match.groupValues[4].toIntOrNull() ?: return null
        if (right <= left || bottom <= top) return null
        return intArrayOf(left, top, right, bottom)
    }

    /** Clips to the screen like UiTreePruner; null when the node is fully off-screen. */
    private fun clipToScreen(bounds: IntArray, width: Int, height: Int): IntArray? {
        val left = bounds[0]
        val top = bounds[1]
        val right = bounds[2]
        val bottom = bounds[3]
        if (right <= 0 || bottom <= 0 || left >= width || top >= height) return null
        val clippedLeft = left.coerceIn(0, width - 1)
        val clippedTop = top.coerceIn(0, height - 1)
        val clippedRight = right.coerceIn(clippedLeft + 1, width)
        val clippedBottom = bottom.coerceIn(clippedTop + 1, height)
        return intArrayOf(clippedLeft, clippedTop, clippedRight, clippedBottom)
    }
}
