package com.yyh.aiphone.agent

/**
 * Single conversion point between normalized 0..999 model coordinates and real screen pixels.
 *
 * Vision screenshots are scaled uniformly only for upload; the model's coordinates are normalized
 * (0..999), so conversion always uses the real display dimensions and never the JPEG dimensions.
 * Keeping both directions in one object prevents the parser, safety gate and gesture executor from
 * drifting apart.
 */
object ScreenCoordinates {

    fun normToPixel(value: Int, size: Int): Int {
        if (size <= 1) return 0
        return ((value.coerceIn(0, 999).toLong() * (size - 1)) / 999L).toInt()
    }

    fun pixelToNorm(value: Int, size: Int): Int {
        if (size <= 1) return 0
        return ((value.coerceIn(0, size - 1).toLong() * 999L) / (size - 1).toLong())
            .toInt()
            .coerceIn(0, 999)
    }
}
