package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiautomatorTreeParserTest {

    @Test
    fun `parses text content desc flags bounds and normalized coordinates`() {
        val snapshot = UiautomatorTreeParser.parse(SAMPLE_XML, 1080, 2400)

        assertNotNull(snapshot)
        requireNotNull(snapshot)
        assertEquals("com.tencent.mm", snapshot.packageName)
        assertEquals("android.widget.FrameLayout", snapshot.windowClassName)
        assertEquals(1080, snapshot.width)
        assertEquals(2400, snapshot.height)
        assertEquals("uiautomator", snapshot.source)
        assertEquals(3, snapshot.nodes.size)

        val search = snapshot.nodes[0]
        assertEquals(1, search.index)
        assertEquals("搜索", search.text)
        assertEquals("com.tencent.mm:id/search_input", search.viewId)
        assertTrue(search.contentDescription.isEmpty())
        assertTrue(search.clickable)
        assertFalse(search.password)
        assertEquals(
            UiTreePruner.normalize((0 + 540) / 2, 1080),
            search.normX,
        )
        assertEquals(
            UiTreePruner.normalize((100 + 200) / 2, 2400),
            search.normY,
        )

        val icon = snapshot.nodes[1]
        // Text is empty, so content-desc becomes the label.
        assertEquals("瑞幸咖啡", icon.text)
        assertEquals("瑞幸咖啡", icon.contentDescription)
        assertTrue(icon.viewId.isEmpty())
        assertTrue(icon.clickable)

        val password = snapshot.nodes[2]
        assertEquals("密码", password.text)
        assertTrue(password.password)
        assertTrue(password.clickable)

        assertEquals(
            "app: com.tencent.mm | screen 1080x2400 | via uiautomator",
            snapshot.formatForPrompt().lines().first(),
        )
    }

    @Test
    fun `invalid xml malformed bounds and non hierarchy roots do not throw`() {
        assertNull(UiautomatorTreeParser.parse("", 1080, 2400))
        assertNull(UiautomatorTreeParser.parse("not xml at all", 1080, 2400))
        assertNull(UiautomatorTreeParser.parse("<hierarchy><node", 1080, 2400))
        assertNull(UiautomatorTreeParser.parse("<root/>", 1080, 2400))
        assertNull(UiautomatorTreeParser.parse(SAMPLE_XML, 0, 2400))

        val invalidBounds = UiautomatorTreeParser.parse(
            """
            <hierarchy rotation="0">
              <node text="" class="android.widget.FrameLayout" package="com.tencent.mm"
                    clickable="false" bounds="[0,0][1080,2400]">
                <node text="坏节点" class="android.widget.TextView" package="com.tencent.mm"
                      clickable="true" bounds="[500,500][400,400]" />
                <node text="屏幕外" class="android.widget.TextView" package="com.tencent.mm"
                      clickable="true" bounds="[2000,3000][2200,3200]" />
                <node text="" class="android.view.View" package="com.tencent.mm"
                      clickable="false" bounds="[0,0][100,100]" />
              </node>
            </hierarchy>
            """.trimIndent(),
            1080,
            2400,
        )
        assertNotNull(invalidBounds)
        assertTrue(invalidBounds!!.nodes.isEmpty())
    }

    @Test
    fun `filters nodes that belong to this app including debug package`() {
        val xml = """
            <hierarchy rotation="0">
              <node text="AI" class="android.widget.FrameLayout" package="com.yyh.aiphone"
                    clickable="false" bounds="[0,0][1080,2400]">
                <node text="悬浮球" class="android.widget.TextView" package="com.yyh.aiphone"
                      clickable="true" bounds="[800,100][1000,300]" />
                <node text="调试浮层" class="android.widget.TextView" package="com.yyh.aiphone.debug"
                      clickable="true" bounds="[800,400][1000,600]" />
              </node>
            </hierarchy>
        """.trimIndent()

        val snapshot = UiautomatorTreeParser.parse(xml, 1080, 2400)

        assertNotNull(snapshot)
        assertTrue(snapshot!!.nodes.isEmpty())
    }

    @Test
    fun `deduplicates same text with overlapping bounds`() {
        val xml = """
            <hierarchy rotation="0">
              <node text="" class="android.widget.FrameLayout" package="com.tencent.mm"
                    clickable="false" bounds="[0,0][1080,2400]">
                <node text="确认" class="android.widget.Button" package="com.tencent.mm"
                      clickable="true" bounds="[100,100][300,200]" />
                <node text="确认" class="android.widget.Button" package="com.tencent.mm"
                      clickable="true" bounds="[120,110][320,210]" />
              </node>
            </hierarchy>
        """.trimIndent()

        val snapshot = UiautomatorTreeParser.parse(xml, 1080, 2400)

        assertNotNull(snapshot)
        assertEquals(1, snapshot!!.nodes.size)
        assertEquals("确认", snapshot.nodes[0].text)
    }

    @Test
    fun `caps parsed nodes at eighty`() {
        val children = buildString {
            for (index in 0 until 100) {
                val left = (index % 10) * 100
                val top = (index / 10) * 100
                append(
                    "<node text=\"节点$index\" class=\"android.widget.TextView\" " +
                        "package=\"com.tencent.mm\" clickable=\"true\" " +
                        "bounds=\"[$left,$top][${left + 50},${top + 50}]\" />",
                )
            }
        }
        val xml = """
            <hierarchy rotation="0">
              <node text="" class="android.widget.FrameLayout" package="com.tencent.mm"
                    clickable="false" bounds="[0,0][1080,10000]">
                $children
              </node>
            </hierarchy>
        """.trimIndent()

        val snapshot = UiautomatorTreeParser.parse(xml, 1080, 10000)

        assertNotNull(snapshot)
        assertEquals(UiautomatorTreeParser.MAX_NODES, snapshot!!.nodes.size)
        assertTrue(snapshot.truncated)
        assertEquals(1, snapshot.nodes.first().index)
        assertEquals(UiautomatorTreeParser.MAX_NODES, snapshot.nodes.last().index)
    }

    private companion object {
        val SAMPLE_XML = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes" ?>
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout"
                    package="com.tencent.mm" content-desc="" checkable="false" checked="false"
                    clickable="false" enabled="true" focusable="false" focused="false"
                    scrollable="false" long-clickable="false" password="false" selected="false"
                    bounds="[0,0][1080,2400]">
                <node index="0" text="搜索" class="android.widget.EditText"
                      package="com.tencent.mm" resource-id="com.tencent.mm:id/search_input"
                      content-desc="" checkable="false" checked="false"
                      clickable="true" enabled="true" long-clickable="false" password="false"
                      selected="false" bounds="[0,100][540,200]" />
                <node index="1" text="" class="android.widget.Button"
                      package="com.tencent.mm" content-desc="瑞幸咖啡" checkable="false"
                      checked="false" clickable="true" enabled="true" long-clickable="false"
                      password="false" selected="false" bounds="[600,300][900,450]" />
                <node index="2" text="密码" class="android.widget.EditText"
                      package="com.tencent.mm" content-desc="" checkable="false" checked="false"
                      clickable="true" enabled="true" long-clickable="false" password="true"
                      selected="false" bounds="[0,700][1080,800]" />
                <node index="3" text="AI" class="android.widget.TextView"
                      package="com.yyh.aiphone" content-desc="" checkable="false" checked="false"
                      clickable="true" enabled="true" long-clickable="false" password="false"
                      selected="false" bounds="[800,2100][1000,2300]" />
                <node index="4" text="调试浮层" class="android.widget.TextView"
                      package="com.yyh.aiphone.debug" content-desc="" checkable="false"
                      checked="false" clickable="true" enabled="true" long-clickable="false"
                      password="false" selected="false" bounds="[800,1900][1000,2000]" />
                <node index="5" text="" class="android.view.View" package="com.tencent.mm"
                      content-desc="" checkable="false" checked="false" clickable="false"
                      enabled="true" long-clickable="false" password="false" selected="false"
                      bounds="[0,0][1080,100]" />
              </node>
            </hierarchy>
        """.trimIndent()
    }
}
