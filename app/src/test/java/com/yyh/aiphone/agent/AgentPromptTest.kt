package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptTest {

    @Test
    fun `system prompt is static and contains every action`() {
        val prompt = AgentPrompt.SYSTEM_PROMPT
        assertTrue(prompt.startsWith("你是 Android GUI Agent。"))
        listOf(
            "\"tap\"",
            "\"tap_xy\"",
            "\"input\"",
            "\"choose\"",
            "\"swipe\"",
            "\"back\"",
            "\"home\"",
            "\"open_app\"",
            "\"wait\"",
            "\"ask_human\"",
            "\"done\"",
        ).forEach { action ->
            assertTrue("missing $action", prompt.contains(action))
        }
        assertTrue(prompt.contains("不要替用户点第一个"))
        assertTrue(prompt.contains("程序会自动转拼音"))
        assertFalse(prompt.contains("Step"))
        assertFalse(prompt.contains("202"))
    }

    @Test
    fun `user message keeps only the latest ten history lines`() {
        val history = (1..12).map { "Step$it: tap [$it] 项目$it" }
        val message = AgentPrompt.buildUserMessage(
            goal = "打开微信给温水瓶奏奏发送消息说你好",
            history = history,
            tree = "[1] 搜索 (Edit, 500,120)\n[2] 发送 (Click, 900,1500)",
        )

        assertTrue(message.contains("用户目标：打开微信给温水瓶奏奏发送消息说你好"))
        assertTrue(message.contains("已完成步骤："))
        assertFalse(message.contains("Step1:"))
        assertFalse(message.contains("Step2:"))
        assertTrue(message.contains("Step3: tap [3] 项目3"))
        assertTrue(message.contains("Step12: tap [12] 项目12"))
        assertTrue(message.contains("当前界面："))
        assertTrue(message.contains("[2] 发送 (Click, 900,1500)"))
        assertEquals(1, message.split("Step3:").size - 1)
    }

    @Test
    fun `empty history is explicit and tree is appended last`() {
        val message = AgentPrompt.buildUserMessage(
            goal = "打开微信",
            history = emptyList(),
            tree = "app: com.tencent.mm | screen 1080x2340\n[1] 微信 (Click, 500,500)",
        )
        assertTrue(message.contains("已完成步骤：\n（无）"))
        assertTrue(message.trimEnd().endsWith("[1] 微信 (Click, 500,500)"))
    }

    @Test
    fun `vision hint recommends tap xy without changing the static system prompt`() {
        val message = AgentPrompt.buildUserMessage(
            goal = "打开微信",
            history = emptyList(),
            tree = "app: com.tencent.mm | screen 1080x2340 | via vision\n[1] 微信 (Click, 500,500)",
            visionHint = true,
        )
        assertTrue(message.contains("当前界面来自截图识别"))
        assertTrue(message.contains("tap_xy"))
        assertFalse(AgentPrompt.SYSTEM_PROMPT.contains("当前界面来自截图识别"))
    }
}
