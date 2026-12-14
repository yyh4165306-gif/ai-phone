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
    fun `dialects map to catalog models`() {
        assertSame(
            AsrModelCatalog.streamingZipformerMultiZhHans,
            MeetingModelRegistry.modelSpec(MeetingDialect.MANDARIN),
        )
        assertSame(
            AsrModelCatalog.sichuanParaformer,
            MeetingModelRegistry.modelSpec(MeetingDialect.SICHUAN),
        )
        assertSame(
            AsrModelCatalog.cantoneseWenetSpeechYue,
            MeetingModelRegistry.modelSpec(MeetingDialect.CANTONESE),
        )
        assertSame(
            AsrModelCatalog.senseVoice,
            MeetingModelRegistry.modelSpec(MeetingDialect.SENSE_VOICE),
        )
        assertEquals(
            MeetingDialect.MANDARIN.modelId,
            MeetingModelRegistry.modelSpec(MeetingDialect.MANDARIN).id,
        )
    }

    @Test
    fun `mandarin shares the app-wide model`() {
        assertTrue(MeetingModelRegistry.usesSharedMandarinManager(MeetingDialect.MANDARIN))
        assertSame(
            AsrModelCatalog.default,
            MeetingModelRegistry.modelSpec(MeetingDialect.MANDARIN),
        )
    }

    @Test
    fun `sichuan and cantonese use independent offline models`() {
        val sichuan = MeetingModelRegistry.modelSpec(MeetingDialect.SICHUAN)
        val cantonese = MeetingModelRegistry.modelSpec(MeetingDialect.CANTONESE)
        val mandarin = MeetingModelRegistry.modelSpec(MeetingDialect.MANDARIN)

        assertNotEquals(sichuan.id, cantonese.id)
        assertNotEquals(sichuan.id, mandarin.id)
        assertNotEquals(cantonese.id, mandarin.id)
        assertEquals(AsrModelFamily.OFFLINE_PARAFORMER, sichuan.family)
        assertEquals(AsrModelFamily.OFFLINE_WENET_CTC, cantonese.family)
        assertFalse(MeetingModelRegistry.usesSharedMandarinManager(MeetingDialect.SICHUAN))
        assertFalse(MeetingModelRegistry.usesSharedMandarinManager(MeetingDialect.CANTONESE))
    }

    @Test
    fun `shared mandarin model cannot be deleted from the meeting registry`() {
        assertFalse(MeetingModelRegistry.canDeleteModel(MeetingDialect.MANDARIN))
        assertTrue(MeetingModelRegistry.canDeleteModel(MeetingDialect.SICHUAN))
        assertTrue(MeetingModelRegistry.canDeleteModel(MeetingDialect.CANTONESE))
        assertTrue(MeetingModelRegistry.canDeleteModel(MeetingDialect.SENSE_VOICE))
    }
}
