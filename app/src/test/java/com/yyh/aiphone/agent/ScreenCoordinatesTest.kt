package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ScreenCoordinatesTest {

    @Test
    fun `normalized coordinates use the real display size not the scaled screenshot`() {
        assertEquals(594, ScreenCoordinates.normToPixel(550, 1080))
        assertEquals(602, ScreenCoordinates.normToPixel(260, 2316))
        assertEquals(0, ScreenCoordinates.normToPixel(0, 1080))
        assertEquals(1079, ScreenCoordinates.normToPixel(999, 1080))
        assertEquals(2315, ScreenCoordinates.normToPixel(999, 2316))
    }

    @Test
    fun `vision parser and tap executor share the same pixel conversion`() {
        val snapshot = VisionTreeParser.parse("[1] 37g (Click, 550,260)", 1080, 2316)
        assertNotNull(snapshot)
        val node = snapshot!!.nodes.single()
        assertEquals(ScreenCoordinates.normToPixel(550, 1080), node.centerX)
        assertEquals(ScreenCoordinates.normToPixel(260, 2316), node.centerY)
        assertEquals(594, node.centerX)
        assertEquals(602, node.centerY)
    }

    @Test
    fun `pixel to normalized round trips within one step`() {
        val sizes = listOf(720, 1080, 1544, 2316)
        for (size in sizes) {
            for (norm in listOf(0, 1, 250, 500, 750, 998, 999)) {
                val pixel = ScreenCoordinates.normToPixel(norm, size)
                val back = ScreenCoordinates.pixelToNorm(pixel, size)
                assertEquals(norm.toDouble(), back.toDouble(), 2.0)
            }
        }
    }
}
