package com.yyh.aiphone.meeting

import com.yyh.aiphone.asr.AsrModelCatalog
import com.yyh.aiphone.asr.AsrModelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingModelRegistryTest {

    @Test
    fun `model kinds map to catalog models`() {
        assertSame(
            AsrModelCatalog.funAsrNano,
            MeetingModelRegistry.modelSpec(MeetingModelKind.FUNASR_NANO),
        )
        assertSame(
            AsrModelCatalog.streamingZipformerMultiZhHans,
            MeetingModelRegistry.modelSpec(MeetingModelKind.MANDARIN),
        )
        assertSame(
            AsrModelCatalog.sichuanParaformer,
            MeetingModelRegistry.modelSpec(MeetingModelKind.SICHUAN),
        )
        assertSame(
            AsrModelCatalog.cantoneseWenetSpeechYue,
            MeetingModelRegistry.modelSpec(MeetingModelKind.CANTONESE),
        )
        assertSame(
            AsrModelCatalog.senseVoice,
            MeetingModelRegistry.modelSpec(MeetingModelKind.SENSE_VOICE),
        )
        MeetingModelKind.values().forEach { kind ->
            assertEquals(kind.modelId, MeetingModelRegistry.modelSpec(kind).id)
        }
    }

    @Test
    fun `mandarin shares the app-wide model`() {
        assertTrue(MeetingModelRegistry.usesSharedMandarinManager(MeetingModelKind.MANDARIN))
        assertSame(
            AsrModelCatalog.default,
            MeetingModelRegistry.modelSpec(MeetingModelKind.MANDARIN),
        )
    }

    @Test
    fun `sichuan cantonese and flagship use independent models`() {
        val sichuan = MeetingModelRegistry.modelSpec(MeetingModelKind.SICHUAN)
        val cantonese = MeetingModelRegistry.modelSpec(MeetingModelKind.CANTONESE)
        val mandarin = MeetingModelRegistry.modelSpec(MeetingModelKind.MANDARIN)
        val flagship = MeetingModelRegistry.modelSpec(MeetingModelKind.FUNASR_NANO)

        assertNotEquals(sichuan.id, cantonese.id)
        assertNotEquals(sichuan.id, mandarin.id)
        assertNotEquals(cantonese.id, mandarin.id)
        assertNotEquals(flagship.id, mandarin.id)
        assertEquals(AsrModelFamily.OFFLINE_PARAFORMER, sichuan.family)
        assertEquals(AsrModelFamily.OFFLINE_WENET_CTC, cantonese.family)
        assertEquals(AsrModelFamily.OFFLINE_FUNASR_NANO, flagship.family)
        assertFalse(MeetingModelRegistry.usesSharedMandarinManager(MeetingModelKind.SICHUAN))
        assertFalse(MeetingModelRegistry.usesSharedMandarinManager(MeetingModelKind.CANTONESE))
        assertFalse(MeetingModelRegistry.usesSharedMandarinManager(MeetingModelKind.FUNASR_NANO))
    }

    @Test
    fun `shared mandarin model cannot be deleted from the meeting registry`() {
        assertFalse(MeetingModelRegistry.canDeleteModel(MeetingModelKind.MANDARIN))
        assertTrue(MeetingModelRegistry.canDeleteModel(MeetingModelKind.SICHUAN))
        assertTrue(MeetingModelRegistry.canDeleteModel(MeetingModelKind.CANTONESE))
        assertTrue(MeetingModelRegistry.canDeleteModel(MeetingModelKind.FUNASR_NANO))
        assertTrue(MeetingModelRegistry.canDeleteModel(MeetingModelKind.SENSE_VOICE))
    }

    @Test
    fun `old dialect metadata infers a model kind`() {
        assertEquals(
            MeetingModelKind.MANDARIN,
            MeetingModelRegistry.defaultModelKind(MeetingDialect.MANDARIN),
        )
        assertEquals(
            MeetingModelKind.SICHUAN,
            MeetingModelRegistry.defaultModelKind(MeetingDialect.SICHUAN),
        )
        assertEquals(
            MeetingModelKind.CANTONESE,
            MeetingModelRegistry.defaultModelKind(MeetingDialect.CANTONESE),
        )
        assertEquals(
            MeetingModelKind.SENSE_VOICE,
            MeetingModelRegistry.defaultModelKind(MeetingDialect.SENSE_VOICE),
        )
        assertEquals(
            MeetingModelKind.FUNASR_NANO,
            MeetingModelRegistry.defaultModelKind(MeetingDialect.HENAN),
        )
    }
}
