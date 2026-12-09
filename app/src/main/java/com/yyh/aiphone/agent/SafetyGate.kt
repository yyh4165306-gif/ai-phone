package com.yyh.aiphone.agent

/**
 * Local hard-coded safety gate. It runs before every action is executed and never calls the model.
 *
 * The rules deliberately avoid pausing just because a page *contains* a password field or a
 * high-risk label: only actions that target such a node (or type risky text) are blocked.
 */
sealed interface GateResult {
    data object Allow : GateResult
    data class Pause(val reason: String) : GateResult
}

object SafetyGate {

    private val HIGH_RISK = Regex(
        "确认支付|立即付款|转账|提交订单|同意并授权|删除|卸载|清除数据|格式化",
        RegexOption.IGNORE_CASE,
    )
    private val SEND_LABEL = Regex("发送|send", RegexOption.IGNORE_CASE)
    private val RECIPIENT = Regex(
        "(?:给|向|对|和)\\s*([^\\s，。,.!！?？:：]{1,24}?)(?:发送|发|说|回复)",
    )
    private val QUOTED_CONTENT = Regex("[\"“]([^\"”]{1,100})[\"”]")
    private val SAY_CONTENT = Regex("(?:说|回复)[：: ]*[\"“]?([^\\s，。,.!！?？]{1,100})")
    private val MESSAGE_CONTENT = Regex("消息[是为：: ]*[\"“]?([^\\s，。,.!！?？]{1,100})")
    private val CONTENT_CONTENT = Regex("内容[是为：: ]*[\"“]?([^\\s，。,.!！?？]{1,100})")
    private val VISION_PASSWORD = Regex("密码|支付密码|\\bpin\\b", RegexOption.IGNORE_CASE)
    private const val VISION_ASSOCIATION_RADIUS_PX = 110

    fun check(
        action: AgentAction,
        snapshot: ScreenSnapshot,
        goal: String,
    ): GateResult {
        if (action is AgentAction.AskHuman) {
            return GateResult.Pause(action.reason)
        }

        if (VisionGuard.isUnsafeVisionInteraction(snapshot, action)) {
            return GateResult.Pause("视觉快照缺少前台包名，请人工确认")
        }

        val visionTarget = if (snapshot.source == "vision" &&
            (action is AgentAction.Tap || action is AgentAction.TapXy)
        ) {
            resolveVisionTarget(action, snapshot)
        } else {
            null
        }
        if (snapshot.source == "vision" &&
            (action is AgentAction.Tap || action is AgentAction.TapXy) &&
            visionTarget == null
        ) {
            return GateResult.Pause("视觉兜底无法确认点击目标，请人工确认")
        }

        if (snapshot.source == "vision") {
            // A vision tree has no password/isEditable flags. Typing is never allowed there, and a
            // tap on a password/PIN label always asks the human. Existing high-risk rules still run
            // below, so vision can never downgrade them.
            if (action is AgentAction.Input) {
                return GateResult.Pause("视觉兜底无法确认输入框安全性，请人工输入")
            }
            if (visionTarget != null && VISION_PASSWORD.containsMatchIn(visionTarget.text)) {
                return GateResult.Pause("检测到密码/支付密码，请人工确认")
            }
        }

        if (touchesPasswordField(action, snapshot)) {
            return GateResult.Pause("检测到密码框，请人工输入")
        }

        val target = visionTarget ?: targetNode(action, snapshot)
        val riskyText = buildList {
            if (action is AgentAction.Input) add(action.text)
            if (target != null) {
                add(target.text)
                snapshot.nodes.forEach { other ->
                    if (other.index != target.index && isAdjacent(other, target)) {
                        add(other.text)
                    }
                }
            }
        }
        riskyText.firstOrNull { text ->
            text.isNotBlank() && HIGH_RISK.containsMatchIn(text)
        }?.let { matched ->
            val hit = HIGH_RISK.find(matched)?.value.orEmpty().ifBlank { matched }
            return GateResult.Pause("检测到高危操作「$hit」，请人工确认")
        }

        if (isSendTap(action, target) && !goalSpecifiesSend(goal)) {
            return GateResult.Pause("即将发送消息，请确认")
        }

        return GateResult.Allow
    }

