package com.yyh.aiphone.meeting

import kotlin.math.abs

/**
 * Assigns diarization speaker ids to live transcript segments after recording stops.
 *
 * Live ASR produces time-stamped text without speaker labels. Each segment is matched to the
 * diarization turn with the largest time overlap (nearest turn when there is no overlap), merged
 * with the normal adjacency rule, and given stable speaker display names.
 */
object LiveTranscriptAligner {

    fun align(
        segments: List<TranscriptSegment>,
        turns: List<DiarizationTurn>,
    ): TranscriptionResult {
        if (segments.isEmpty()) return TranscriptionResult(emptyList(), emptyList())
        val validTurns = turns
            .filter { it.endMs > it.startMs }
            .sortedBy { it.startMs }
        val seenIds = HashSet<String>()
        val aligned = segments
            .filter { it.text.isNotBlank() }
            .sortedBy { it.startMs }
            .mapIndexed { index, segment ->
                val start = segment.startMs.coerceAtLeast(0L)
                val end = segment.endMs.coerceAtLeast(start + 1L)
                val speaker = speakerFor(start, end, validTurns)
                val id = segment.id.takeIf { it.isNotBlank() && seenIds.add(it) }
                    ?: "live_${index}_$start".also { seenIds.add(it) }
                segment.copy(
                    id = id,
                    startMs = start,
                    endMs = end,
                    speakerId = speaker,
                    source = SOURCE_LIVE_ASR,
                )
            }
        val transcriber = MeetingTranscriber()
        val merged = transcriber.mergeAdjacent(aligned)
        return TranscriptionResult(
            segments = merged,
            speakers = transcriber.buildSpeakers(merged),
        )
    }

    private fun speakerFor(
        startMs: Long,
        endMs: Long,
        turns: List<DiarizationTurn>,
    ): Int {
        if (turns.isEmpty()) return SINGLE_SPEAKER_ID
        var best: DiarizationTurn? = null
        var bestOverlap = 0L
        for (turn in turns) {
            val overlap = minOf(endMs, turn.endMs) - maxOf(startMs, turn.startMs)
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                best = turn
            }
        }
        if (best != null) return best.speakerId
        val midpoint = startMs + (endMs - startMs) / 2L
        return turns.minByOrNull { turn ->
            abs((turn.startMs + (turn.endMs - turn.startMs) / 2L) - midpoint)
        }?.speakerId ?: SINGLE_SPEAKER_ID
    }

    const val SOURCE_LIVE_ASR: String = "live_asr"
    private const val SINGLE_SPEAKER_ID = 1
}
