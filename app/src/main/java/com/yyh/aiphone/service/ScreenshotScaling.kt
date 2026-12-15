package com.yyh.aiphone.service

/**
 * Pixel sizing for screenshot uploads. The limit is a maximum width, not a maximum longest side:
 * portrait phone screenshots must keep a readable width (720 px) instead of being shrunk to about
 * 335x720 just because the height is the longest edge.
 */
object ScreenshotScaling {

    fun fitWidth(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1 to 1
        val limit = maxWidth.coerceAtLeast(1)
        if (width <= limit) return width to height
        val scaledHeight = (height.toLong() * limit / width.toInt())
            .toInt()
            .coerceAtLeast(1)
        return limit to scaledHeight
    }
}