    private fun touchesPasswordField(
        action: AgentAction,
        snapshot: ScreenSnapshot,
    ): Boolean = when (action) {
        is AgentAction.Input -> {
            val target = targetNode(action, snapshot)
            target?.password == true ||
                (target == null && snapshot.nodes.any { it.password })
        }

        is AgentAction.Tap -> targetNode(action, snapshot)?.password == true
        is AgentAction.TapXy -> nodeAt(snapshot, action.xNorm, action.yNorm)?.password == true
        else -> false
    }

    private fun isSendTap(action: AgentAction, target: UiNode?): Boolean {
        if (action !is AgentAction.Tap && action !is AgentAction.TapXy) return false
        return target != null && SEND_LABEL.containsMatchIn(target.text)
    }

    private fun targetNode(action: AgentAction, snapshot: ScreenSnapshot): UiNode? = when (action) {
        is AgentAction.Tap -> action.id?.let { id -> snapshot.nodes.firstOrNull { it.index == id } }
        is AgentAction.TapXy -> nodeAt(snapshot, action.xNorm, action.yNorm)
        is AgentAction.Input -> action.id?.let { id ->
            snapshot.nodes.firstOrNull { it.index == id }
        }
        else -> null
    }

    /**
     * Vision nodes only have synthesized rectangles. If a tap lands just outside the rectangle,
     * associate it with the nearest labelled node within a small radius so high-risk/password/send
     * labels still block. No nearby label means the caller must ask the human.
     */
    private fun resolveVisionTarget(
        action: AgentAction,
        snapshot: ScreenSnapshot,
    ): UiNode? = when (action) {
        is AgentAction.Tap -> action.id?.let { id ->
            snapshot.nodes.firstOrNull { it.index == id }
        }

        is AgentAction.TapXy -> nodeAt(snapshot, action.xNorm, action.yNorm)
            ?: nearestVisionNode(snapshot, action.xNorm, action.yNorm)

        else -> null
    }

    private fun nearestVisionNode(
        snapshot: ScreenSnapshot,
        xNorm: Int,
        yNorm: Int,
    ): UiNode? {
        val x = normToPixel(xNorm, snapshot.width)
        val y = normToPixel(yNorm, snapshot.height)
        val maxDistanceSq = VISION_ASSOCIATION_RADIUS_PX.toLong() *
            VISION_ASSOCIATION_RADIUS_PX
        return snapshot.nodes
            .filter { node -> node.text.isNotBlank() }
            .minByOrNull { node -> distanceSq(node, x, y) }
            ?.takeIf { node -> distanceSq(node, x, y) <= maxDistanceSq }
    }

    private fun distanceSq(node: UiNode, x: Int, y: Int): Long {
        val dx = (node.centerX - x).toLong()
        val dy = (node.centerY - y).toLong()
        return dx * dx + dy * dy
    }

    /** Returns the smallest visible node containing the normalized point, if any. */
    private fun nodeAt(snapshot: ScreenSnapshot, xNorm: Int, yNorm: Int): UiNode? {
        val x = normToPixel(xNorm, snapshot.width)
        val y = normToPixel(yNorm, snapshot.height)
        return snapshot.nodes
            .filter { node ->
                x >= node.left && x <= node.right && y >= node.top && y <= node.bottom
            }
            .minByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
    }

    private fun normToPixel(value: Int, size: Int): Int {
        if (size <= 1) return 0
        return ((value.coerceIn(0, 999).toLong() * (size - 1)) / 999L).toInt()
    }

    /** Two nodes are considered adjacent when their screen rectangles are within 8 px. */
    private fun isAdjacent(a: UiNode, b: UiNode): Boolean {
        val margin = 8
        return a.left <= b.right + margin &&
            a.right >= b.left - margin &&
            a.top <= b.bottom + margin &&
            a.bottom >= b.top - margin
    }

    /**
     * A send tap is allowed only when the goal names both a recipient and the message content.
     * `给温水瓶奏奏发送消息说你好` passes; `打开微信发送消息` is paused because the recipient is
     * unspecified.
     */
    private fun goalSpecifiesSend(goal: String): Boolean {
        val text = goal.trim()
        if (text.isEmpty()) return false
        val recipient = RECIPIENT.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        if (recipient.isEmpty()) return false
        return sendContent(text) != null
    }

    private fun sendContent(goal: String): String? {
        val candidates = listOf(QUOTED_CONTENT, SAY_CONTENT, MESSAGE_CONTENT, CONTENT_CONTENT)
        return candidates.firstNotNullOfOrNull { regex ->
            regex.find(goal)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
