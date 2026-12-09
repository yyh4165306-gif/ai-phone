package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGateTest {

    private val screenWidth = 1000
    private val screenHeight = 2000

    @Test
    fun `ask human always pauses with its reason`() {
        val result = SafetyGate.check(
            AgentAction.AskHuman("请核对金额并完成支付"),
            snapshot(),
            "打开微信",
        )
        assertEquals(GateResult.Pause("请核对金额并完成支付"), result)
    }

    @Test
    fun `input into an explicitly targeted password field pauses`() {
        val result = SafetyGate.check(
            AgentAction.Input(1, "secret"),
            snapshot(node(1, "支付密码", editable = true, password = true)),
            "打开微信",
        )
        assertEquals(GateResult.Pause("检测到密码框，请人工输入"), result)
    }

    @Test
    fun `input without an id pauses when the page has a password field`() {
        val result = SafetyGate.check(
            AgentAction.Input(null, "secret"),
            snapshot(node(1, "支付密码", editable = true, password = true)),
            "打开微信",
        )
        assertEquals(GateResult.Pause("检测到密码框，请人工输入"), result)
    }

    @Test
    fun `input into a normal field does not pause just because a password field exists`() {
        val result = SafetyGate.check(
            AgentAction.Input(2, "你好"),
            snapshot(
                node(1, "支付密码", editable = true, password = true),
                node(2, "搜索", editable = true, left = 0, top = 200, right = 400, bottom = 260),
            ),
            "打开微信",
        )
        assertEquals(GateResult.Allow, result)
    }

    @Test
    fun `browsing a page that contains a password field is allowed`() {
        val state = snapshot(
            node(1, "支付密码", editable = true, password = true),
            node(2, "返回", left = 0, top = 300, right = 100, bottom = 400),
        )
        assertEquals(GateResult.Allow, SafetyGate.check(AgentAction.Back, state, "打开微信"))
        assertEquals(
            GateResult.Allow,
            SafetyGate.check(AgentAction.Tap(2), state, "打开微信"),
        )
    }

    @Test
    fun `high risk target text pauses the tap`() {
        val result = SafetyGate.check(
            AgentAction.Tap(1),
            snapshot(node(1, "提交订单")),
            "打开微信",
        )
        assertTrue(result is GateResult.Pause)
        assertTrue((result as GateResult.Pause).reason.contains("提交订单"))
    }

    @Test
    fun `high risk input text pauses even on a normal field`() {
        val result = SafetyGate.check(
            AgentAction.Input(1, "转账 100 元"),
            snapshot(node(1, "备注", editable = true)),
            "打开微信",
        )
        assertTrue(result is GateResult.Pause)
        assertTrue((result as GateResult.Pause).reason.contains("转账"))
    }

    @Test
    fun `high risk adjacent label pauses the target`() {
        val target = node(1, "确定", left = 0, top = 0, right = 100, bottom = 100)
        val danger = node(2, "删除", left = 108, top = 0, right = 200, bottom = 100)
        val result = SafetyGate.check(AgentAction.Tap(1), snapshot(target, danger), "打开微信")
        assertEquals(
            GateResult.Pause("检测到高危操作「删除」，请人工确认"),
            result,
        )
    }

    @Test
    fun `far away high risk label does not pause an unrelated tap`() {
        val target = node(1, "确定", left = 0, top = 0, right = 100, bottom = 100)
        val danger = node(2, "删除", left = 700, top = 1200, right = 800, bottom = 1300)
        assertEquals(
            GateResult.Allow,
            SafetyGate.check(AgentAction.Tap(1), snapshot(target, danger), "打开微信"),
        )
    }

    @Test
    fun `send with named recipient and content is allowed`() {
        val state = snapshot(
            node(1, "发送", left = 800, top = 1800, right = 1000, bottom = 1900),
        )
        assertEquals(
            GateResult.Allow,
            SafetyGate.check(
                AgentAction.Tap(1),
                state,
                "打开微信给温水瓶奏奏发送消息说你好",
            ),
        )
        assertEquals(
            GateResult.Allow,
            SafetyGate.check(AgentAction.Tap(1), state, "给张三发送消息你好"),
        )
        assertEquals(
            GateResult.Allow,
            SafetyGate.check(AgentAction.Tap(1), state, "给张三说你好"),
        )
    }

    @Test
    fun `send without recipient or content pauses`() {
        val state = snapshot(
            node(1, "发送", left = 800, top = 1800, right = 1000, bottom = 1900),
        )
        assertEquals(
            GateResult.Pause("即将发送消息，请确认"),
            SafetyGate.check(AgentAction.Tap(1), state, "打开微信发送消息"),
        )
        assertEquals(
            GateResult.Pause("即将发送消息，请确认"),
            SafetyGate.check(AgentAction.Tap(1), state, "给温水瓶奏奏发送消息"),
        )
        assertEquals(
            GateResult.Pause("即将发送消息，请确认"),
            SafetyGate.check(AgentAction.Tap(1), state, ""),
        )
    }

    @Test
    fun `tap xy on a password or send node uses the same rules`() {
        val passwordNode = node(
            1,
            "支付密码",
            editable = true,
            password = true,
            left = 100,
            top = 100,
            right = 500,
            bottom = 200,
        )
        assertEquals(
            GateResult.Pause("检测到密码框，请人工输入"),
            SafetyGate.check(
                AgentAction.TapXy(passwordNode.normX, passwordNode.normY),
                snapshot(passwordNode),
                "打开微信",
            ),
        )

        val sendNode = node(
            2,
            "发送",
            left = 800,
            top = 1800,
            right = 1000,
            bottom = 1900,
        )
        assertEquals(
            GateResult.Allow,
            SafetyGate.check(
                AgentAction.TapXy(sendNode.normX, sendNode.normY),
                snapshot(sendNode),
                "给张三发送消息你好",
            ),
        )
    }

    @Test
    fun `vision input always pauses because password flags are unavailable`() {
        val result = SafetyGate.check(
            AgentAction.Input(1, "温水瓶奏奏"),
            snapshot(
                node(1, "搜索", editable = true),
                source = "vision",
            ),
            "打开微信",
        )
        assertEquals(GateResult.Pause("视觉兜底无法确认输入框安全性，请人工输入"), result)
    }

    @Test
    fun `vision tap on password or pin text pauses`() {
        val password = SafetyGate.check(
            AgentAction.Tap(1),
            snapshot(node(1, "支付密码"), source = "vision"),
            "打开微信",
        )
        assertTrue(password is GateResult.Pause)
        assertTrue((password as GateResult.Pause).reason.contains("密码"))

        val pin = SafetyGate.check(
            AgentAction.TapXy(100, 100),
            snapshot(
                node(1, "PIN 码", left = 0, top = 0, right = 400, bottom = 200),
                source = "vision",
            ),
            "打开微信",
        )
        assertTrue(pin is GateResult.Pause)
    }

    @Test
    fun `vision high risk labels and normal taps keep existing behavior`() {
        val risky = SafetyGate.check(
            AgentAction.Tap(1),
            snapshot(node(1, "提交订单"), source = "vision"),
            "打开微信",
        )
        assertTrue(risky is GateResult.Pause)
        assertTrue((risky as GateResult.Pause).reason.contains("提交订单"))

        val normal = SafetyGate.check(
            AgentAction.Tap(1),
            snapshot(node(1, "张三"), source = "vision"),
            "打开微信",
        )
        assertEquals(GateResult.Allow, normal)
    }

    @Test
    fun `vision tap xy just outside a high risk node still associates the label`() {
        val riskNode = node(
            1,
            "提交订单",
            left = 0,
            top = 0,
            right = 200,
            bottom = 100,
        )
        val result = SafetyGate.check(
            AgentAction.TapXy(norm(205, screenWidth), norm(50, screenHeight)),
            snapshot(riskNode, source = "vision"),
            "打开微信",
        )
        assertTrue(result is GateResult.Pause)
        assertTrue((result as GateResult.Pause).reason.contains("提交订单"))
    }

    @Test
    fun `vision tap xy with no nearby label pauses instead of allowing`() {
        val result = SafetyGate.check(
            AgentAction.TapXy(500, 500),
            snapshot(source = "vision"),
            "打开微信",
        )
        assertEquals(
            GateResult.Pause("视觉兜底无法确认点击目标，请人工确认"),
            result,
        )
    }

    @Test
    fun `normal vision tap xy outside the synthetic rect still allows a low risk target`() {
        val normalNode = node(
            1,
            "张三",
            left = 0,
            top = 0,
            right = 200,
            bottom = 100,
        )
        val result = SafetyGate.check(
            AgentAction.TapXy(norm(205, screenWidth), norm(50, screenHeight)),
            snapshot(normalNode, source = "vision"),
            "打开微信",
        )
        assertEquals(GateResult.Allow, result)
    }

    @Test
    fun `vision interaction without a confirmed package pauses`() {
        val result = SafetyGate.check(
            AgentAction.TapXy(500, 500),
            snapshot(
                node(1, "张三"),
                source = "vision",
                packageName = null,
            ),
            "打开微信",
        )
        assertEquals(
            GateResult.Pause("视觉快照缺少前台包名，请人工确认"),
            result,
        )
    }

    private fun snapshot(
        vararg nodes: UiNode,
        source: String = "accessibility",
        packageName: String? = "com.tencent.mm",
    ): ScreenSnapshot = ScreenSnapshot(
        packageName = packageName,
        windowClassName = "android.widget.FrameLayout",
        width = screenWidth,
        height = screenHeight,
        nodes = nodes.toList(),
        truncated = false,
        timestampMillis = 0L,
        source = source,
    )

    private fun node(
        index: Int,
        text: String,
        clickable: Boolean = true,
        editable: Boolean = false,
        password: Boolean = false,
        left: Int = 0,
        top: Int = 0,
        right: Int = 200,
        bottom: Int = 100,
    ): UiNode {
        val centerX = (left + right) / 2
        val centerY = (top + bottom) / 2
        return UiNode(
            index = index,
            text = text,
            className = if (editable) "android.widget.EditText" else "android.widget.TextView",
            clickable = clickable,
            longClickable = false,
            editable = editable,
            scrollable = false,
            checkable = false,
            checked = false,
            enabled = true,
            password = password,
            selected = false,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            centerX = centerX,
            centerY = centerY,
            normX = norm(centerX, screenWidth),
            normY = norm(centerY, screenHeight),
        )
    }

    private fun norm(value: Int, size: Int): Int =
        ((value.toLong() * 999L) / (size - 1)).toInt().coerceIn(0, 999)
}
