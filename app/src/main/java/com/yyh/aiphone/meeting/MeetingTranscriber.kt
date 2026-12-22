package com.yyh.aiphone.meeting

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig
import com.yyh.aiphone.asr.AsrTextNormalizer
import com.yyh.aiphone.asr.SherpaOnlineAsrEngine
import java.io.File
import java.io.IOException

/** Model files used by the offline Paraformer/Wenet CTC recognizers. */
data class OfflineAsrModelFiles(
    val model: File,
    val tokens: File,
)

/** Transcript plus the speaker list derived from the assigned speaker ids. */
data class TranscriptionResult(
    val segments: List<TranscriptSegment>,
    val speakers: List<SpeakerInfo>,
)

/**
 * Transcribes diarized meeting turns with the dialect-specific sherpa-onnx model.
 *
 * Mandarin uses the streaming transducer through [SherpaOnlineAsrEngine] (one engine, reset per
 * turn). Sichuan/Cantonese use [OfflineRecognizer] with Paraformer/Wenet CTC respectively. When
 * diarization produced no turns, the recording is split into 30-second chunks with speaker 1.
 *
 * All native work happens inside [transcribe]; the config helpers are pure and unit tested without
 * loading the shared library.
 */
class MeetingTranscriber {

    fun transcribe(
        samples: FloatArray,
        modelKind: MeetingModelKind,
        modelDir: File,
        turns: List<DiarizationTurn>,
    ): TranscriptionResult {
        if (samples.isEmpty()) return TranscriptionResult(emptyList(), emptyList())
        val durationMs = samples.size.toLong() * 1000L / SAMPLE_RATE
        val effectiveTurns = effectiveTurns(turns, durationMs)
        if (effectiveTurns.isEmpty()) return TranscriptionResult(emptyList(), emptyList())

        val segments = when (modelKind) {
            MeetingModelKind.MANDARIN -> transcribeMandarin(samples, modelDir, effectiveTurns)
            MeetingModelKind.SICHUAN,
            MeetingModelKind.CANTONESE,
            MeetingModelKind.FUNASR_NANO,
            MeetingModelKind.SENSE_VOICE,
            -> transcribeOffline(samples, modelKind, modelDir, effectiveTurns)
        }
        val merged = mergeAdjacent(segments)
        return TranscriptionResult(segments = merged, speakers = buildSpeakers(merged))
    }

    /** Falls back to 30-second chunks when diarization returned no usable turns. */
    internal fun effectiveTurns(
        turns: List<DiarizationTurn>,
        durationMs: Long,
    ): List<DiarizationTurn> {
        if (durationMs <= 0L) return emptyList()
        val valid = turns.mapNotNull { turn ->
            val start = turn.startMs.coerceIn(0L, durationMs)
            val end = turn.endMs.coerceIn(start, durationMs)
            if (end > start) turn.copy(startMs = start, endMs = end) else null
        }.sortedBy { it.startMs }
        if (valid.isNotEmpty()) return valid.flatMap { splitLongTurn(it) }

        val chunks = mutableListOf<DiarizationTurn>()
        var start = 0L
        while (start < durationMs) {
            val end = (start + FALLBACK_CHUNK_MS).coerceAtMost(durationMs)
            chunks += DiarizationTurn(startMs = start, endMs = end, speakerId = 1)
            start = end
        }
        return chunks
    }

    /**
     * Even a diarization fallback may span the whole recording. Splitting every long turn keeps
     * offline recognizers from consuming an hour of audio in one decode and bounds peak memory.
     */
    private fun splitLongTurn(turn: DiarizationTurn): List<DiarizationTurn> {
        val chunks = mutableListOf<DiarizationTurn>()
        var start = turn.startMs
        while (start < turn.endMs) {
            val end = (start + FALLBACK_CHUNK_MS).coerceAtMost(turn.endMs)
            chunks += turn.copy(startMs = start, endMs = end)
            start = end
        }
        return chunks
    }

    /** Merges neighbouring segments from the same speaker separated by less than 1.2 s. */
    internal fun mergeAdjacent(
        segments: List<TranscriptSegment>,
        maxGapMs: Long = MERGE_GAP_MS,
    ): List<TranscriptSegment> {
        val merged = mutableListOf<TranscriptSegment>()
        for (segment in segments) {
            if (segment.text.isBlank()) continue
            val previous = merged.lastOrNull()
            if (previous != null &&
                previous.speakerId == segment.speakerId &&
                segment.startMs - previous.endMs < maxGapMs
            ) {
                merged[merged.lastIndex] = previous.copy(
                    endMs = maxOf(previous.endMs, segment.endMs),
                    text = joinText(previous.text, segment.text),
                )
            } else {
                merged += segment
            }
        }
        return merged
    }

    /** Creates stable, user-visible speaker names in first-appearance order. */
    internal fun buildSpeakers(segments: List<TranscriptSegment>): List<SpeakerInfo> {
        val ids = segments.mapNotNull { it.speakerId }.distinct().sorted()
        return ids.mapIndexed { index, id ->
            SpeakerInfo(id = id, displayName = "说话人${index + 1}")
        }
    }

    internal fun resolveOfflineModelFiles(
        modelKind: MeetingModelKind,
        modelDir: File,
    ): OfflineAsrModelFiles {
        require(modelKind != MeetingModelKind.MANDARIN) {
            "普通话流式模型不需要离线 Paraformer/Wenet/SenseVoice 配置"
        }
        val model = File(modelDir, OFFLINE_MODEL_FILE)
        val tokens = File(modelDir, TOKENS_FILE)
        if (!model.isFile) throw IOException("模型目录缺少 $OFFLINE_MODEL_FILE")
        if (!tokens.isFile) throw IOException("模型目录缺少 $TOKENS_FILE")
        return OfflineAsrModelFiles(model = model, tokens = tokens)
    }

