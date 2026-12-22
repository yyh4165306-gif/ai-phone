package com.yyh.aiphone.meeting

import com.yyh.aiphone.agent.ApiConfig
import com.yyh.aiphone.agent.ChatMessage
import com.yyh.aiphone.agent.OpenAiClient
import com.yyh.aiphone.data.SettingsRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.first

/** Outcome of the LLM summary step. */
sealed interface SummaryResult {
    data class Ready(val markdown: String) : SummaryResult
    data class Failed(val message: String) : SummaryResult
    data object NotConfigured : SummaryResult
    data object EmptyTranscript : SummaryResult
}

/**
 * Generates the Markdown meeting minutes through the user's OpenAI-compatible endpoint.
 *
 * The system prompt is static so it can hit prefix caching. Only `content` is accepted: meetings
 * pass `allowReasoningFallback = false` so a model that spends its budget on `reasoning_content`
 * fails cleanly instead of persisting hidden reasoning as the summary.
 */
class MeetingSummaryService(
    private val settingsRepository: SettingsRepository,
    private val repository: MeetingRepository,
    private val openAiClient: OpenAiClient = OpenAiClient(),
) {

    suspend fun summarize(
        meta: MeetingMeta,
        segments: List<TranscriptSegment>,
        speakers: List<SpeakerInfo>,
    ): SummaryResult {
        if (segments.none { it.text.isNotBlank() }) return SummaryResult.EmptyTranscript

        val settings = settingsRepository.settings.first()
        if (settings.meetingAiBaseUrl.isBlank() ||
            settings.meetingAiApiKey.isBlank() ||
            settings.meetingAiModel.isBlank()
        ) {
            return SummaryResult.NotConfigured
        }
        val config = ApiConfig(
            baseUrl = settings.meetingAiBaseUrl,
            apiKey = settings.meetingAiApiKey,
            model = settings.meetingAiModel,
        )

        val messages = listOf(
            ChatMessage(role = "system", content = SYSTEM_PROMPT),
            ChatMessage(
                role = "user",
                content = buildUserPrompt(meta, segments, speakers),
            ),
        )
        val completion = openAiClient
            .withReadTimeout(SUMMARY_READ_TIMEOUT_SECONDS)
            .complete(
                config = config,
                messages = messages,
                maxTokens = MAX_SUMMARY_TOKENS,
                thinking = false,
                allowReasoningFallback = false,
            )
        val raw = completion.getOrElse { error ->
            return SummaryResult.Failed(error.message ?: "生成会议纪要失败")
        }
        val markdown = stripMarkdownFence(raw)
        if (markdown.isBlank()) {
            return SummaryResult.Failed("模型未返回纪要正文（可能只返回了思考内容）")
        }
        if (!repository.saveSummary(meta.id, markdown)) {
            return SummaryResult.Failed("无法保存会议纪要")
        }
        return SummaryResult.Ready(markdown)
    }

    /** Builds the user prompt with a speaker-labelled, timestamped transcript. */
    internal fun buildUserPrompt(
        meta: MeetingMeta,
        segments: List<TranscriptSegment>,
        speakers: List<SpeakerInfo>,
    ): String = buildUserPromptInternal(meta, segments, speakers)

    /**
     * Removes a leading/trailing Markdown code fence while preserving any other formatting.
     * Non-fence content is returned unchanged apart from trimming.
     */
    internal fun stripMarkdownFence(raw: String): String = stripMarkdownFenceInternal(raw)

    companion object {
        const val MAX_SUMMARY_TOKENS: Int = 2_048
        const val MAX_TRANSCRIPT_CHARS: Int = 16_000
        const val DEFAULT_SPEAKER_NAME: String = "说话人1"

        /** Long non-streaming completion; the agent's 45 s timeout is too short for minutes. */
        const val SUMMARY_READ_TIMEOUT_SECONDS: Long = 120L

        /** Static prefix: no timestamps or dynamic values, so it can be prefix-cached. */
        val SYSTEM_PROMPT: String = """
            你是一名专业的会议记录助手。请只输出 Markdown 格式的会议纪要，不要输出解释、前言或代码围栏。
            纪要必须包含以下章节：
            # 会议纪要
            ## 主题
            ## 时间
            ## 参会人
            ## 核心结论
            ## 讨论要点
            ## 待办事项
            ## 风险与待确认

            要求：
            - 只依据用户提供的转写内容，不得编造事实、数字或承诺。
            - 无法从转写中确定的信息，明确写“待确认”，不要猜测。
            - 使用转写中的说话人名称标注观点归属，例如“说话人1”。
            - 待办事项尽量包含负责人和截止时间；转写未提及时写“待确认”。
        """.trimIndent()

        internal fun buildUserPromptInternal(
            meta: MeetingMeta,
            segments: List<TranscriptSegment>,
            speakers: List<SpeakerInfo>,
        ): String {
            val names = speakers.associate { it.id to it.displayName }
            val transcript = buildString {
                for (segment in segments) {
                    if (segment.text.isBlank()) continue
                    val speakerName = segment.speakerId
                        ?.let { id -> names[id] ?: "说话人$id" }
                        ?: DEFAULT_SPEAKER_NAME
                    append(speakerName)
                    append(" [")
                    append(formatTimestamp(segment.startMs))
                    append("] ")
                    append(segment.text.trim())
                    append('\n')
                }
            }.trimEnd()

            val limited = if (transcript.length > MAX_TRANSCRIPT_CHARS) {
                transcript.take(MAX_TRANSCRIPT_CHARS).trimEnd() +
                    "\n\n（转写内容过长，已截断，以上为前 $MAX_TRANSCRIPT_CHARS 字符）"
            } else {
                transcript
            }

            return buildString {
                append("会议标题：").append(meta.title).append('\n')
                append("会议时间：")
                    .append(formatDateTime(meta.startedAt ?: meta.createdAt))
                    .append('\n')
                append("会议方言：").append(meta.dialect.displayName).append('\n')
                append('\n')
                append("请根据以下按说话人标注的转写生成会议纪要：\n\n")
                append(limited)
            }
        }

        internal fun stripMarkdownFenceInternal(raw: String): String {
            var text = raw.trim()
            if (!text.startsWith("```")) return text
            val firstNewline = text.indexOf('\n')
            if (firstNewline < 0) return text
            val language = text.substring(3, firstNewline).trim().lowercase(Locale.ROOT)
            if (language.isNotEmpty() && language != "markdown" && language != "md") return text
            text = text.substring(firstNewline + 1).trimEnd()
            if (text.endsWith("```")) {
                text = text.removeSuffix("```").trimEnd()
            }
            return text.trim()
        }

        private fun formatTimestamp(ms: Long): String {
            val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }

        private fun formatDateTime(timestamp: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(timestamp))
    }
}
