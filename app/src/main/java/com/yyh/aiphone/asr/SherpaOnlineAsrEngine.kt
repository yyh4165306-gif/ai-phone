package com.yyh.aiphone.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * Thin wrapper around sherpa-onnx's streaming recognizer.
 *
 * All methods are synchronized: the capture thread feeds audio while the UI thread may read a
 * partial result or release the engine. Callers should still load/accept/decode/release on a
 * background thread because the native calls can take a few milliseconds.
 *
 * A single stream represents one utterance. Call [reset] between utterances.
 */
class SherpaOnlineAsrEngine private constructor(
    private val recognizer: OnlineRecognizer,
    private var stream: OnlineStream?,
) {

    private var released = false

    @Synchronized
    fun accept(samples: FloatArray) {
        if (released || samples.isEmpty()) return
        stream?.acceptWaveform(samples, SAMPLE_RATE)
    }

    @Synchronized
    fun decode() {
        if (released) return
        val current = stream ?: return
        while (!released && recognizer.isReady(current)) {
            recognizer.decode(current)
        }
    }

    @Synchronized
    fun partialText(): String {
        if (released) return ""
        val current = stream ?: return ""
        return recognizer.getResult(current).text
    }

    @Synchronized
    fun isEndpoint(): Boolean {
        if (released) return false
        val current = stream ?: return false
        return recognizer.isEndpoint(current)
    }

    /** Flushes the current utterance and returns its final text. */
    @Synchronized
    fun finish(): String {
        if (released) return ""
        val current = stream ?: return ""
        current.inputFinished()
        while (!released && recognizer.isReady(current)) {
            recognizer.decode(current)
        }
        return recognizer.getResult(current).text
    }

    /** Discards the current stream and prepares a fresh one for the next utterance. */
    @Synchronized
    fun reset() {
        if (released) return
        stream?.release()
        stream = recognizer.createStream()
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        stream?.release()
        stream = null
        recognizer.release()
    }

    companion object {
        const val SAMPLE_RATE = 16000

        private const val ENCODER_PREFIX = "encoder"
        private const val DECODER_PREFIX = "decoder"
        private const val JOINER_PREFIX = "joiner"
        private const val TOKENS_FILE = "tokens.txt"

        /**
         * Loads a model root as installed by [AsrModelManager]. The ONNX file names carry an
         * epoch/chunk suffix, so each one is discovered by role instead of being hard-coded.
         * Quantized `.int8.onnx` files are preferred when both variants exist.
         */
        fun load(modelDir: File, numThreads: Int = 2): SherpaOnlineAsrEngine {
            require(modelDir.isDirectory) { "模型目录不存在：${modelDir.absolutePath}" }
            val tokens = File(modelDir, TOKENS_FILE)
            require(tokens.isFile) { "模型目录缺少 $TOKENS_FILE" }

            val encoder = findModelFile(modelDir, ENCODER_PREFIX)
            val decoder = findModelFile(modelDir, DECODER_PREFIX)
            val joiner = findModelFile(modelDir, JOINER_PREFIX)

            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        joiner = joiner.absolutePath,
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                ),
                decodingMethod = "greedy_search",
                enableEndpoint = true,
            )

            val recognizer = OnlineRecognizer(null, config)
            return try {
                SherpaOnlineAsrEngine(recognizer, recognizer.createStream())
            } catch (error: Throwable) {
                runCatching { recognizer.release() }
                throw error
            }
        }

        private fun findModelFile(dir: File, prefix: String): File {
            val fileNames = dir.listFiles()
                ?.filter { it.isFile }
                ?.map { it.name }
                .orEmpty()
            val selected = AsrModelFileSelector.select(fileNames, prefix)
                ?: throw IllegalStateException(
                    "模型目录缺少文件：$prefix*.int8.onnx 或 $prefix*.onnx",
                )
            return File(dir, selected)
        }
    }
}
