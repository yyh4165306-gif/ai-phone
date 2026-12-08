package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreePrunerTest {

    @Test
    fun `normalize clamps to 0 999 and handles tiny sizes`() {
        assertEquals(0, UiTreePruner.normalize(0, 100))
        assertEquals(999, UiTreePruner.normalize(99, 100))
        assertEquals(504, UiTreePruner.normalize(50, 100))
        assertEquals(999, UiTreePruner.normalize(500, 100))
        assertEquals(0, UiTreePruner.normalize(-20, 100))
        assertEquals(0, UiTreePruner.normalize(5, 1))
        assertEquals(0, UiTreePruner.normalize(5, 0))
        assertEquals(0, UiTreePruner.normalize(5, -3))
    }

    @Test
    fun `clean text folds whitespace strips quotes and truncates`() {
        assertEquals("hello world", UiTreePruner.cleanText("  hello \n\t world  "))
        assertEquals("你好世界", UiTreePruner.cleanText("\"你好\u201C世界\u201D\""))
        assertEquals("", UiTreePruner.cleanText("   \n "))
        assertEquals("", UiTreePruner.cleanText(null))
        assertEquals(
            UiTreePruner.MAX_TEXT_LENGTH,
            UiTreePruner.cleanText("a".repeat(200)).length,
        )
    }

    @Test
    fun `format node uses compact action labels`() {
        assertEquals(
            "[1] 搜索 (Edit, 500,120)",
            UiTreePruner.formatNode(
                node(index = 1, text = "搜索", editable = true, clickable = true, normX = 500, normY = 120),
            ),
        )
        assertEquals(
            "[2] 瑞幸咖啡 (Click, 320,450)",
            UiTreePruner.formatNode(
                node(index = 2, text = "瑞幸咖啡", clickable = true, normX = 320, normY = 450),
            ),
        )
        assertEquals(
            "[3] 密码 (Edit,password, 500,700)",
            UiTreePruner.formatNode(
                node(index = 3, text = "密码", editable = true, password = true, normX = 500, normY = 700),
            ),
        )
        assertEquals(
            "[4] (Click, 10,20)",
            UiTreePruner.formatNode(node(index = 4, clickable = true, normX = 10, normY = 20)),
        )
        assertEquals(
            "[5] 列表 (Click,Scroll, 1,2)",
            UiTreePruner.formatNode(
                node(index = 5, text = "列表", clickable = true, scrollable = true, normX = 1, normY = 2),
            ),
        )
        assertEquals(
            "[6] 选项 (Check, 3,4)",
            UiTreePruner.formatNode(
                node(index = 6, text = "选项", checkable = true, normX = 3, normY = 4),
            ),
        )
        assertEquals(
            "[7] 纯文本 (Text, 5,6)",
            UiTreePruner.formatNode(node(index = 7, text = "纯文本", normX = 5, normY = 6)),
        )
    }

    @Test
    fun `format prompt includes header indexes coordinates and password marker`() {
        val snapshot = ScreenSnapshot(
            packageName = "com.tencent.mm",
            windowClassName = "android.widget.FrameLayout",
            width = 1080,
            height = 2400,
            nodes = listOf(
                node(index = 1, text = "搜索", editable = true, normX = 500, normY = 120),
                node(index = 2, text = "瑞幸咖啡", clickable = true, normX = 320, normY = 450),
                node(index = 3, text = "密码", editable = true, password = true, normX = 500, normY = 700),
            ),
            truncated = false,
            timestampMillis = 0L,
        )

        val lines = snapshot.formatForPrompt().lines()
        assertEquals(4, lines.size)
        assertEquals("app: com.tencent.mm | screen 1080x2400", lines[0])
        assertEquals("[1] 搜索 (Edit, 500,120)", lines[1])
        assertEquals("[2] 瑞幸咖啡 (Click, 320,450)", lines[2])
        assertEquals("[3] 密码 (Edit,password, 500,700)", lines[3])
    }

    @Test
    fun `format prompt handles empty pages and the max node count`() {
        val empty = ScreenSnapshot(
            packageName = null,
            windowClassName = null,
            width = 100,
            height = 200,
            nodes = emptyList(),
            truncated = false,
            timestampMillis = 0L,
        )
        assertEquals("app: (未知) | screen 100x200", empty.formatForPrompt())

        val nodes = (1..60).map { index ->
            node(index = index, text = "节点$index", clickable = true, normX = index, normY = index)
        }
        val full = ScreenSnapshot(
            packageName = "com.example",
            windowClassName = null,
            width = 100,
            height = 200,
            nodes = nodes,
            truncated = true,
            timestampMillis = 0L,
        )
        val lines = full.formatForPrompt().lines()
        assertEquals(61, lines.size)
        assertTrue(full.truncated)
        assertEquals("app: com.example | screen 100x200", lines.first())
        assertTrue(lines[1].startsWith("[1] 节点1 (Click, 1,1)"))
        assertTrue(lines.last().startsWith("[60] 节点60 (Click, 60,60)"))
        assertFalse(lines.contains(""))
    }

    private fun node(
        index: Int,
        text: String = "",
        className: String = "android.widget.TextView",
        clickable: Boolean = false,
        longClickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        enabled: Boolean = true,
        password: Boolean = false,
        selected: Boolean = false,
        normX: Int = 0,
        normY: Int = 0,
    ): UiNode = UiNode(
        index = index,
        text = text,
        className = className,
        clickable = clickable,
        longClickable = longClickable,
        editable = editable,
        scrollable = scrollable,
        checkable = checkable,
        checked = checked,
        enabled = enabled,
        password = password,
        selected = selected,
        left = 0,
        top = 0,
        right = 10,
        bottom = 10,
        centerX = 5,
        centerY = 5,
        normX = normX,
        normY = normY,
    )
}
