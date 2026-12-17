package com.yyh.aiphone.asr

/** Lifecycle of the on-device ASR model download/install. */
enum class AsrModelPhase {
    NOT_DOWNLOADED,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    READY,
    ERROR,
}

/**
 * Runtime family of a sherpa-onnx model. The app currently only creates streaming transducers
 * for Bixby/voice capture, but meeting transcription can also use offline Paraformer or
 * Wenet CTC models.
 */
enum class AsrModelFamily {
    STREAMING_TRANSDUCER,
    OFFLINE_PARAFORMER,
    OFFLINE_WENET_CTC,
    OFFLINE_SENSE_VOICE,
    OFFLINE_FUNASR_NANO,
}

/**
 * Observable model state. [progress] is 0..1 and is only meaningful while downloading or
 * extracting. [installedBytes] is the on-disk size of a ready model directory.
 */
data class AsrModelStatus(
    val phase: AsrModelPhase = AsrModelPhase.NOT_DOWNLOADED,
    val progress: Float = 0f,
    val message: String? = null,
    val modelId: String? = null,
    val installedBytes: Long = 0L,
) {
    val isReady: Boolean get() = phase == AsrModelPhase.READY
}

/** Typed failure surfaced to the requesting service/UI. */
data class AsrError(
    val code: Code,
    val message: String,
) {
    enum class Code {
        MODEL_NOT_READY,
        MODEL_LOAD_FAILED,
        PERMISSION_DENIED,
        AUDIO_FAILED,
        RECOGNITION_FAILED,
        EMPTY_RESULT,
        UNKNOWN,
    }

    companion object {
        fun modelNotReady(message: String = "语音模型未就绪，请到设置下载"): AsrError =
            AsrError(Code.MODEL_NOT_READY, message)

        fun modelLoadFailed(message: String): AsrError =
            AsrError(Code.MODEL_LOAD_FAILED, message)

        fun permissionDenied(message: String = "需要麦克风权限"): AsrError =
            AsrError(Code.PERMISSION_DENIED, message)

        fun audioFailed(message: String): AsrError =
            AsrError(Code.AUDIO_FAILED, message)

        fun recognitionFailed(message: String): AsrError =
            AsrError(Code.RECOGNITION_FAILED, message)

        fun emptyResult(message: String = "没有听清，请再说一次"): AsrError =
            AsrError(Code.EMPTY_RESULT, message)

        fun unknown(message: String): AsrError = AsrError(Code.UNKNOWN, message)
    }
}

/** Where the voice request originated. Kept for routing/analytics later. */
enum class VoiceSource {
    BIXBY,
    MANUAL,
}

/** One-shot result delivered through [VoiceTriggerBus]. */
sealed interface VoiceResult {
    val requestId: String

    data class Execute(
        override val requestId: String,
        val text: String,
    ) : VoiceResult

    data class Cancelled(
        override val requestId: String,
        val reason: String? = null,
    ) : VoiceResult

    data class Error(
        override val requestId: String,
        val error: AsrError,
    ) : VoiceResult
}
