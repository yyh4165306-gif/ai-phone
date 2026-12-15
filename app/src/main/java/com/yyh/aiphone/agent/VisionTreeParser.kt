package com.yyh.aiphone.agent

/**
 * Converts the compact element list returned by [OpenAiClient.describeScreenshot] into the same
 * [ScreenSnapshot] shape as the accessibility/uiautomator paths.
 *
 * Coordinates from the model are normalized 0..999. Bounds are synthesized around the centre
 * because a vision reply carries no rectangles. Screen dimensions must be the real display
 * metrics, never the scaled JPEG size.
 */
object VisionTreeParser {

    internal const val MAX_NODES = 40

    /** Synthesized bounds are intentionally generous so edge taps can still find a label. */
    internal const val CLICK_HALF_SIZE_PX = 64
    internal const val EDIT_HALF_SIZE_PX = 40
    internal const val DEFAULT_HALF_SIZE_PX = 28

    // The prompt shows `[n] 文本 (类型, x,y)`; models often copy the literal "n" instead of
    // numbering, so the index must not require digits. Missing brackets are tolerated too.
    private val LINE_REGEX = Regex(
        """^(?:\[\s*[^\]\s]{1,12}\s*]\s*)?(.*?)\s*\(\s*([A-Za-z]+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*\)\s*$""",
    )

    /** Returns null for EMPTY replies or when no line matches the documented format. */
    fun parse(
        raw: String,
        screenWidth: Int,
        screenHeight: Int,
        packageName: String? = null,
    ): ScreenSnapshot? {
        if (raw.isBlank() || screenWidth <= 0 || screenHeight <= 0) return null
        if (raw.trim().equals("EMPTY", ignoreCase = true)) return null

        val nodes = ArrayList<UiNode>(MAX_NODES)
        var truncated = false
        var matched = 0

        raw.lineSequence().forEach { sourceLine ->
            val line = normalizeLine(sourceLine)
            val match = LINE_REGEX.matchEntire(line) ?: return@forEach
            matched++
            if (nodes.size >= MAX_NODES) {
                truncated = true
                return@forEach
            }
            val text = UiTreePruner.cleanText(
                match.groupValues[1]
                    .replace("**", "")
                    .replace("`", ""),
            )
            val type = match.groupValues[2].lowercase()
            val clickable = type == "click" || type == "tap" || type == "button"
            val editable = type == "edit" || type == "input"
            val xNorm = match.groupValues[3].toIntOrNull()?.coerceIn(0, 999) ?: return@forEach
            val yNorm = match.groupValues[4].toIntOrNull()?.coerceIn(0, 999) ?: return@forEach
            val centerX = normalizedToPixel(xNorm, screenWidth)
            val centerY = normalizedToPixel(yNorm, screenHeight)
            val halfSize = when {
                editable -> EDIT_HALF_SIZE_PX
                clickable -> CLICK_HALF_SIZE_PX
                else -> DEFAULT_HALF_SIZE_PX
            }
            val left = (centerX - halfSize).coerceIn(0, screenWidth - 1)
            val top = (centerY - halfSize).coerceIn(0, screenHeight - 1)
            val right = (centerX + halfSize).coerceIn(left + 1, screenWidth)
            val bottom = (centerY + halfSize).coerceIn(top + 1, screenHeight)
            val clampedCenterX = (left + right) / 2
            val clampedCenterY = (top + bottom) / 2
            nodes.add(
                UiNode(
                    index = nodes.size + 1,
                    text = text,
                    className = "",
                    clickable = clickable,
                    longClickable = false,
                    editable = editable,
                    scrollable = type == "scroll",
                    checkable = false,
                    checked = false,
                    enabled = true,
                    password = false,
                    selected = false,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    centerX = clampedCenterX,
                    centerY = clampedCenterY,
                    normX = UiTreePruner.normalize(clampedCenterX, screenWidth),
                    normY = UiTreePruner.normalize(clampedCenterY, screenHeight),
                ),
            )
        }

        if (nodes.isEmpty()) return null
        if (matched > MAX_NODES) truncated = true
        return ScreenSnapshot(
            packageName = packageName,
            windowClassName = null,
            width = screenWidth,
            height = screenHeight,
            nodes = nodes,
            truncated = truncated,
            timestampMillis = System.currentTimeMillis(),
            source = "vision",
        )
    }

    /**
     * Removes list bullets, Markdown emphasis and full-width punctuation so models that answer with
     * `- **[1] 搜索 （Click，500，120）**` still parse.
     */
    private fun normalizeLine(raw: String): String = raw
        .trim()
        .trim('-', '*', '•', '·', '`', ' ')
        .replace('（', '(')
        .replace('）', ')')
        .replace('，', ',')
        .replace('［', '[')
        .replace('］', ']')
        .replace('　', ' ')
        .trim()
        .trim('*', '`', ' ')

    private fun normalizedToPixel(norm: Int, size: Int): Int {
        if (size <= 1) return 0
        return ((norm.toLong() * (size - 1)) / 999L).toInt()
    }
}
