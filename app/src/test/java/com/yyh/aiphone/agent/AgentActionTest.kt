package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentActionTest {

    @Test
    fun `parses tap and fenced json`() {
        assertEquals(
            AgentAction.Tap(3),
            AgentAction.parse("{\"action\":\"tap\",\"id\":3}"),
        )
        assertEquals(
            AgentAction.Tap(7),
            AgentAction.parse(
                "好的，下一步：\n```json\n{\"action\":\"tap\",\"id\":7}\n```\n完成",
            ),
        )
    }

    @Test
    fun `tap requires a positive id`() {
        assertNull(AgentAction.parse("{\"action\":\"tap\"}"))
        assertNull(AgentAction.parse("{\"action\":\"tap\",\"id\":0}"))
        assertNull(AgentAction.parse("{\"action\":\"tap\",\"id\":\"abc\"}"))
    }

    @Test
    fun `parses and clamps normalized coordinates`() {
        assertEquals(
            AgentAction.TapXy(500, 800),
            AgentAction.parse("{\"action\":\"tap_xy\",\"x\":500,\"y\":800}"),
        )
        assertEquals(
            AgentAction.TapXy(0, 999),
            AgentAction.parse("{\"action\":\"tap_xy\",\"x\":-20,\"y\":1200}"),
        )
        assertEquals(
            AgentAction.TapXy(10, 20),
            AgentAction.parse("{\"action\":\"tapxy\",\"x\":\"10\",\"y\":\"20\"}"),
        )
        assertNull(AgentAction.parse("{\"action\":\"tap_xy\",\"x\":10}"))
    }

    @Test
    fun `parses input with optional id and rejects blank text`() {
        assertEquals(
            AgentAction.Input(2, "你好"),
            AgentAction.parse("{\"action\":\"input\",\"id\":2,\"text\":\"你好\"}"),
        )
        assertEquals(
            AgentAction.Input(null, "你好"),
            AgentAction.parse("{\"action\":\"input\",\"text\":\" 你好 \"}"),
        )
        assertNull(AgentAction.parse("{\"action\":\"input\",\"id\":2,\"text\":\"   \"}"))
        assertNull(AgentAction.parse("{\"action\":\"input\",\"id\":2}"))
    }

    @Test
    fun `parses swipe points`() {
        assertEquals(
            AgentAction.Swipe(500, 800, 500, 200),
            AgentAction.parse(
                "{\"action\":\"swipe\",\"from\":[500,800],\"to\":[500,200]}",
            ),
        )
        assertNull(AgentAction.parse("{\"action\":\"swipe\",\"from\":[500,800]}"))
        assertNull(AgentAction.parse("{\"action\":\"swipe\",\"from\":[1],\"to\":[2,3]}"))
    }

    @Test
    fun `parses simple commands`() {
        assertEquals(AgentAction.Back, AgentAction.parse("{\"action\":\"back\"}"))
        assertEquals(AgentAction.Home, AgentAction.parse("{\"action\":\"home\"}"))
        assertEquals(
            AgentAction.OpenApp("com.tencent.mm"),
            AgentAction.parse("{\"action\":\"open_app\",\"package\":\"com.tencent.mm\"}"),
        )
        assertEquals(
            AgentAction.OpenApp("com.tencent.mm"),
            AgentAction.parse("{\"action\":\"open_app\",\"pkg\":\"com.tencent.mm\"}"),
        )
        assertNull(AgentAction.parse("{\"action\":\"open_app\",\"package\":\" \"}"))
        assertEquals(
            AgentAction.Wait(800),
            AgentAction.parse("{\"action\":\"wait\",\"ms\":800}"),
        )
        assertNull(AgentAction.parse("{\"action\":\"wait\",\"ms\":0}"))
    }

    @Test
    fun `parses human and terminal actions`() {
        assertEquals(
            AgentAction.AskHuman("请确认金额"),
            AgentAction.parse("{\"action\":\"ask_human\",\"reason\":\"请确认金额\"}"),
        )
        assertEquals(
            AgentAction.Done("消息已发送"),
            AgentAction.parse("{\"action\":\"done\",\"summary\":\"消息已发送\"}"),
        )
        assertNull(AgentAction.parse("{\"action\":\"done\"}"))
        assertNull(AgentAction.parse("{\"action\":\"ask_human\"}"))
    }

    @Test
    fun `parses choose and deduplicates ids`() {
        assertEquals(
            AgentAction.Choose(listOf(3, 5), "找到多个联系人"),
            AgentAction.parse(
                "{\"action\":\"choose\",\"ids\":[3,5],\"reason\":\"找到多个联系人\"}",
            ),
        )
        assertEquals(
            AgentAction.Choose(listOf(3, 5), ""),
            AgentAction.parse("{\"action\":\"choose\",\"ids\":[3,5,3,\"5\"]}"),
        )
        assertEquals(
            AgentAction.Choose(listOf(2, 4, 6, 8), "选择"),
            AgentAction.parse("{\"action\":\"choose\",\"ids\":[2,4,6,8],\"reason\":\"选择\"}"),
        )
    }

    @Test
    fun `choose requires two to four positive distinct ids`() {
        assertNull(AgentAction.parse("{\"action\":\"choose\",\"ids\":[3]}"))
        assertNull(AgentAction.parse("{\"action\":\"choose\",\"ids\":[1,2,3,4,5]}"))
        assertNull(AgentAction.parse("{\"action\":\"choose\",\"ids\":[1,1,1]}"))
        assertNull(AgentAction.parse("{\"action\":\"choose\",\"ids\":[0,-1,2]}"))
        assertNull(AgentAction.parse("{\"action\":\"choose\",\"ids\":\"3,5\"}"))
        assertNull(AgentAction.parse("{\"action\":\"choose\"}"))
    }

    @Test
    fun `parses input pinyin override`() {
        assertEquals(
            AgentAction.Input(1, "温水瓶奏奏", true),
            AgentAction.parse("{\"action\":\"input\",\"id\":1,\"text\":\"温水瓶奏奏\",\"pinyin\":true}"),
        )
        assertEquals(
            AgentAction.Input(1, "你好", false),
            AgentAction.parse("{\"action\":\"input\",\"id\":1,\"text\":\"你好\",\"pinyin\":\"false\"}"),
        )
        assertEquals(
            AgentAction.Input(1, "你好", null),
            AgentAction.parse("{\"action\":\"input\",\"id\":1,\"text\":\"你好\"}"),
        )
    }

    @Test
    fun `repairs a stray quote after numeric fields`() {
        assertEquals(
            AgentAction.Tap(13),
            AgentAction.parse("{\"action\":\"tap\",\"id\":13\"}"),
        )
        assertEquals(
            AgentAction.TapXy(550, 260),
            AgentAction.parse("{\"action\":\"tap_xy\",\"x\":550\",\"y\":260\"}"),
        )
    }

    @Test
    fun `returns null for malformed or unknown input`() {
        assertNull(AgentAction.parse(""))
        assertNull(AgentAction.parse("no json here"))
        assertNull(AgentAction.parse("{\"action\":\"fly\"}"))
        assertNull(AgentAction.parse("{not valid json}"))
        assertNull(AgentAction.parse("[1,2,3]"))
    }

    @Test
    fun `ignores extra fields and trailing text`() {
        val action = AgentAction.parse(
            "{\"action\":\"tap\",\"id\":1,\"confidence\":0.9} 后面还有解释",
        )
        assertTrue(action is AgentAction.Tap)
        assertEquals(1, (action as AgentAction.Tap).id)
    }

    @Test
    fun `skips malformed blocks and picks the first valid action`() {
        assertEquals(
            AgentAction.Tap(9),
            AgentAction.parse(
                "格式示例 {\"action\":\"tap\"} 现在执行：{\"action\":\"tap\",\"id\":9}",
            ),
        )
        assertEquals(
            AgentAction.Input(null, "a}b"),
            AgentAction.parse("说明 {不是JSON} 输出：{\"action\":\"input\",\"text\":\"a}b\"}"),
        )
    }
}
