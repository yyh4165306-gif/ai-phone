package com.yyh.aiphone.meeting

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingTranscriberTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val transcriber = MeetingTranscriber()

    @Test
    fun `missing diarization turns fall back to 30 second chunks`() {
        val turns = transcriber.effectiveTurns(emptyList(), 65_000L)

        assertEquals(3, turns.size)
        assertEquals(DiarizationTurn(0L, 30_000L, 1), turns[0])
        assertEquals(DiarizationTurn(30_000L, 60_000L, 1), turns[1])
        assertEquals(DiarizationTurn(60_000L, 65_000L, 1), turns[2])
    }

    @Test
    fun `long single speaker turn is split into 30 second chunks`() {
        val turns = transcriber.effectiveTurns(
            listOf(DiarizationTurn(0L, 65_000L, 3)),
            65_000L,
        )

        assertEquals(3, turns.size)
        assertEquals(DiarizationTurn(0L, 30_000L, 3), turns[0])
        assertEquals(DiarizationTurn(30_000L, 60_000L, 3), turns[1])
        assertEquals(DiarizationTurn(60_000L, 65_000L, 3), turns[2])
    }

    @Test
    fun `provided turns are clamped, filtered and sorted`() {
        val turns = transcriber.effectiveTurns(
            listOf(
                DiarizationTurn(20_000L, 40_000L, 2),
                DiarizationTurn(-100L, 5_000L, 1),
                DiarizationTurn(38_000L, 38_000L, 3),
            ),
            30_000L,
        )

        assertEquals(2, turns.size)
        assertEquals(DiarizationTurn(0L, 5_000L, 1), turns[0])
        assertEquals(DiarizationTurn(20_000L, 30_000L, 2), turns[1])
    }

    @Test
    fun `adjacent segments from the same speaker under 1200ms are merged`() {
        val merged = transcriber.mergeAdjacent(
            listOf(
                segment("a", 0L, 1_000L, "你好", 1),
                segment("b", 1_199L, 2_000L, "世界", 1),
            ),
        )

        assertEquals(1, merged.size)
        assertEquals(0L, merged.single().startMs)
        assertEquals(2_000L, merged.single().endMs)
        assertEquals("你好世界", merged.single().text)
    }

    @Test
    fun `gaps of 1200ms or a speaker change are not merged`() {
        val merged = transcriber.mergeAdjacent(
            listOf(
                segment("a", 0L, 1_000L, "第一句", 1),
                segment("b", 2_200L, 3_000L, "第二句", 1),
                segment("c", 3_000L, 4_000L, "换人", 2),
            ),
        )

        assertEquals(3, merged.size)
    }

    @Test
    fun `latin text keeps a separating space when merged`() {
        val merged = transcriber.mergeAdjacent(
            listOf(
                segment("a", 0L, 1_000L, "hello", 1),
                segment("b", 1_000L, 2_000L, "world", 1),
            ),
        )

        assertEquals("hello world", merged.single().text)
    }

    @Test
    fun `speaker list uses first id order with stable display names`() {
        val speakers = transcriber.buildSpeakers(
            listOf(
                segment("a", 0L, 1_000L, "三号", 3),
                segment("b", 1_000L, 2_000L, "一号", 1),
                segment("c", 2_000L, 3_000L, "三号再说", 3),
            ),
        )

        assertEquals(listOf(1, 3), speakers.map { it.id })
        assertEquals(listOf("说话人1", "说话人2"), speakers.map { it.displayName })
    }

    @Test
    fun `offline model files resolve model int8 and tokens`() {
        val dir = temporaryFolder.newFolder("sichuan")
        val model = File(dir, "model.int8.onnx").apply { writeBytes(byteArrayOf(1)) }
        val tokens = File(dir, "tokens.txt").apply { writeText("a 1") }

        val files = transcriber.resolveOfflineModelFiles(MeetingModelKind.SICHUAN, dir)
        assertEquals(model.absolutePath, files.model.absolutePath)
        assertEquals(tokens.absolutePath, files.tokens.absolutePath)

        assertThrows(IOException::class.java) {
            transcriber.resolveOfflineModelFiles(
                MeetingModelKind.CANTONESE,
                temporaryFolder.newFolder("empty-model"),
            )
        }
    }

    @Test
    fun `sichuan config points at paraformer model and tokens`() {
        val dir = temporaryFolder.newFolder("sichuan-config")
        val model = File(dir, "model.int8.onnx").apply { writeBytes(byteArrayOf(1)) }
        File(dir, "tokens.txt").writeText("a 1")

        val config = transcriber.buildOfflineRecognizerConfig(MeetingModelKind.SICHUAN, dir)

        assertEquals(16_000, config.featConfig.sampleRate)
        assertEquals(80, config.featConfig.featureDim)
        assertEquals("greedy_search", config.decodingMethod)
        assertEquals(model.absolutePath, config.modelConfig.paraformer!!.model)
        assertTrue(config.modelConfig.wenetCtc!!.model.isEmpty())
        assertEquals(File(dir, "tokens.txt").absolutePath, config.modelConfig.tokens)
        assertEquals(2, config.modelConfig.numThreads)
        assertEquals("cpu", config.modelConfig.provider)
    }

    @Test
    fun `cantonese config points at wenet ctc model and tokens`() {
        val dir = temporaryFolder.newFolder("cantonese-config")
        val model = File(dir, "model.int8.onnx").apply { writeBytes(byteArrayOf(1)) }
        File(dir, "tokens.txt").writeText("a 1")

        val config = transcriber.buildOfflineRecognizerConfig(MeetingModelKind.CANTONESE, dir)

        assertTrue(config.modelConfig.paraformer!!.model.isEmpty())
        assertNotNull(config.modelConfig.wenetCtc)
        assertEquals(model.absolutePath, config.modelConfig.wenetCtc!!.model)
        assertEquals(File(dir, "tokens.txt").absolutePath, config.modelConfig.tokens)
    }

    @Test
    fun `sense voice config points at sense voice model and enables itn`() {
        val dir = temporaryFolder.newFolder("sense-voice-config")
        val model = File(dir, "model.int8.onnx").apply { writeBytes(byteArrayOf(1)) }
        File(dir, "tokens.txt").writeText("a 1")

        val config = transcriber.buildOfflineRecognizerConfig(MeetingModelKind.SENSE_VOICE, dir)

        assertEquals(model.absolutePath, config.modelConfig.senseVoice!!.model)
        assertEquals("auto", config.modelConfig.senseVoice!!.language)
        assertTrue(config.modelConfig.senseVoice!!.useInverseTextNormalization)
        assertEquals(File(dir, "tokens.txt").absolutePath, config.modelConfig.tokens)
    }

    @Test
    fun `flagship funasr nano uses sense voice graph config`() {
        val dir = temporaryFolder.newFolder("funasr-nano-config")
        val model = File(dir, "model.int8.onnx").apply { writeBytes(byteArrayOf(1)) }
        File(dir, "tokens.txt").writeText("a 1")

        val config = transcriber.buildOfflineRecognizerConfig(MeetingModelKind.FUNASR_NANO, dir)

        assertEquals(model.absolutePath, config.modelConfig.senseVoice!!.model)
        assertEquals("auto", config.modelConfig.senseVoice!!.language)
        assertTrue(config.modelConfig.senseVoice!!.useInverseTextNormalization)
        assertEquals(File(dir, "tokens.txt").absolutePath, config.modelConfig.tokens)
    }

    @Test
    fun `mandarin has no offline config`() {
        val dir = temporaryFolder.newFolder("mandarin")
        assertThrows(IllegalArgumentException::class.java) {
            transcriber.resolveOfflineModelFiles(MeetingModelKind.MANDARIN, dir)
        }
        assertTrue(dir.isDirectory)
    }

    private fun segment(
        id: String,
        startMs: Long,
        endMs: Long,
        text: String,
        speakerId: Int,
    ): TranscriptSegment = TranscriptSegment(
        id = id,
        startMs = startMs,
        endMs = endMs,
        text = text,
        speakerId = speakerId,
    )
}
