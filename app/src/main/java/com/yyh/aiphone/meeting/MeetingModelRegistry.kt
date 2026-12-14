package com.yyh.aiphone.meeting

import android.content.Context
import com.yyh.aiphone.asr.AsrModelManager
import com.yyh.aiphone.asr.AsrModelSpec
import com.yyh.aiphone.asr.AsrModelCatalog
import com.yyh.aiphone.asr.AsrModelStatus
import java.io.File
import kotlinx.coroutines.flow.StateFlow

/**
 * Owns the ASR model managers used by meeting transcription.
 *
 * Mandarin reuses the app-wide Bixby/voice-capture manager so the model is downloaded and
 * installed only once. Sichuan and Cantonese get independent managers, but nothing is
 * downloaded automatically; the settings/meeting UI must call `download()` explicitly.
 */
class MeetingModelRegistry(
    context: Context,
    private val mandarinManager: AsrModelManager,
    managerFactory: (AsrModelSpec) -> AsrModelManager = { spec ->
        AsrModelManager(context.applicationContext, spec)
    },
) {

    private val managers: Map<MeetingDialect, AsrModelManager> = mapOf(
        MeetingDialect.MANDARIN to mandarinManager,
        MeetingDialect.SICHUAN to managerFactory(modelSpec(MeetingDialect.SICHUAN)),
        MeetingDialect.CANTONESE to managerFactory(modelSpec(MeetingDialect.CANTONESE)),
        MeetingDialect.SENSE_VOICE to managerFactory(modelSpec(MeetingDialect.SENSE_VOICE)),
    )

    init {
        // Cheap metadata checks only; never starts a download.
        managers.values.forEach { manager ->
            runCatching { manager.refresh() }
        }
    }

    fun manager(dialect: MeetingDialect): AsrModelManager = managers.getValue(dialect)

    fun status(dialect: MeetingDialect): StateFlow<AsrModelStatus> = manager(dialect).status

    fun isReady(dialect: MeetingDialect): Boolean = manager(dialect).isReady()

    fun modelDir(dialect: MeetingDialect): File = manager(dialect).installedDir()

    /**
     * Deletes a dialect-specific model. Mandarin is shared with Bixby voice capture, so it must
     * be managed through the normal ASR settings flow and is rejected here.
     */
    fun deleteModel(dialect: MeetingDialect): Boolean {
        if (!canDeleteModel(dialect)) return false
        manager(dialect).delete()
        return true
    }

    companion object {
        fun modelSpec(dialect: MeetingDialect): AsrModelSpec = when (dialect) {
            MeetingDialect.MANDARIN -> AsrModelCatalog.streamingZipformerMultiZhHans
            MeetingDialect.SICHUAN -> AsrModelCatalog.sichuanParaformer
            MeetingDialect.CANTONESE -> AsrModelCatalog.cantoneseWenetSpeechYue
            MeetingDialect.SENSE_VOICE -> AsrModelCatalog.senseVoice
        }

        /** Mandarin is shared with [com.yyh.aiphone.AiPhoneApp.asrModelManager]. */
        fun usesSharedMandarinManager(dialect: MeetingDialect): Boolean =
            dialect == MeetingDialect.MANDARIN

        /**
         * Only models owned by the meeting feature may be deleted from it. Deleting Mandarin
         * would break Bixby voice capture, so that operation stays in the shared ASR settings.
         */
        fun canDeleteModel(dialect: MeetingDialect): Boolean = !usesSharedMandarinManager(dialect)
    }
}
