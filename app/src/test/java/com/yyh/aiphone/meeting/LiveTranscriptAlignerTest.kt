package com.yyh.aiphone.meeting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTranscriptAlignerTest {

    @Test
    fun `assigns each live segment to the diarization turn with the largest overlap`() {
        val segments = listOf(
            TranscriptSegment("live_0", 0L, 4_000L, "第一段"),
            TranscriptSegment("live_1", 4_500L, 8_000L, "第二段"),
            TranscriptSegment("live_2", 7_000L, 12_000L, "跨段"),
        )
        val turns = listOf(
            DiarizationTurn(0L, 5_000L, speakerId = 2),
            DiarizationTurn(5_000L, 13_000L, speakerId = 1),
        )

        val result = LiveTranscriptAligner.align(segments, turns)

        // The two speaker-1 segments overlap/are contiguous, so they merge into one utterance.
        assertEquals(listOf(2, 1), result.segments.map { it.speakerId })
        assertEquals("第二段跨段", result.segments[1].text)
        assertEquals(listOf(1, 2), result.speakers.map { it.id })
        assertTrue(result.segments.all { it.source == LiveTranscriptAligner.SOURCE_LIVE_ASR })
    }

    @Test
    fun `falls back to the nearest turn when there is no time overlap`() {
        val segments = listOf(TranscriptSegment("a", 20_000L, 22_000L, "尾部"))
        val turns = listOf(
            DiarizationTurn(0L, 5_000L, speakerId = 1),
            DiarizationTurn(12_000L, 18_000L, speakerId = 3),
        )

        val result = LiveTranscriptAligner.align(segments, turns)

        assertEquals(3, result.segments.single().speakerId)
    }

    @Test
    fun `uses one speaker when diarization produced no turns and drops blank text`() {
        val segments = listOf(
            TranscriptSegment("a", 0L, 1_000L, "有效"),
            TranscriptSegment("b", 1_000L, 2_000L, "   "),
        )

        val result = LiveTranscriptAligner.align(segments, emptyList())

        assertEquals(1, result.segments.size)
        assertEquals(1, result.segments.single().speakerId)
        assertEquals(listOf("说话人1"), result.speakers.map { it.displayName })
    }

    @Test
    fun `duplicate live ids are made unique`() {
        val segments = listOf(
            TranscriptSegment("same", 0L, 1_000L, "一"),
            TranscriptSegment("same", 3_500L, 4_500L, "二"),
        )
        val turns = listOf(DiarizationTurn(0L, 2_000L, speakerId = 1))

        val result = LiveTranscriptAligner.align(segments, turns)

        assertEquals(2, result.segments.size)
        assertNotEquals(result.segments[0].id, result.segments[1].id)
    }
}
