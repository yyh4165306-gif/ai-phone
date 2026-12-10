package com.yyh.aiphone.meeting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingSummaryServiceTest {

    private val meta = MeetingMeta(
        id = "meeting-1",
        title = "产品周会",
        createdAt = 1_700_000_000_000L,
        startedAt = 1_700_000_100_000L,
        dialect = MeetingDialect.MANDARIN,
    )

    @Test
    fun `prompt contains title, dialect and speaker labelled timestamps`() {
        val prompt = MeetingSummaryService.buildUserPromptInternal(
            meta = meta,
            segments = listOf(
                TranscriptSegment("a", 5_000L, 8_000L, "先同步进度", speakerId = 1),
                TranscriptSegment("b", 65_000L, 70_000L, "下周发布", speakerId = 2),
            ),
            speakers = listOf(
                SpeakerInfo(1, "张三"),
                SpeakerInfo(2, "李四"),
            ),
        )

        assertTrue(prompt.contains("会议标题：产品周会"))
        assertTrue(prompt.contains("会议方言：普通话"))
        assertTrue(prompt.contains("张三 [00:05] 先同步进度"))
        assertTrue(prompt.contains("李四 [01:05] 下周发布"))
    }

    @Test
    fun `missing speaker name falls back to speaker id`() {
        val prompt = MeetingSummaryService.buildUserPromptInternal(
            meta = meta,
            segments = listOf(
                TranscriptSegment("a", 1_000L, 2_000L, "内容", speakerId = 7),
                TranscriptSegment("b", 2_000L, 3_000L, "未标注", speakerId = null),
            ),
            speakers = emptyList(),
        )

        assertTrue(prompt.contains("说话人7 [00:01] 内容"))
        assertTrue(prompt.contains("说话人1 [00:02] 未标注"))
    }

    @Test
    fun `long transcripts are truncated with a note`() {
        val longText = "会".repeat(MeetingSummaryService.MAX_TRANSCRIPT_CHARS + 2_000)
        val prompt = MeetingSummaryService.buildUserPromptInternal(
            meta = meta,
            segments = listOf(TranscriptSegment("a", 0L, 1_000L, longText, speakerId = 1)),
            speakers = listOf(SpeakerInfo(1, "说话人1")),
        )

        assertTrue(prompt.contains("已截断"))
        assertFalse(prompt.contains(longText))
        assertTrue(
            prompt.length < MeetingSummaryService.MAX_TRANSCRIPT_CHARS + 1_000,
        )
    }

    @Test
    fun `markdown fences are removed`() {
        assertEquals(
            "# 会议纪要\n\n## 主题\n发布计划",
            MeetingSummaryService.stripMarkdownFenceInternal(
                "```markdown\n# 会议纪要\n\n## 主题\n发布计划\n```",
            ),
        )
        assertEquals(
            "# 会议纪要",
            MeetingSummaryService.stripMarkdownFenceInternal("```md\n# 会议纪要\n```"),
        )
        assertEquals(
            "# 会议纪要",
            MeetingSummaryService.stripMarkdownFenceInternal("# 会议纪要"),
        )
    }

    @Test
    fun `non markdown code fences are preserved`() {
        val json = "```json\n{\"a\":1}\n```"
        assertEquals(json, MeetingSummaryService.stripMarkdownFenceInternal(json))
    }
}
