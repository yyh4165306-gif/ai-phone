package com.yyh.aiphone.meeting

import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingDiarizerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `config points at installed segmentation and embedding models`() {
        val dir = temporaryFolder.newFolder("diarization")
        val segmentation = File(dir, DiarizationModelCatalog.SEGMENTATION_FILE)
            .apply { writeBytes(byteArrayOf(1)) }
        val embedding = File(dir, DiarizationModelCatalog.EMBEDDING_FILE)
            .apply { writeBytes(byteArrayOf(2)) }

        val config = MeetingDiarizer(dir).buildConfig(segmentation, embedding)

        assertEquals(segmentation.absolutePath, config.segmentation.pyannote.model)
        assertEquals(4, config.segmentation.numThreads)
        assertEquals("cpu", config.segmentation.provider)
        assertEquals(embedding.absolutePath, config.embedding.model)
        assertEquals(4, config.embedding.numThreads)
        assertEquals("cpu", config.embedding.provider)
        assertEquals(-1, config.clustering.numClusters)
        assertEquals(0.8f, config.clustering.threshold, 0.0001f)
        assertTrue(config.clustering.computeConfidence)
        assertEquals(0.6f, config.minDurationOn, 0.0001f)
        assertEquals(0.5f, config.minDurationOff, 0.0001f)

        val fixedConfig = MeetingDiarizer(dir).buildConfig(segmentation, embedding, expectedSpeakers = 4)
        assertEquals(4, fixedConfig.clustering.numClusters)
    }

    @Test
    fun `native segments map to milliseconds with one based speakers`() {
        val turns = MeetingDiarizer(null).toTurns(
            arrayOf(
                OfflineSpeakerDiarizationSegment(1.0f, 2.5f, 0, 0.9f),
                OfflineSpeakerDiarizationSegment(0.25f, 0.75f, 1, 0.8f),
            ),
            durationMs = 3_000L,
        )

        assertEquals(2, turns.size)
        assertEquals(DiarizationTurn(250L, 750L, 2, 0.8f), turns[0])
        assertEquals(DiarizationTurn(1_000L, 2_500L, 1, 0.9f), turns[1])
    }

    @Test
    fun `turns are clamped to the recording duration and empty turns dropped`() {
        val turns = MeetingDiarizer(null).toTurns(
            arrayOf(
                OfflineSpeakerDiarizationSegment(2.5f, 5.0f, 0, 0.5f),
                OfflineSpeakerDiarizationSegment(1.0f, 1.0f, 1, 0.5f),
            ),
            durationMs = 3_000L,
        )

        assertEquals(1, turns.size)
        assertEquals(2_500L, turns.single().startMs)
        assertEquals(3_000L, turns.single().endMs)
        assertEquals(1, turns.single().speakerId)
    }

    @Test
    fun `missing model returns one speaker turn and model missing status`() {
        val dir = temporaryFolder.newFolder("empty-diarization")
        val result = MeetingDiarizer(dir).diarize(
            samples = FloatArray(16_000) { 0.1f },
            durationMs = 1_000L,
        )

        assertEquals(DiarizationStatus.MODEL_MISSING, result.status)
        assertEquals(listOf(DiarizationTurn(0L, 1_000L, 1)), result.turns)
    }

    @Test
    fun `empty recording is skipped without touching native code`() {
        val result = MeetingDiarizer(null).diarize(FloatArray(0), durationMs = 0L)

        assertEquals(DiarizationStatus.SKIPPED, result.status)
        assertEquals(1, result.turns.size)
        assertEquals(0L, result.turns.single().endMs)
    }
}
