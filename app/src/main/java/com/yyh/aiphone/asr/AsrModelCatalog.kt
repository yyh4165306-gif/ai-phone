package com.yyh.aiphone.asr

import java.io.File

/**
 * A required model file. Patterns are simple globs where `*` matches any run of characters;
 * every other character is literal. Examples: `tokens.txt`, `encoder*.onnx`.
 */
data class RequiredFileRule(val pattern: String) {

    private val regex: Regex = buildRegex(pattern)

    fun matches(fileName: String): Boolean = regex.matches(fileName)

    private companion object {
        fun buildRegex(pattern: String): Regex {
            val builder = StringBuilder("^")
            pattern.forEach { char ->
                when (char) {
                    '*' -> builder.append(".*")
                    '?' -> builder.append('.')
                    else -> builder.append(Regex.escape(char.toString()))
                }
            }
            builder.append('$')
            return Regex(builder.toString())
        }
    }
}

/**
 * One direct file inside a multi-file [AsrModelSpec] download.
 */
data class AsrModelFileSpec(
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
)

/**
 * Fixed, in-app model metadata. Deliberately not fetched from a remote manifest so the
 * download URL, byte size and SHA-256 cannot be swapped at runtime.
 */
data class AsrModelSpec(
    val id: String,
    val displayName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val archiveName: String,
    val license: String,
    val requiredFileRules: List<RequiredFileRule>,
    val family: AsrModelFamily = AsrModelFamily.STREAMING_TRANSDUCER,
    val files: List<AsrModelFileSpec> = emptyList(),
) {
    fun hasRequiredFiles(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val files = dir.listFiles()?.filter { it.isFile } ?: return false
        return requiredFileRules.all { rule -> files.any { rule.matches(it.name) } }
    }

    val requiredFileDescription: String
        get() = requiredFileRules.joinToString(", ") { it.pattern }
}

object AsrModelCatalog {

    const val STREAMING_ZIPFORMER_MULTI_ZH_ID =
        "sherpa-onnx-streaming-zipformer-multi-zh-hans-int8"

    const val SICHUAN_PARAFORMER_ID = "sherpa-onnx-paraformer-zh-small-2024-03-09"

    const val CANTONESE_WENETSPEECH_YUE_ID =
        "sherpa-onnx-wenetspeech-yue-u2pp-conformer-ctc-zh-en-cantonese-int8-2025-09-10"

    const val SENSE_VOICE_ID =
        "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"

    const val FUNASR_NANO_ID =
        "sherpa-onnx-sense-voice-funasr-nano-int8-2025-12-17"

    val streamingZipformerMultiZhHans: AsrModelSpec = AsrModelSpec(
        id = STREAMING_ZIPFORMER_MULTI_ZH_ID,
        displayName = "中文流式语音识别（离线）",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13.tar.bz2",
        sizeBytes = 62_041_550L,
        sha256 = "1a6a02447bc3e7904ff285e40446ca8f368a951f0c64ae435d389a3592faaea1",
        archiveName = "sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13.tar.bz2",
        license = "Apache-2.0（模型由 k2-fsa/sherpa-onnx 发布，使用前请核对上游 LICENSE）",
        requiredFileRules = listOf(
            RequiredFileRule("tokens.txt"),
            // The published archive mixes quantized and fp32 files: encoder/joiner are
            // .int8.onnx while the decoder is a plain .onnx. Accept either quantization.
            RequiredFileRule("encoder*.onnx"),
            RequiredFileRule("decoder*.onnx"),
            RequiredFileRule("joiner*.onnx"),
        ),
    )

    /** Offline Paraformer model used for Sichuan-dialect meeting transcription. */
    val sichuanParaformer: AsrModelSpec = AsrModelSpec(
        id = SICHUAN_PARAFORMER_ID,
        displayName = "四川话语音识别（离线）",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2",
        sizeBytes = 77_920_048L,
        sha256 = "da92b3db5218c5be53aad53e57d1b6e63e7fc98a0e054fbdd6dbe18e9c6b1450",
        archiveName = "sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2",
        license = "Apache-2.0（模型由 k2-fsa/sherpa-onnx 发布，使用前请核对上游 LICENSE）",
        requiredFileRules = listOf(
            RequiredFileRule("tokens.txt"),
            RequiredFileRule("model.int8.onnx"),
        ),
        family = AsrModelFamily.OFFLINE_PARAFORMER,
    )

