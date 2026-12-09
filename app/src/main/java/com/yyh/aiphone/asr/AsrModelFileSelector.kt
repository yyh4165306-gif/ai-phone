package com.yyh.aiphone.asr

/**
 * Picks the ONNX file for one model role ("encoder", "decoder" or "joiner").
 *
 * The published zh-hans archive mixes quantizations: encoder/joiner are `.int8.onnx` while the
 * decoder is a plain `.onnx`. Always prefer the int8 variant when both are present, and fall back
 * to the plain file only when no int8 file exists. Pure string logic so it is testable on the JVM.
 */
internal object AsrModelFileSelector {

    fun select(fileNames: Collection<String>, prefix: String): String? {
        val int8 = matching(fileNames, "$prefix*.int8.onnx")
        if (int8.isNotEmpty()) return int8.first()
        return matching(fileNames, "$prefix*.onnx").firstOrNull()
    }

    private fun matching(fileNames: Collection<String>, glob: String): List<String> {
        val rule = RequiredFileRule(glob)
        return fileNames
            .filter { rule.matches(it) }
            .sortedWith(compareBy({ it.length }, { it }))
    }
}
