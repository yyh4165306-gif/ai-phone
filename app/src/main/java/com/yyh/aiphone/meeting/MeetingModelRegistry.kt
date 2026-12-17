package com.yyh.aiphone.meeting

import android.content.Context
import com.yyh.aiphone.asr.AsrModelCatalog
import com.yyh.aiphone.asr.AsrModelManager
import com.yyh.aiphone.asr.AsrModelSpec
import com.yyh.aiphone.asr.AsrModelStatus
import java.io.File
import kotlinx.coroutines.flow.StateFlow

/**
 * Owns the ASR model managers used by meeting transcription.
 *
 * Models are keyed by [MeetingModelKind], not by dialect: the flagship Fun-ASR-Nano model is
 * shared by every dialect/region it covers, while the compact models are shared by their one
 * dialect. Mandarin keeps using the app-wide Bixby/voice-capture manager so the 62 MB model is
 * installed only once. Nothing is downloaded automatically.
 */
class MeetingModelRegistry(
    context: Context,
    private val mandarinManager: AsrModelManager,
    managerFactory: (AsrModelSpec) -> AsrModelManager = { spec ->
        AsrModelManager(context.applicationContext, spec)
    },
) {

    private val managers: Map<MeetingModelKind, AsrModelManager> = mapOf(
        MeetingModelKind.FUNASR_NANO to managerFactory(modelSpec(MeetingModelKind.FUNASR_NANO)),
        MeetingModelKind.MANDARIN to mandarinManager,
        MeetingModelKind.SICHUAN to managerFactory(modelSpec(MeetingModelKind.SICHUAN)),
        MeetingModelKind.CANTONESE to managerFactory(modelSpec(MeetingModelKind.CANTONESE)),
        MeetingModelKind.SENSE_VOICE to managerFactory(modelSpec(MeetingModelKind.SENSE_VOICE)),
    )

    init {
        // Cheap metadata checks only; never starts a download.
        managers.values.forEach { manager ->
            runCatching { manager.refresh() }
        }
    }

    fun manager(kind: MeetingModelKind): AsrModelManager = managers.getValue(kind)

    fun status(kind: MeetingModelKind): StateFlow<AsrModelStatus> = manager(kind).status

    fun isReady(kind: MeetingModelKind): Boolean = manager(kind).isReady()

    fun modelDir(kind: MeetingModelKind): File = manager(kind).installedDir()

    /** Deletes one meeting-owned model. The shared Mandarin model is managed elsewhere. */
    fun deleteModel(kind: MeetingModelKind): Boolean {
        if (!canDeleteModel(kind)) return false
        manager(kind).delete()
        return true
    }

    companion object {
        /** Main models shown to users; [MeetingModelKind.SENSE_VOICE] is legacy-only. */
        val primaryModelKinds: List<MeetingModelKind> = listOf(
            MeetingModelKind.FUNASR_NANO,
            MeetingModelKind.MANDARIN,
            MeetingModelKind.SICHUAN,
            MeetingModelKind.CANTONESE,
        )

        fun modelSpec(kind: MeetingModelKind): AsrModelSpec = when (kind) {
            MeetingModelKind.FUNASR_NANO -> AsrModelCatalog.funAsrNano
            MeetingModelKind.MANDARIN -> AsrModelCatalog.streamingZipformerMultiZhHans
            MeetingModelKind.SICHUAN -> AsrModelCatalog.sichuanParaformer
            MeetingModelKind.CANTONESE -> AsrModelCatalog.cantoneseWenetSpeechYue
            MeetingModelKind.SENSE_VOICE -> AsrModelCatalog.senseVoice
        }

        /** Model kind used for old meeting metadata that predates explicit model selection. */
        fun defaultModelKind(dialect: MeetingDialect): MeetingModelKind = when (dialect) {
            MeetingDialect.MANDARIN -> MeetingModelKind.MANDARIN
            MeetingDialect.SICHUAN -> MeetingModelKind.SICHUAN
            MeetingDialect.CANTONESE -> MeetingModelKind.CANTONESE
            MeetingDialect.SENSE_VOICE -> MeetingModelKind.SENSE_VOICE
            else -> MeetingModelKind.FUNASR_NANO
        }

        /** Returns the model required for a dialect at the selected device tier, or null. */
        fun modelKindFor(dialect: MeetingDialect, tier: MeetingDeviceTier): MeetingModelKind? =
            dialect.modelKindFor(tier)

        fun supportedDialects(tier: MeetingDeviceTier): List<MeetingDialect> =
            MeetingDialect.values().filter { it.selectable && it.modelKindFor(tier) != null }

        /** Mandarin is shared with [com.yyh.aiphone.AiPhoneApp.asrModelManager]. */
        fun usesSharedMandarinManager(kind: MeetingModelKind): Boolean =
            kind == MeetingModelKind.MANDARIN

        fun canDeleteModel(kind: MeetingModelKind): Boolean = !usesSharedMandarinManager(kind)
    }
}