    /** Offline Wenet CTC model used for Cantonese meeting transcription. */
    val cantoneseWenetSpeechYue: AsrModelSpec = AsrModelSpec(
        id = CANTONESE_WENETSPEECH_YUE_ID,
        displayName = "粤语语音识别（离线）",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-wenetspeech-yue-u2pp-conformer-ctc-zh-en-cantonese-int8-2025-09-10.tar.bz2",
        sizeBytes = 117_203_117L,
        sha256 = "8636295785a43538a1b4620f167bcb89c10ce5ebdcee61c72a388738b783f992",
        archiveName = "sherpa-onnx-wenetspeech-yue-u2pp-conformer-ctc-zh-en-cantonese-int8-" +
            "2025-09-10.tar.bz2",
        license = "Apache-2.0（模型由 k2-fsa/sherpa-onnx 发布，使用前请核对上游 LICENSE）",
        requiredFileRules = listOf(
            RequiredFileRule("tokens.txt"),
            RequiredFileRule("model.int8.onnx"),
        ),
        family = AsrModelFamily.OFFLINE_WENET_CTC,
    )

    /** Offline SenseVoice-Small model with built-in punctuation and ITN for meetings. */
    val senseVoice: AsrModelSpec = AsrModelSpec(
        id = SENSE_VOICE_ID,
        displayName = "高精度离线语音识别（SenseVoice）",
        url = "https://hf-mirror.com/csukuangfj/$SENSE_VOICE_ID/resolve/main/model.int8.onnx",
        sizeBytes = 239_549_735L,
        sha256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
        archiveName = "model.int8.onnx",
        license = "Apache-2.0（模型由 FunAudioLLM/SenseVoice & k2-fsa/sherpa-onnx 发布）",
        requiredFileRules = listOf(
            RequiredFileRule("tokens.txt"),
            RequiredFileRule("model.int8.onnx"),
        ),
        family = AsrModelFamily.OFFLINE_SENSE_VOICE,
        files = listOf(
            AsrModelFileSpec(
                fileName = "model.int8.onnx",
                url = "https://hf-mirror.com/csukuangfj/$SENSE_VOICE_ID/resolve/main/model.int8.onnx",
                sizeBytes = 239_233_841L,
                sha256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
            ),
            AsrModelFileSpec(
                fileName = "tokens.txt",
                url = "https://hf-mirror.com/csukuangfj/$SENSE_VOICE_ID/resolve/main/tokens.txt",
                sizeBytes = 315_894L,
                sha256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
            ),
        ),
    )

    /**
     * Flagship Fun-ASR-Nano model exported to sherpa-onnx's SenseVoice graph. It covers the seven
     * major Chinese dialect families and 26 regional accents, and is tuned for far-field meeting
     * audio, at the cost of a ~264 MB download and higher memory/CPU use than the compact models.
     */
    val funAsrNano: AsrModelSpec = AsrModelSpec(
        id = FUNASR_NANO_ID,
        displayName = "Fun-ASR-Nano 全国方言高精度（离线）",
        url = "https://hf-mirror.com/csukuangfj/$FUNASR_NANO_ID/resolve/main/model.int8.onnx",
        sizeBytes = 264_471_717L,
        sha256 = "9dc6e72aa8bc6f5966cf2857a0ce3a425b1d72e91500e147d66329f407c017a1",
        archiveName = "model.int8.onnx",
        license = "Apache-2.0（模型由 FunAudioLLM/Fun-ASR 发布，使用前请核对上游 LICENSE）",
        requiredFileRules = listOf(
            RequiredFileRule("tokens.txt"),
            RequiredFileRule("model.int8.onnx"),
        ),
        family = AsrModelFamily.OFFLINE_FUNASR_NANO,
        files = listOf(
            AsrModelFileSpec(
                fileName = "model.int8.onnx",
                url = "https://hf-mirror.com/csukuangfj/$FUNASR_NANO_ID/resolve/main/model.int8.onnx",
                sizeBytes = 263_531_902L,
                sha256 = "9dc6e72aa8bc6f5966cf2857a0ce3a425b1d72e91500e147d66329f407c017a1",
            ),
            AsrModelFileSpec(
                fileName = "tokens.txt",
                url = "https://hf-mirror.com/csukuangfj/$FUNASR_NANO_ID/resolve/main/tokens.txt",
                sizeBytes = 939_815L,
                sha256 = "2db4bb25d046e8849e336c9465e248e1694914d996c58c71bdeca18cfb722992",
            ),
        ),
    )

    val all: List<AsrModelSpec> = listOf(
        streamingZipformerMultiZhHans,
        sichuanParaformer,
        cantoneseWenetSpeechYue,
        senseVoice,
        funAsrNano,
    )

    /** The existing Bixby/voice-capture model; kept as the catalog default. */
    val default: AsrModelSpec = streamingZipformerMultiZhHans

    fun byId(id: String): AsrModelSpec? = all.firstOrNull { it.id == id }
}
