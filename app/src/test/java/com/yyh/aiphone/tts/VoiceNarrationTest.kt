package com.yyh.aiphone.tts

import com.yyh.aiphone.agent.AgentAction
import com.yyh.aiphone.agent.ScreenSnapshot
import com.yyh.aiphone.agent.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceNarrationTest {

    @Test
    fun `tap uses the node text`() {
        assertEquals(
            "正在点击 瑞幸咖啡",
            VoiceNarration.describe(
                AgentAction.Tap(2),
                snapshot(node(2, "瑞幸咖啡")),
            ),
        )
    }

    @Test
    fun `tap falls back when text is blank or the node is missing`() {
        assertEquals(
            "正在点击屏幕",
            VoiceNarration.describe(AgentAction.Tap(1), snapshot(node(1, "   "))),
        )
        assertEquals(
            "正在点击屏幕",
            VoiceNarration.describe(AgentAction.Tap(9), snapshot(node(1, "搜索框"))),
        )
        assertEquals(
            "正在点击屏幕",
            VoiceNarration.describe(AgentAction.Tap(null), snapshot(node(1, "搜索框"))),
        )
        assertEquals(
            "正在点击屏幕",
            VoiceNarration.describe(AgentAction.TapXy(500, 500), snapshot()),
        )
    }

    @Test
    fun `input never speaks the typed text`() {
        val result = VoiceNarration.describe(
            AgentAction.Input(1, "我的密码是 123456"),
            snapshot(node(1, "密码框")),
        )
        assertEquals("正在输入内容", result)
        assertFalse(result.orEmpty().contains("123456"))
        assertFalse(result.orEmpty().contains("密码"))
    }

    @Test
    fun `simple actions map to fixed phrases`() {
        assertEquals(
            "正在滑动屏幕",
            VoiceNarration.describe(AgentAction.Swipe(500, 800, 500, 200), snapshot()),
        )
        assertEquals("正在返回", VoiceNarration.describe(AgentAction.Back, snapshot()))
        assertEquals("正在回到桌面", VoiceNarration.describe(AgentAction.Home, snapshot()))
        assertEquals(
            "正在打开应用",
            VoiceNarration.describe(AgentAction.OpenApp("com.tencent.mm"), snapshot()),
        )
    }

    @Test
    fun `wait ask human done and choose are silent`() {
        assertNull(VoiceNarration.describe(AgentAction.Wait(1000), snapshot()))
        assertNull(VoiceNarration.describe(AgentAction.AskHuman("请确认支付"), snapshot()))
        assertNull(VoiceNarration.describe(AgentAction.Done("已打开订单页"), snapshot()))
        assertNull(VoiceNarration.describe(AgentAction.Choose(listOf(1, 2), "选一个"), snapshot()))
    }

    @Test
    fun `long node text is truncated`() {
        val result = VoiceNarration.describe(
            AgentAction.Tap(1),
            snapshot(node(1, "一".repeat(100))),
        )
        assertTrue(result != null)
        assertTrue(result.orEmpty().length <= VoiceNarration.MAX_LENGTH)
        assertTrue(result.orEmpty().startsWith("正在点击 "))
        assertTrue(result.orEmpty().endsWith("…"))
    }

    @Test
    fun `node text whitespace is normalized`() {
        assertEquals(
            "正在点击 确认 支付",
            VoiceNarration.describe(
                AgentAction.Tap(1),
                snapshot(node(1, "  确认\n支付\t ")),
            ),
        )
    }

    @Test
    fun `done summary is prefixed and truncated`() {
        assertEquals(
            "任务完成：已打开订单确认页",
            VoiceNarration.describeDone("已打开订单确认页"),
        )
        assertEquals("任务完成", VoiceNarration.describeDone("   "))

        val long = VoiceNarration.describeDone("一".repeat(100))
        assertTrue(long.length <= VoiceNarration.MAX_DONE_LENGTH)
        assertTrue(long.startsWith("任务完成："))
        assertTrue(long.endsWith("…"))
    }

    private fun snapshot(vararg nodes: UiNode): ScreenSnapshot = ScreenSnapshot(
        packageName = "com.example.test",
        windowClassName = null,
        width = 1080,
        height = 2400,
        nodes = nodes.toList(),
        truncated = false,
        timestampMillis = 0L,
    )

    private fun node(index: Int, text: String): UiNode = UiNode(
        index = index,
        text = text,
        className = "android.widget.TextView",
        clickable = true,
        longClickable = false,
        editable = false,
        scrollable = false,
        checkable = false,
        checked = false,
        enabled = true,
        password = false,
        selected = false,
        left = 0,
        top = 0,
        right = 0,
        bottom = 0,
        centerX = 0,
        centerY = 0,
        normX = 0,
        normY = 0,
    )
}
