package com.yyh.aiphone.agent

/**
 * Prompt construction for the agent loop.
 *
 * [SYSTEM_PROMPT] must stay byte-for-byte identical across runs: it is the DeepSeek prefix-cache
 * anchor and must not contain timestamps, step counters or any other dynamic values.
 */
object AgentPrompt {

    const val SYSTEM_PROMPT: String =
        "你是 Android GUI Agent。根据用户目标和当前界面，只输出一个 JSON 动作，不要输出解释或 Markdown。\n" +
            "动作格式：\n" +
            "{\"action\":\"tap\",\"id\":3}\n" +
            "{\"action\":\"tap_xy\",\"x\":500,\"y\":800}\n" +
            "{\"action\":\"input\",\"id\":2,\"text\":\"你好\"}\n" +
            "{\"action\":\"choose\",\"ids\":[3,5],\"reason\":\"找到多个同名联系人\"}\n" +
            "{\"action\":\"swipe\",\"from\":[500,800],\"to\":[500,200]}\n" +
            "{\"action\":\"back\"}\n" +
            "{\"action\":\"home\"}\n" +
            "{\"action\":\"open_app\",\"package\":\"com.tencent.mm\"}\n" +
            "{\"action\":\"wait\",\"ms\":800}\n" +
            "{\"action\":\"ask_human\",\"reason\":\"...\"}\n" +
            "{\"action\":\"done\",\"summary\":\"...\"}\n" +
            "规则：\n" +
            "1. 优先使用当前界面树里的 id；坐标 0~999 只在没有 id 时使用。\n" +
            "2. 输入中文用 input；先点输入框或直接对 Edit 节点 input。\n" +
            "3. 目标已达成时输出 done。\n" +
            "4. 遇到密码框、支付、删除、卸载、未在目标中明确收件人/内容的发送，输出 ask_human。\n" +
            "5. 搜索后出现多个同名或高度相似的候选、无法唯一确定时，输出 choose；ids 取当前界面树中的可点击节点，不要替用户点第一个。\n" +
            "6. 输入到搜索框时输出原中文，程序会自动转拼音；聊天/消息输入框不要输出拼音。\n" +
            "7. 不要重复已经失败的动作。"

    const val MAX_HISTORY = 10

    /**
     * Builds the only dynamic user message sent to the model. Only the latest [MAX_HISTORY] step
     * summaries are kept, so context does not grow with the task.
     */
    fun buildUserMessage(
        goal: String,
        history: List<String>,
        tree: String,
        stuckHint: Boolean = false,
        visionHint: Boolean = false,
    ): String = buildString {
        append("用户目标：")
        append(goal.trim())
        append('\n')
        append("已完成步骤：\n")
        val recent = history.takeLast(MAX_HISTORY)
        if (recent.isEmpty()) {
            append("（无）\n")
        } else {
            recent.forEach { line ->
                append(line.trim())
                append('\n')
            }
        }
        if (stuckHint) {
            append(
                "注意：上一步动作后界面没有变化。不要重复相同动作；" +
                    "请尝试点击可点击节点、长按、滚动或等待后再判断。\n",
            )
        }
        if (visionHint) {
            append(
                "视觉兜底：当前界面来自截图识别，节点 id 仅供参考。" +
                    "需要点击时优先输出 tap_xy 坐标，不要使用历史 id。\n",
            )
        }
        append("当前界面：\n")
        append(tree.trimEnd())
    }
}
