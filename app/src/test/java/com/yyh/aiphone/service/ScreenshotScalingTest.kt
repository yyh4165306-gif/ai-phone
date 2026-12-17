package com.yyh.aiphone.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenshotScalingTest {

    @Test
    fun `portrait scaling keeps the original aspect ratio`() {
        val (width, height) = ScreenshotScaling.fitWidth(1080, 2316, 720)
        assertEquals(720, width)
        assertEquals(1544, height)
        assertEquals(1080.0 / 2316.0, width.toDouble() / height, 1e-9)
    }

    @Test
    fun `portrait screenshots keep the requested width instead of fitting the longest side`() {
        assertEquals(720 to 1544, ScreenshotScaling.fitWidth(1080, 2316, 720))
        assertEquals(720 to 1600, ScreenshotScaling.fitWidth(1080, 2400, 720))
    }

    @Test
    fun `landscape screenshots keep their aspect ratio`() {
        assertEquals(720 to 336, ScreenshotScaling.fitWidth(2316, 1080, 720))
    }

    @Test
    fun `screenshots narrower than the limit are not enlarged`() {
        assertEquals(500 to 800, ScreenshotScaling.fitWidth(500, 800, 720))
    }

    @Test
    fun `degenerate sizes stay positive`() {
        assertEquals(1 to 1, ScreenshotScaling.fitWidth(0, 100, 720))
        assertEquals(1 to 1, ScreenshotScaling.fitWidth(1080, 0, 720))
        assertEquals(1 to 1, ScreenshotScaling.fitWidth(10, 10, 0))
    }
}