    /** Builds the exact offline recognizer config; exposed for JVM config tests. */
    internal fun buildOfflineRecognizerConfig(
        modelKind: MeetingModelKind,
        modelDir: File,
        numThreads: Int = NUM_THREADS,
    ): OfflineRecognizerConfig {
        val files = resolveOfflineModelFiles(modelKind, modelDir)
        val modelConfig = when (modelKind) {
            MeetingModelKind.SICHUAN -> OfflineModelConfig(
                paraformer = OfflineParaformerModelConfig(model = files.model.absolutePath),
                tokens = files.tokens.absolutePath,
                numThreads = numThreads,
                provider = "cpu",
            )

            MeetingModelKind.CANTONESE -> OfflineModelConfig(
                wenetCtc = OfflineWenetCtcModelConfig(model = files.model.absolutePath),
                tokens = files.tokens.absolutePath,
                numThreads = numThreads,
                provider = "cpu",
            )

            MeetingModelKind.FUNASR_NANO,
            MeetingModelKind.SENSE_VOICE,
            -> OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = files.model.absolutePath,
                    language = "auto",
                    useInverseTextNormalization = true,
                ),
                tokens = files.tokens.absolutePath,
                numThreads = numThreads,
                provider = "cpu",
            )

            MeetingModelKind.MANDARIN -> throw IllegalArgumentException("普通话使用流式识别配置")
        }
        return OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
    }

    private fun transcribeMandarin(
        samples: FloatArray,
        modelDir: File,
        turns: List<DiarizationTurn>,
    ): List<TranscriptSegment> {
        val engine = SherpaOnlineAsrEngine.load(modelDir, numThreads = NUM_THREADS)
        return try {
            turns.mapIndexedNotNull { index, turn ->
                val (start, end) = sampleRange(samples.size, turn)
                if (end <= start) return@mapIndexedNotNull null
                engine.reset()
                var offset = start
                while (offset < end) {
                    val count = minOf(ONLINE_CHUNK_SAMPLES, end - offset)
                    engine.accept(samples.copyOfRange(offset, offset + count))
                    offset += count
                }
                val text = AsrTextNormalizer.normalize(engine.finish(), MEETING_MAX_TEXT_LENGTH)
                if (text.isBlank()) {
                    null
                } else {
                    TranscriptSegment(
                        id = "seg_${index}_${turn.startMs}",
                        startMs = turn.startMs,
                        endMs = turn.endMs,
                        text = text,
                        speakerId = turn.speakerId,
                        source = SOURCE_POST_ASR,
                    )
                }
            }
        } finally {
            engine.release()
        }
    }

    private fun transcribeOffline(
        samples: FloatArray,
        modelKind: MeetingModelKind,
        modelDir: File,
        turns: List<DiarizationTurn>,
    ): List<TranscriptSegment> {
        val recognizer = OfflineRecognizer(
            null,
            buildOfflineRecognizerConfig(modelKind, modelDir),
        )
        return try {
            turns.mapIndexedNotNull { index, turn ->
                val (start, end) = sampleRange(samples.size, turn)
                if (end <= start) return@mapIndexedNotNull null
                val stream = recognizer.createStream()
                val text = try {
                    stream.acceptWaveform(samples.copyOfRange(start, end), SAMPLE_RATE)
                    recognizer.decode(stream)
                    AsrTextNormalizer.normalize(
                        recognizer.getResult(stream).text,
                        MEETING_MAX_TEXT_LENGTH,
                    )
                } finally {
                    stream.release()
                }
                if (text.isBlank()) {
                    null
                } else {
                    TranscriptSegment(
                        id = "seg_${index}_${turn.startMs}",
                        startMs = turn.startMs,
                        endMs = turn.endMs,
                        text = text,
                        speakerId = turn.speakerId,
                        source = SOURCE_POST_ASR,
                    )
                }
            }
        } finally {
            recognizer.release()
        }
    }

    private fun sampleRange(totalSamples: Int, turn: DiarizationTurn): Pair<Int, Int> {
        val start = (turn.startMs * SAMPLE_RATE / 1000L)
            .coerceIn(0L, totalSamples.toLong())
            .toInt()
        val end = (turn.endMs * SAMPLE_RATE / 1000L)
            .coerceIn(start.toLong(), totalSamples.toLong())
            .toInt()
        return start to end
    }

    private fun joinText(first: String, second: String): String {
        if (first.isEmpty()) return second
        if (second.isEmpty()) return first
        val needsSpace = first.last().isAsciiLetterOrDigit() && second.first().isAsciiLetterOrDigit()
        return if (needsSpace) "$first $second" else first + second
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    companion object {
        const val SAMPLE_RATE: Int = WavFileWriter.SAMPLE_RATE
        const val NUM_THREADS: Int = 2
        const val FEATURE_DIM: Int = 80
        const val MEETING_MAX_TEXT_LENGTH: Int = 4_000
        const val MERGE_GAP_MS: Long = 1_200L
        const val FALLBACK_CHUNK_MS: Long = 30_000L
        const val SOURCE_POST_ASR: String = "POST_ASR"
        const val TOKENS_FILE: String = "tokens.txt"
        const val OFFLINE_MODEL_FILE: String = "model.int8.onnx"
        private const val ONLINE_CHUNK_SAMPLES = 4_096
    }
}
