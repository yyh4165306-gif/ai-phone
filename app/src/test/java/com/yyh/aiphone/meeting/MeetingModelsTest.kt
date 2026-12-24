package com.yyh.aiphone.meeting

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingModelsTest {

    @Test
    fun `dialects map to the expected models per device tier`() {
        assertEquals(
            MeetingModelKind.MANDARIN,
            MeetingDialect.MANDARIN.modelKindFor(MeetingDeviceTier.MIDRANGE),
        )
        assertEquals(
            MeetingModelKind.SICHUAN,
            MeetingDialect.SICHUAN.modelKindFor(MeetingDeviceTier.MIDRANGE),
        )
        assertEquals(
            MeetingModelKind.CANTONESE,
            MeetingDialect.CANTONESE.modelKindFor(MeetingDeviceTier.MIDRANGE),
        )
        assertEquals(
            MeetingModelKind.FUNASR_NANO,
            MeetingDialect.MANDARIN.modelKindFor(MeetingDeviceTier.FLAGSHIP),
        )
        assertEquals(
            MeetingModelKind.FUNASR_NANO,
            MeetingDialect.HENAN.modelKindFor(MeetingDeviceTier.FLAGSHIP),
        )
        assertEquals(null, MeetingDialect.HENAN.modelKindFor(MeetingDeviceTier.MIDRANGE))
        assertTrue(MeetingDialect.HENAN.requiresFlagship)
        assertEquals("普通话", MeetingDialect.MANDARIN.displayName)
        assertEquals("四川话", MeetingDialect.SICHUAN.displayName)
        assertEquals("粤语", MeetingDialect.CANTONESE.displayName)
    }

    @Test
    fun `flagship model covers seven dialect families and regional accents`() {
        val flagship = MeetingDialect.values().filter {
            it.selectable && it.modelKindFor(MeetingDeviceTier.FLAGSHIP) == MeetingModelKind.FUNASR_NANO
        }
        assertTrue(flagship.containsAll(listOf(
            MeetingDialect.WU,
            MeetingDialect.MIN,
            MeetingDialect.HAKKA,
            MeetingDialect.GAN,
            MeetingDialect.XIANG,
            MeetingDialect.JIN,
            MeetingDialect.HENAN,
            MeetingDialect.SICHUAN,
        )))
        val midrange = MeetingModelRegistry.supportedDialects(MeetingDeviceTier.MIDRANGE)
        assertEquals(
            listOf(MeetingDialect.MANDARIN, MeetingDialect.CANTONESE, MeetingDialect.SICHUAN),
            midrange,
        )
    }

    @Test
    fun `meta serializes enums as strings and keeps schema version`() {
        val meta = MeetingMeta(
            id = "m1",
            title = "周会",
            createdAt = 123L,
            dialect = MeetingDialect.CANTONESE,
            phase = MeetingPhase.RECORDING,
            summaryStatus = SummaryStatus.GENERATING,
            diarizationStatus = DiarizationStatus.RUNNING,
            finalizeStage = FinalizeStage.TRANSCRIBED,
        )
        val encoded = MeetingJson.instance.encodeToString(meta)
        val objectValue = Json.parseToJsonElement(encoded).jsonObject
        assertEquals("CANTONESE", objectValue["dialect"]?.jsonPrimitive?.content)
        assertEquals("RECORDING", objectValue["phase"]?.jsonPrimitive?.content)
        assertEquals("GENERATING", objectValue["summaryStatus"]?.jsonPrimitive?.content)
        assertEquals("RUNNING", objectValue["diarizationStatus"]?.jsonPrimitive?.content)
        assertEquals("TRANSCRIBED", objectValue["finalizeStage"]?.jsonPrimitive?.content)
        assertEquals(
            MEETING_SCHEMA_VERSION.toString(),
            objectValue["schemaVersion"]?.jsonPrimitive?.content,
        )

        val decoded = MeetingJson.instance.decodeFromString<MeetingMeta>(encoded)
        assertEquals(meta, decoded)
    }

    @Test
    fun `transcript roundtrips with speakers and optional speaker ids`() {
        val transcript = MeetingTranscript(
            meetingId = "m1",
            segments = listOf(
                TranscriptSegment("s1", 0L, 900L, "大家好", speakerId = 1, source = "asr"),
                TranscriptSegment("s2", 900L, 1800L, "开始吧", speakerId = null),
            ),
            speakers = listOf(SpeakerInfo(1, "张三")),
        )
        val encoded = MeetingJson.instance.encodeToString(transcript)
        val decoded = MeetingJson.instance.decodeFromString<MeetingTranscript>(encoded)
        assertEquals(transcript, decoded)
        assertEquals(MEETING_SCHEMA_VERSION, decoded.schemaVersion)
    }

    @Test
    fun `session state defaults are idle`() {
        val state = MeetingSessionState(meetingId = "m1")
        assertEquals(MeetingPhase.IDLE, state.phase)
        assertEquals(MeetingDialect.MANDARIN, state.dialect)
        assertEquals(FinalizeStage.STOPPED, state.finalizeStage)
        assertEquals(SummaryStatus.NOT_STARTED, state.summaryStatus)
        assertEquals(0L, state.elapsedMs)
    }

    @Test
    fun `enum sets contain the requested lifecycle values`() {
        assertEquals(
            listOf(
                "IDLE",
                "PREPARING",
                "RECORDING",
                "PAUSED",
                "FINALIZING",
                "COMPLETED",
                "FAILED",
                "CANCELLED",
            ),
            MeetingPhase.entries.map { it.name },
        )
        assertEquals(
            listOf(
                "STOPPED",
                "READING",
                "DIARIZING",
                "TRANSCRIBING",
                "TRANSCRIBED",
                "DIARIZED",
                "SUMMARY_READY",
                "COMPLETED",
            ),
            FinalizeStage.entries.map { it.name },
        )
        assertEquals(
            listOf(
                "NOT_CONFIGURED",
                "NOT_STARTED",
                "GENERATING",
                "READY",
                "FAILED",
                "EMPTY_TRANSCRIPT",
            ),
            SummaryStatus.entries.map { it.name },
        )
        assertEquals(
            listOf("DISABLED", "MODEL_MISSING", "PENDING", "RUNNING", "READY", "FAILED", "SKIPPED"),
            DiarizationStatus.entries.map { it.name },
        )
        assertTrue(MeetingPhase.entries.contains(MeetingPhase.PAUSED))
        assertFalse(MeetingPhase.entries.isEmpty())
    }
}
