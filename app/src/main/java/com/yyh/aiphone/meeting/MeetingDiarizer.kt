package com.yyh.aiphone.meeting

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlin.math.roundToLong

/** One speaker turn produced by offline diarization. Times are absolute in the recording. */
data class DiarizationTurn(
    val startMs: Long,
    val endMs: Long,
    val speakerId: Int,
    val confidence: Float = 0f,
)

/** Diarization output plus the status that should be persisted in meeting metadata. */
data class DiarizationResult(
    val turns: List<DiarizationTurn>,
    val status: DiarizationStatus,
    val error: String? = null,
)

/**
 * Offline speaker diarization backed by sherpa-onnx (pyannote segmentation + CAM++ embeddings).
 *
 * Native code is only touched from [diarize]. When the model is missing, the recording is empty or
 * the native call fails, the caller still receives one speaker turn spanning the whole recording so
 * transcription can continue. Native speaker ids are zero-based; they are exposed one-based here.
 */
class MeetingDiarizer(
    private val modelDir: File?,
) {

    /**
     * Runs diarization on 16 kHz mono samples. Blocking and CPU-heavy; call from a background
     * dispatcher.
     */
    fun diarize(
        samples: FloatArray,
        durationMs: Long,
        expectedSpeakers: Int? = null,
    ): DiarizationResult {
        val duration = if (durationMs > 0L) {
            durationMs
        } else {
            samples.size.toLong() * 1000L / WavFileWriter.SAMPLE_RATE
        }
        if (samples.isEmpty() || duration <= 0L) {
            return DiarizationResult(
                turns = listOf(singleSpeakerTurn(duration.coerceAtLeast(0L))),
                status = DiarizationStatus.SKIPPED,
            )
        }

        val dir = modelDir
        if (dir == null) {
            return fallback(duration, DiarizationStatus.MODEL_MISSING, null)
        }
        val segmentation = File(dir, DiarizationModelCatalog.SEGMENTATION_FILE)
        val embedding = File(dir, DiarizationModelCatalog.EMBEDDING_FILE)
        if (!segmentation.isFile || !embedding.isFile) {
            return fallback(duration, DiarizationStatus.MODEL_MISSING, null)
        }

        var diarization: OfflineSpeakerDiarization? = null
        return try {
            val config = buildConfig(segmentation, embedding, expectedSpeakers)
            diarization = OfflineSpeakerDiarization(null, config)
            val turns = toTurns(diarization.process(samples), duration)
            if (turns.isEmpty()) {
                fallback(duration, DiarizationStatus.SKIPPED, null)
            } else {
                DiarizationResult(turns = turns, status = DiarizationStatus.READY)
            }
        } catch (error: Throwable) {
            fallback(
                duration = duration,
                status = DiarizationStatus.FAILED,
                error = error.message ?: error.javaClass.simpleName,
            )
        } finally {
            runCatching { diarization?.release() }
        }
    }

    /** Builds the exact sherpa-onnx config used by [diarize]; exposed for JVM config tests. */
    internal fun buildConfig(
        segmentationFile: File,
        embeddingFile: File,
        expectedSpeakers: Int? = null,
    ): OfflineSpeakerDiarizationConfig = OfflineSpeakerDiarizationConfig(
        segmentation = OfflineSpeakerSegmentationModelConfig(
            pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                model = segmentationFile.absolutePath,
            ),
            numThreads = NUM_THREADS,
            provider = "cpu",
        ),
        embedding = SpeakerEmbeddingExtractorConfig(
            model = embeddingFile.absolutePath,
            numThreads = NUM_THREADS,
            provider = "cpu",
        ),
        clustering = FastClusteringConfig(
            numClusters = expectedSpeakers?.takeIf { it > 0 } ?: -1,
            threshold = CLUSTER_THRESHOLD,
            computeConfidence = true,
        ),
        minDurationOn = MIN_DURATION_ON,
        minDurationOff = MIN_DURATION_OFF,
    )

    /** Converts native segments to absolute milliseconds with one-based speaker ids. */
    internal fun toTurns(
        segments: Array<OfflineSpeakerDiarizationSegment>,
        durationMs: Long,
    ): List<DiarizationTurn> = segments
        .mapNotNull { segment ->
            val startMs = (segment.start * 1000f).roundToLong().coerceIn(0L, durationMs)
            val endMs = (segment.end * 1000f).roundToLong().coerceIn(startMs, durationMs)
            if (endMs <= startMs) {
                null
            } else {
                DiarizationTurn(
                    startMs = startMs,
                    endMs = endMs,
                    speakerId = segment.speaker + 1,
                    confidence = segment.confidence,
                )
            }
        }
        .sortedBy { it.startMs }

    private fun fallback(
        duration: Long,
        status: DiarizationStatus,
        error: String?,
    ): DiarizationResult = DiarizationResult(
        turns = listOf(singleSpeakerTurn(duration)),
        status = status,
        error = error,
    )

    companion object {
        const val NUM_THREADS = 4
        const val CLUSTER_THRESHOLD = 0.8f
        const val MIN_DURATION_ON = 0.6f
        const val MIN_DURATION_OFF = 0.5f

        fun singleSpeakerTurn(durationMs: Long): DiarizationTurn = DiarizationTurn(
            startMs = 0L,
            endMs = durationMs.coerceAtLeast(0L),
            speakerId = 1,
        )
    }
}
