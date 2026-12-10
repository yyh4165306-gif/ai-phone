package com.yyh.aiphone.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.yyh.aiphone.debug.AppLog
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * On-device neural TTS playback for step narration.
 *
 * The native model is loaded lazily on the first [speak] and kept for the process lifetime so
 * consecutive steps stay responsive; it performs no work while idle. Speech is synthesized and
 * played on a single background worker fed by a small conflated [Channel], so callers (including
 * the agent main loop) never block on model loading, synthesis or AudioTrack writes.
 */
class NeuralTtsPlayer(
    private val modelManager: TtsModelManager,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<String>(
        capacity = QUEUE_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val engineLock = Any()
    private var engine: OfflineTts? = null

    /**
     * Serializes synthesis and playback between the queued step-narration worker and prompt
     * callers using [speakAwait]. Without it a prompt could start a second AudioTrack while the
     * previous narration is still playing.
     */
    private val playbackMutex = Mutex()

    @Volatile
    private var released = false

    @Volatile
    private var currentTrack: AudioTrack? = null

    private val worker = scope.launch {
        for (text in queue) {
            if (released) break
            try {
                val played = playbackMutex.withLock { synthesizeAndPlay(text) }
                if (!played) {
                    AppLog.w(TAG, "TTS 播报未完成 textLen=${text.length}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e(TAG, "TTS 播报失败: ${error.message}", error)
                releaseEngine()
            }
        }
    }

    /** Enqueues [text] without blocking. Older pending lines are dropped when the queue is full. */
    fun speak(text: String) {
        if (released) return
        val message = text.trim().replace(Regex("\\s+"), " ").take(MAX_SPEAK_CHARS)
        if (message.isEmpty()) return
        val result = queue.trySend(message)
        if (result.isFailure) {
            AppLog.w(
                TAG,
                "TTS 播报入队失败: ${result.exceptionOrNull()?.message ?: "队列已关闭"}",
            )
        }
    }

    /**
     * Synthesizes and plays [text] while the caller waits, bounded by [timeoutMs].
     *
     * Used by the voice-capture prompt so the microphone opens only after the prompt has actually
     * finished. Returns false when the player is released, the text is blank, synthesis/playback
     * fails or the timeout expires. Prompt playback shares [playbackMutex] with queued step
     * narration but never drops or stops queued lines; a timeout cancels only this prompt.
     */
    suspend fun speakAwait(text: String, timeoutMs: Long): Boolean {
        if (released) return false
        val message = text.trim().replace(Regex("\\s+"), " ").take(MAX_SPEAK_CHARS)
        if (message.isEmpty()) return false
        AppLog.i(TAG, "TTS 提示同步播报开始 textLen=${message.length} timeout=${timeoutMs}ms")
        val startedAt = SystemClock.elapsedRealtime()
        val result = withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) {
                playbackMutex.withLock { synthesizeAndPlay(message) }
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        if (result == null) {
            AppLog.w(TAG, "TTS 提示同步播报超时 duration=${elapsed}ms timeout=${timeoutMs}ms")
            return false
        }
        if (result) {
            AppLog.i(TAG, "TTS 提示同步播报完成 duration=${elapsed}ms")
        } else {
            AppLog.w(TAG, "TTS 提示同步播报失败 duration=${elapsed}ms released=$released")
        }
        return result
    }

    /** Stops the worker and releases the native model and any active AudioTrack. */
    fun release() {
        if (released) return
        released = true
        queue.close()
        worker.cancel()
        releaseEngine()
        runCatching { currentTrack?.stop() }
        scope.cancel()
        AppLog.i(TAG, "TTS 播放器已释放")
    }

    private suspend fun synthesizeAndPlay(text: String): Boolean {
        if (released) return false
        val tts = try {
            synchronized(engineLock) { ensureEngineLocked() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.e(TAG, "TTS 模型加载失败: ${error.message}", error)
            releaseEngine()
            return false
        } ?: return false

        // A prompt timeout may have fired while the (non-cancellable) native model was loading.
        currentCoroutineContext().ensureActive()
        val generateStartedAt = SystemClock.elapsedRealtime()
        AppLog.i(TAG, "TTS 合成开始 textLen=${text.length}")
        val audio = try {
            synchronized(engineLock) {
                val current = engine ?: return false
                current.generate(text, sid = 0, speed = SPEED)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.e(TAG, "TTS 合成失败: ${error.message}", error)
            releaseEngine()
            return false
        }
        val generateMs = SystemClock.elapsedRealtime() - generateStartedAt
        val samples = audio.samples
        val sampleRate = audio.sampleRate.takeIf { it > 0 } ?: tts.sampleRate()
        AppLog.i(
            TAG,
            "TTS 合成完成 textLen=${text.length} samples=${samples.size} " +
                "sampleRate=$sampleRate generate=${generateMs}ms",
        )
        if (released) return false
        currentCoroutineContext().ensureActive()
        return playSamples(samples, sampleRate)
    }

    private fun ensureEngineLocked(): OfflineTts? {
        engine?.let { return it }
        if (!modelManager.isReady()) {
            AppLog.w(TAG, "TTS 模型未就绪，跳过播报")
            return null
        }
        val dir = modelManager.installedDir()
        val startedAt = SystemClock.elapsedRealtime()
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                matcha = OfflineTtsMatchaModelConfig(
                    acousticModel = File(
                        dir,
                        TtsModelCatalog.ACOUSTIC_MODEL_FILE,
                    ).absolutePath,
                    vocoder = File(dir, TtsModelCatalog.VOCODER_FILE).absolutePath,
                    lexicon = File(dir, TtsModelCatalog.LEXICON_FILE).absolutePath,
                    tokens = File(dir, TtsModelCatalog.TOKENS_FILE).absolutePath,
                    dataDir = dir.absolutePath,
                    dictDir = File(dir, TtsModelCatalog.DICT_DIR).absolutePath,
                ),
                numThreads = NUM_THREADS,
                provider = "cpu",
            ),
            ruleFsts = TtsModelCatalog.RULE_FST_FILES.joinToString(",") { name ->
                File(dir, name).absolutePath
            },
            maxNumSentences = 1,
            silenceScale = 0.2f,
        )
        val created = OfflineTts(null, config)
        val sampleRate = created.sampleRate()
        if (sampleRate <= 0) {
            runCatching { created.release() }
            throw IOException("TTS 模型加载后 sampleRate=$sampleRate")
        }
        engine = created
        AppLog.i(
            TAG,
            "TTS 模型加载完成 sampleRate=$sampleRate " +
                "load=${SystemClock.elapsedRealtime() - startedAt}ms path=${dir.absolutePath}",
        )
        return created
    }

    private fun releaseEngine() {
        synchronized(engineLock) {
            val current = engine
            engine = null
            if (current != null) {
                AppLog.i(TAG, "TTS 引擎释放")
                runCatching { current.release() }
            }
        }
    }

    private suspend fun playSamples(samples: FloatArray, sampleRate: Int): Boolean {
        if (samples.isEmpty() || sampleRate <= 0) {
            AppLog.w(
                TAG,
                "TTS 音频为空或采样率无效 sampleRate=$sampleRate samples=${samples.size}",
            )
            return false
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        )
        if (minBuffer <= 0) {
            AppLog.w(TAG, "TTS AudioTrack 缓冲参数无效 minBuffer=$minBuffer sampleRate=$sampleRate")
            releaseEngine()
            return false
        }
        currentCoroutineContext().ensureActive()
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK_FLOATS * FLOAT_BYTES * 2))
                .build()
        } catch (error: Exception) {
            AppLog.e(TAG, "TTS AudioTrack 创建失败: ${error.message}", error)
            releaseEngine()
            return false
        }
        currentTrack = track
        val startedAt = SystemClock.elapsedRealtime()
        try {
            currentCoroutineContext().ensureActive()
            track.play()
            AppLog.i(
                TAG,
                "TTS 播放开始 samples=${samples.size} sampleRate=$sampleRate",
            )
            var offset = 0
            while (offset < samples.size) {
                if (released) return false
                currentCoroutineContext().ensureActive()
                val count = minOf(CHUNK_FLOATS, samples.size - offset)
                val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
                if (written < 0) throw IOException("AudioTrack.write=$written")
                if (written == 0) {
                    delay(PLAYBACK_POLL_MS)
                    continue
                }
                offset += written
            }
            val expectedMs = samples.size * 1000L / sampleRate
            while (!released &&
                SystemClock.elapsedRealtime() - startedAt < expectedMs + PLAYBACK_GRACE_MS
            ) {
                currentCoroutineContext().ensureActive()
                if (track.playbackHeadPosition >= samples.size) break
                delay(PLAYBACK_POLL_MS)
            }
            if (released) return false
            AppLog.i(
                TAG,
                "TTS 播放完成 duration=${SystemClock.elapsedRealtime() - startedAt}ms " +
                    "samples=${samples.size}",
            )
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.e(TAG, "TTS 播放失败: ${error.message}", error)
            releaseEngine()
            return false
        } finally {
            currentTrack = null
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private companion object {
        const val TAG = "NeuralTts"
        const val QUEUE_CAPACITY = 4
        const val MAX_SPEAK_CHARS = 120
        const val NUM_THREADS = 2
        const val SPEED = 0.95f
        const val CHUNK_FLOATS = 4096
        const val FLOAT_BYTES = 4
        const val PLAYBACK_POLL_MS = 20L
        const val PLAYBACK_GRACE_MS = 1000L
    }
}
