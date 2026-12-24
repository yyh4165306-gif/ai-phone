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

    val all: List<AsrModelSpec> = listOf(streamingZipformerMultiZhHans)

    /** The Bixby/voice-capture model; kept as the catalog default. */
    val default: AsrModelSpec = streamingZipformerMultiZhHans

    fun byId(id: String): AsrModelSpec? = all.firstOrNull { it.id == id }
}
