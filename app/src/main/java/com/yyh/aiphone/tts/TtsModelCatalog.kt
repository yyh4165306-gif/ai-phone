package com.yyh.aiphone.tts

import java.io.File

/**
 * One file that must be downloaded. [archive] marks a tar.bz2 package that is extracted before
 * installation; plain files (the vocoder) are copied into the installed model directory as-is.
 */
data class TtsDownloadSpec(
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val fileName: String,
    val archive: Boolean,
)

/**
 * Fixed, in-app TTS model metadata. Deliberately not fetched from a remote manifest so the
 * download URL, byte size and SHA-256 cannot be swapped at runtime.
 *
 * The installed directory must contain every entry in [requiredFiles] plus [requiredDirectories].
 * Paths are relative to the model root and are constants, never user input.
 */
data class TtsModelSpec(
    val id: String,
    val displayName: String,
    val acoustic: TtsDownloadSpec,
    val vocoder: TtsDownloadSpec,
    val requiredFiles: List<String>,
    val requiredDirectories: List<String>,
    val license: String,
    val source: String,
) {
    val totalBytes: Long get() = acoustic.sizeBytes + vocoder.sizeBytes

    fun hasRequiredFiles(dir: File): Boolean {
        if (!dir.isDirectory) return false
        if (!requiredFiles.all { relative -> File(dir, relative).isFile }) return false
        return requiredDirectories.all { relative -> File(dir, relative).isDirectory }
    }

    val requiredFileDescription: String
        get() = requiredFiles.joinToString(", ")
}

object TtsModelCatalog {

    const val MATCHA_ZH_BAKER_ID = "matcha-zh-baker"

    const val ACOUSTIC_MODEL_FILE = "model-steps-3.onnx"
    const val VOCODER_FILE = "vocos-22khz-univ.onnx"
    const val LEXICON_FILE = "lexicon.txt"
    const val TOKENS_FILE = "tokens.txt"
    const val DICT_DIR = "dict"
    val RULE_FST_FILES = listOf("phone.fst", "date.fst", "number.fst")

    /** Matcha Chinese female voice (Icefall) plus the universal 22 kHz vocoder. */
    val matchaZhBaker: TtsModelSpec = TtsModelSpec(
        id = MATCHA_ZH_BAKER_ID,
        displayName = "Matcha 中文女声",
        acoustic = TtsDownloadSpec(
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
                "matcha-icefall-zh-baker.tar.bz2",
            sizeBytes = 75_447_879L,
            sha256 = "842bb11e81b0b476fd39c98724afc32f3c596f92b7306ddeb42addccb759844d",
            fileName = "matcha-icefall-zh-baker.tar.bz2",
            archive = true,
        ),
        vocoder = TtsDownloadSpec(
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/" +
                "vocos-22khz-univ.onnx",
            sizeBytes = 53_884_024L,
            sha256 = "0574a135aa1db2de6e181050db2ec528496cacd4a4701fc5d7faf9f9804c0081",
            fileName = VOCODER_FILE,
            archive = false,
        ),
        requiredFiles = listOf(
            ACOUSTIC_MODEL_FILE,
            VOCODER_FILE,
            LEXICON_FILE,
            TOKENS_FILE,
        ) + RULE_FST_FILES,
        requiredDirectories = listOf(DICT_DIR),
        license = "Icefall 非商用数据集（个人自用）；使用前请核对上游许可",
        source = "k2-fsa/sherpa-onnx GitHub Releases",
    )

    val all: List<TtsModelSpec> = listOf(matchaZhBaker)

    val default: TtsModelSpec = matchaZhBaker

    fun byId(id: String): TtsModelSpec? = all.firstOrNull { it.id == id }
}
