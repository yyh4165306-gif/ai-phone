package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionTreeParserTest {

    @Test
    fun `parses element lines with real screen dimensions and types`() {
        val raw = """
            [1] 搜索 (Click, 500,120)
            [2] 输入框 (Edit, 300,400)
            [3] 列表 (Scroll, 500,800)
            [4] 纯文本 (Text, 100,100)
        """.trimIndent()

        val snapshot = VisionTreeParser.parse(raw, 1080, 2400, "com.tencent.mm")

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        assertEquals("vision", snapshot.source)
        assertEquals(1080, snapshot.width)
        assertEquals(2400, snapshot.height)
        assertEquals("com.tencent.mm", snapshot.packageName)
        assertEquals(4, snapshot.nodes.size)
        assertTrue(snapshot.formatForPrompt().lines().first().endsWith("| via vision"))

        assertEquals(1, snapshot.nodes[0].index)
        assertTrue(snapshot.nodes[0].clickable)
        assertFalse(snapshot.nodes[0].editable)
        assertTrue(snapshot.nodes[1].editable)
        assertTrue(snapshot.nodes[2].scrollable)
        assertFalse(snapshot.nodes[3].clickable)
        assertFalse(snapshot.nodes[3].editable)
        assertFalse(snapshot.nodes[3].scrollable)
    }

    @Test
    fun `renumbers nodes and tolerates markdown and full width punctuation`() {
        val raw = """
            - **[7] 微信 （Click，100，200）**
            * [9] 输入框 (edit, 300, 400)
            `[12] 列表 (SCROLL, 500, 600)`
        """.trimIndent()

        val snapshot = VisionTreeParser.parse(raw, 1080, 2400)

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        assertEquals(3, snapshot.nodes.size)
        assertEquals(listOf(1, 2, 3), snapshot.nodes.map { it.index })
        assertEquals("微信", snapshot.nodes[0].text)
        assertEquals("输入框", snapshot.nodes[1].text)
        assertEquals("列表", snapshot.nodes[2].text)
        assertTrue(snapshot.nodes[0].clickable)
        assertTrue(snapshot.nodes[1].editable)
        assertTrue(snapshot.nodes[2].scrollable)
    }

    @Test
    fun `synthesized bounds stay inside the real screen`() {
        val raw = """
            [1] 左上 (Click, -100,-100)
            [2] 右下 (Click, 1200,1200)
            [3] 中间 (Click, 500,500)
        """.trimIndent()

        val snapshot = VisionTreeParser.parse(raw, 1080, 2400)

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        snapshot.nodes.forEach { node ->
            assertTrue(node.left >= 0)
            assertTrue(node.top >= 0)
            assertTrue(node.right <= 1080)
            assertTrue(node.bottom <= 2400)
            assertTrue(node.right > node.left)
            assertTrue(node.bottom > node.top)
            assertTrue(node.centerX in node.left..node.right)
            assertTrue(node.centerY in node.top..node.bottom)
        }
        val topLeft = snapshot.nodes[0]
        assertTrue(topLeft.left == 0)
        assertTrue(topLeft.top == 0)
        val bottomRight = snapshot.nodes[1]
        assertTrue(bottomRight.right == 1080)
        assertTrue(bottomRight.bottom == 2400)
    }

    @Test
    fun `maps tap button and input type synonyms and keeps unknown types inert`() {
        val raw = """
            [1] 按钮 (Button, 500,500)
            [2] 输入框 (Input, 300,400)
            [3] 点击区 (Tap, 100,100)
            [4] 纯文本 (Unknownword, 200,200)
        """.trimIndent()

        val snapshot = VisionTreeParser.parse(raw, 1080, 2400)

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        assertEquals(4, snapshot.nodes.size)
        assertTrue(snapshot.nodes[0].clickable)
        assertTrue(snapshot.nodes[1].editable)
        assertTrue(snapshot.nodes[2].clickable)
        assertFalse(snapshot.nodes[3].clickable)
        assertFalse(snapshot.nodes[3].editable)
        assertFalse(snapshot.nodes[3].scrollable)
    }

    @Test
    fun `click and edit nodes get enlarged synthetic bounds`() {
        val snapshot = VisionTreeParser.parse(
            """
            [1] 按钮 (Click, 500,500)
            [2] 输入框 (Edit, 300,300)
            """.trimIndent(),
            1080,
            2400,
        )

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        val click = snapshot.nodes[0]
        val edit = snapshot.nodes[1]
        assertTrue(click.right - click.left >= VisionTreeParser.CLICK_HALF_SIZE_PX * 2)
        assertTrue(edit.right - edit.left >= VisionTreeParser.EDIT_HALF_SIZE_PX * 2)
    }

    @Test
    fun `empty replies and replies without valid lines return null`() {
        assertNull(VisionTreeParser.parse("", 1080, 2400))
        assertNull(VisionTreeParser.parse("EMPTY", 1080, 2400))
        assertNull(VisionTreeParser.parse(" empty \n", 1080, 2400))
        assertNull(VisionTreeParser.parse("没有识别到任何元素", 1080, 2400))
        assertNull(VisionTreeParser.parse("[1] 搜索 (Click, 500,120)", 0, 2400))
        assertNull(VisionTreeParser.parse("[1] 搜索 (Click, 500,120)", 1080, 0))
    }

    @Test
    fun `accepts literal n placeholders and unnumbered element lines`() {
        val raw = """
            [n] 37g (Click, 550,260)
            [n] 找能量 (Click, 880,660)
            返回 (Click, 50,70)
        """.trimIndent()

        val snapshot = VisionTreeParser.parse(raw, 1080, 2316)

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        assertEquals(3, snapshot.nodes.size)
        assertEquals(listOf("37g", "找能量", "返回"), snapshot.nodes.map { it.text })
        assertEquals(listOf(1, 2, 3), snapshot.nodes.map { it.index })
        assertTrue(snapshot.nodes.all { it.clickable })
    }

    @Test
    fun `caps nodes at forty and marks the snapshot truncated`() {
        val raw = (1..45).joinToString("\n") { index ->
            "[$index] 节点$index (Click, ${index * 10},${index * 10})"
        }

        val snapshot = VisionTreeParser.parse(raw, 1080, 2400)

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        assertEquals(VisionTreeParser.MAX_NODES, snapshot.nodes.size)
        assertTrue(snapshot.truncated)
        assertEquals(1, snapshot.nodes.first().index)
        assertEquals(VisionTreeParser.MAX_NODES, snapshot.nodes.last().index)
    }
}
