package com.yyh.aiphone.service

/**
 * Pixel sizing for screenshot uploads. The limit is a maximum width, not a maximum longest side:
 * portrait phone screenshots must keep a readable width (720 px) instead of being shrunk to about
 * 335x720 just because the height is the longest edge.
 *
 * Scaling is uniform (one scale factor for both axes, rounded to the nearest pixel), with no crop
 * or padding. Coordinates are not derived from these dimensions: the vision model returns
 * normalized 0..999 positions and [com.yyh.aiphone.agent.ScreenCoordinates] maps them to the real
 * display size.
 */
object ScreenshotScaling {

    fun fitWidth(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1 to 1
        val limit = maxWidth.coerceAtLeast(1)
        if (width <= limit) return width to height
        val scaledHeight = ((height.toLong() * limit + width / 2L) / width.toLong())
            .toInt()
            .coerceAtLeast(1)
        return limit to scaledHeight
    }
}
