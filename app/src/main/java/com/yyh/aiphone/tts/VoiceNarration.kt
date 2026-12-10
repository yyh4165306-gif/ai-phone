package com.yyh.aiphone.tts

import com.yyh.aiphone.agent.AgentAction
import com.yyh.aiphone.agent.ScreenSnapshot

/**
 * Converts executed agent actions into short spoken narration. Pure and side-effect free so the
 * exact wording and length limits are unit tested.
 *
 * Input text is deliberately never spoken; node labels are truncated to keep prompts short.
 */
object VoiceNarration {

    const val MAX_LENGTH = 40
    const val MAX_DONE_LENGTH = 60

    fun describe(action: AgentAction, snapshot: ScreenSnapshot): String? = when (action) {
        is AgentAction.Tap -> describeTap(action.id, snapshot)
        is AgentAction.TapXy -> "正在点击屏幕"
        is AgentAction.Input -> "正在输入内容"
        is AgentAction.Swipe -> "正在滑动屏幕"
        AgentAction.Back -> "正在返回"
        AgentAction.Home -> "正在回到桌面"
        is AgentAction.OpenApp -> "正在打开应用"
        is AgentAction.Choose,
        is AgentAction.Wait,
        is AgentAction.AskHuman,
        is AgentAction.Done,
        -> null
    }

    /** "任务完成：summary", limited to [MAX_DONE_LENGTH] characters. */
    fun describeDone(summary: String): String {
        val clean = normalize(summary)
        if (clean.isEmpty()) return "任务完成"
        return fit("任务完成：", clean, MAX_DONE_LENGTH)
    }

    private fun describeTap(id: Int?, snapshot: ScreenSnapshot): String {
        val raw = id
            ?.let { nodeId -> snapshot.nodes.firstOrNull { it.index == nodeId }?.text }
            ?: return "正在点击屏幕"
        val label = normalize(raw)
        if (label.isEmpty()) return "正在点击屏幕"
        return fit("正在点击 ", label, MAX_LENGTH)
    }

    private fun normalize(text: String): String =
        text.replace(Regex("\\s+"), " ").trim()

    private fun fit(prefix: String, label: String, maxLength: Int): String {
        val available = maxLength - prefix.length
        if (label.length <= available) return prefix + label
        if (available <= 1) return (prefix + label).take(maxLength)
        return prefix + label.take(available - 1) + "…"
    }
}
