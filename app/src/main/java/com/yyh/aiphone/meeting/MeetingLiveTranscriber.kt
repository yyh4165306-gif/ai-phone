package com.yyh.aiphone.meeting

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.yyh.aiphone.asr.AsrTextNormalizer
import com.yyh.aiphone.asr.SherpaOnlineAsrEngine
import com.yyh.aiphone.debug.AppLog
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Transcribes meeting audio while it is being recorded and publishes live segments through
 * [LiveTranscriptState].
 *
 * Audio chunks come from [MeetingAudioRecorder] on its capture thread and are queued; one worker
 * coroutine owns the native recognizer and never runs on the main thread. Mandarin uses the
 * streaming transducer (partial text + endpoint detection); offline models accumulate short
 * utterances (energy-based silence split, max 12 s) and decode each utterance.
 *
 * [finish] drains the queue and returns the complete live transcript so [MeetingProcessor] can
 * skip a second ASR pass after recording stops. If the worker failed or audio was dropped, finish
 * returns an empty list and the processor transparently falls back to full post-processing.
 */
class MeetingLiveTranscriber(
    private val modelKind: MeetingModelKind,
    private val modelDir: File,
    private val onState: (LiveTranscriptState) -> Unit = {},
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commands = Channel<Command>(COMMAND_CAPACITY)
    private val segments = ArrayList<TranscriptSegment>()
    @Volatile
    private var snapshot: List<TranscriptSegment> = emptyList()

    @Volatile
    private var released = false
    @Volatile
    private var droppedAudio = false
    private var fatalError: String? = null
    private var paused = false
    private var status = "正在准备实时转写…"
    private var lastPartial = ""
    private var lastPartialPublishAt = 0L
    private val worker: Job = scope.launch { runWorker() }

    /** Called from the recorder capture thread; must not block. */
    fun offer(samples: ShortArray, startMs: Long) {
        if (released) return
        if (commands.trySend(Command.Audio(samples, startMs)).isFailure) {
            if (!droppedAudio) {
                AppLog.w(TAG, "实时转写队列已满，停止后将回退到完整转写")
            }
            droppedAudio = true
        }
    }

    fun pause() {
        if (!released) commands.trySend(Command.Pause)
    }

    fun resume() {
        if (!released) commands.trySend(Command.Resume)
    }

    /** Flushes the last partial segment and returns the live transcript (empty on failure). */
    suspend fun finish(): List<TranscriptSegment> {
        if (released) return emptyList()
        val deferred = CompletableDeferred<List<TranscriptSegment>>()
        if (commands.trySend(Command.Finish(deferred)).isFailure) return emptyList()
        return withTimeoutOrNull(FINISH_TIMEOUT_MS) { deferred.await() } ?: run {
            AppLog.w(TAG, "实时转写收尾超时，回退到完整转写")
            emptyList()
        }
    }

    /** Stops the worker and releases the native model. Safe to call repeatedly. */
    fun release() {
        if (released) return
        released = true
        commands.close()
        scope.cancel()
    }

    private suspend fun runWorker() {
        var engine: LiveEngine? = null
        try {
            publish(partial = "", force = true)
            engine = try {
                createEngine()
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                fatalError = error.message ?: error.javaClass.simpleName
                status = "实时转写不可用，停止后将完整转写"
                AppLog.e(TAG, "实时转写引擎加载失败: $fatalError", error)
                publish(partial = "", force = true)
                null
            }
            if (engine != null) {
                status = "实时转写中"
                publish(partial = "", force = true)
            }
            while (true) {
                val command = commands.receiveCatching().getOrNull() ?: break
                when (command) {
                    is Command.Audio -> {
                        val active = engine ?: continue
                        if (paused) continue
                        try {
                            val update = active.accept(toFloatArray(command.samples), command.startMs)
                            if (update.segment != null) {
                                addSegment(update.segment)
                                lastPartial = ""
                                publish(partial = "", force = true)
                            } else if (update.partial.isNotEmpty() && update.partial != lastPartial) {
                                val now = System.nanoTime() / 1_000_000L
                                if (now - lastPartialPublishAt >= PARTIAL_PUBLISH_INTERVAL_MS) {
                                    lastPartial = update.partial
                                    lastPartialPublishAt = now
                                    publish(partial = update.partial)
                                }
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            failEngine(active, error)
                            engine = null
                        }
                    }

                    Command.Pause -> {
                        engine?.let { flushEngine(it) }
                        paused = true
                        status = "实时转写已暂停"
                        publish(partial = "", force = true)
                    }

                    Command.Resume -> {
                        paused = false
                        if (engine != null) status = "实时转写中"
                        publish(partial = "", force = true)
                    }

                    is Command.Finish -> {
                        engine?.let { flushEngine(it) }
                        runCatching { engine?.release() }
                        engine = null
                        val result = if (fatalError == null && !droppedAudio) snapshot else emptyList()
                        status = when {
                            fatalError != null -> "实时转写不可用"
                            droppedAudio -> "实时转写落后，已使用完整转写"
                            else -> "实时转写已结束"
                        }
                        publish(partial = "", force = true)
                        command.deferred.complete(result)
                        return
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fatalError = error.message ?: error.javaClass.simpleName
            AppLog.e(TAG, "实时转写异常: $fatalError", error)
            publish(partial = "", force = true)
        } finally {
            runCatching { engine?.release() }
        }
    }

    private fun flushEngine(engine: LiveEngine) {
        try {
            val segment = engine.flush()
            if (segment != null) addSegment(segment)
            lastPartial = ""
        } catch (error: Throwable) {
            failEngine(engine, error)
        }
    }

    private fun failEngine(engine: LiveEngine, error: Throwable) {
        if (error is CancellationException) throw error
        fatalError = error.message ?: error.javaClass.simpleName
        status = "实时转写失败，停止后将完整转写"
        AppLog.e(TAG, "实时转写引擎失败: $fatalError", error)
        runCatching { engine.release() }
        publish(partial = "", force = true)
    }

    private fun addSegment(segment: TranscriptSegment) {
        if (segment.text.isBlank()) return
        val stored = segment.copy(
            id = "live_${segments.size}_${segment.startMs}",
            source = LiveTranscriptAligner.SOURCE_LIVE_ASR,
        )
        segments += stored
        snapshot = segments.toList()
    }

    private fun publish(partial: String, force: Boolean = false) {
        val state = LiveTranscriptState(
            segments = snapshot,
            partialText = partial,
            status = status,
            error = fatalError,
        )
        runCatching { onState(state) }
    }

    private fun createEngine(): LiveEngine = when (modelKind) {
        MeetingModelKind.MANDARIN -> StreamingLiveEngine(modelDir)
        else -> OfflineLiveEngine(modelKind, modelDir)
    }

    private fun toFloatArray(samples: ShortArray): FloatArray =
        FloatArray(samples.size) { index -> samples[index] / 32768f }

    private sealed interface Command {
        class Audio(val samples: ShortArray, val startMs: Long) : Command
        data object Pause : Command
        data object Resume : Command
        class Finish(val deferred: CompletableDeferred<List<TranscriptSegment>>) : Command
    }

    private data class LiveUpdate(
        val segment: TranscriptSegment? = null,
        val partial: String = "",
    )

    private interface LiveEngine {
        fun accept(samples: FloatArray, startMs: Long): LiveUpdate
        fun flush(): TranscriptSegment?
        fun release()
    }

    /** Streaming Zipformer: partial text plus endpoint detection and a 15 s maximum segment. */
    private class StreamingLiveEngine(modelDir: File) : LiveEngine {
        private val engine = SherpaOnlineAsrEngine.load(modelDir, numThreads = NUM_THREADS)
        private var segmentStartMs: Long? = null
        private var segmentEndMs: Long = 0L

        override fun accept(samples: FloatArray, startMs: Long): LiveUpdate {
            if (samples.isEmpty()) return LiveUpdate()
            val start = segmentStartMs ?: startMs.also { segmentStartMs = it }
            segmentEndMs = startMs + samples.size * 1000L / SAMPLE_RATE
            engine.accept(samples)
            engine.decode()
            val partial = AsrTextNormalizer.normalize(engine.partialText(), MAX_TEXT_LENGTH)
            if (engine.isEndpoint() || segmentEndMs - start >= MAX_STREAMING_SEGMENT_MS) {
                val text = AsrTextNormalizer.normalize(engine.finish(), MAX_TEXT_LENGTH)
                engine.reset()
                segmentStartMs = null
                val segment = if (text.isBlank()) {
                    null
                } else {
                    transcriptSegment(start, segmentEndMs, text)
                }
                return LiveUpdate(segment = segment, partial = "")
            }
            return LiveUpdate(partial = partial)
        }

        override fun flush(): TranscriptSegment? {
            val start = segmentStartMs ?: return null
            val end = segmentEndMs
            val text = AsrTextNormalizer.normalize(engine.finish(), MAX_TEXT_LENGTH)
            engine.reset()
            segmentStartMs = null
            return if (text.isBlank() || end <= start) null else transcriptSegment(start, end, text)
        }

        override fun release() {
            engine.release()
        }
    }

    /**
     * Offline Paraformer/Wenet/SenseVoice engine: accumulates audio and splits utterances on
     * ~0.8 s of quiet audio or 12 s maximum, then decodes the completed utterance.
     */
    private class OfflineLiveEngine(
        modelKind: MeetingModelKind,
        modelDir: File,
    ) : LiveEngine {
        private val recognizer = OfflineRecognizer(
            null,
            MeetingTranscriber().buildOfflineRecognizerConfig(
                modelKind,
                modelDir,
                numThreads = NUM_THREADS,
            ),
        )
        private val chunks = ArrayList<FloatArray>()
        private var pendingSamples = 0
        private var pendingStartMs = 0L
        private var pendingEndMs = 0L
        private var pendingPeak = 0f
        private var silenceMs = 0L

        override fun accept(samples: FloatArray, startMs: Long): LiveUpdate {
            if (samples.isEmpty()) return LiveUpdate()
            if (chunks.isEmpty()) pendingStartMs = startMs
            chunks += samples
            pendingSamples += samples.size
            pendingEndMs = startMs + samples.size * 1000L / SAMPLE_RATE
            var sumSquares = 0.0
            var peak = 0f
            for (sample in samples) {
                val absolute = abs(sample)
                if (absolute > peak) peak = absolute
                sumSquares += sample * sample
            }
            pendingPeak = max(pendingPeak, peak)
            val durationMs = samples.size * 1000L / SAMPLE_RATE
            val rms = sqrt(sumSquares / samples.size)
            if (rms < SILENCE_RMS) silenceMs += durationMs else silenceMs = 0L
            val totalMs = pendingSamples * 1000L / SAMPLE_RATE
            val shouldSplit = (silenceMs >= SILENCE_HOLD_MS && totalMs >= MIN_SEGMENT_MS) ||
                totalMs >= MAX_OFFLINE_SEGMENT_MS
            return if (shouldSplit) {
                LiveUpdate(segment = decodePending())
            } else {
                LiveUpdate()
            }
        }

        override fun flush(): TranscriptSegment? = decodePending()

        private fun decodePending(): TranscriptSegment? {
            if (pendingSamples <= 0) return null
            val start = pendingStartMs
            val end = pendingEndMs
            val peak = pendingPeak
            val data = if (chunks.size == 1) {
                chunks[0]
            } else {
                FloatArray(pendingSamples).also { output ->
                    var offset = 0
                    for (chunk in chunks) {
                        chunk.copyInto(output, offset)
                        offset += chunk.size
                    }
                }
            }
            chunks.clear()
            pendingSamples = 0
            pendingEndMs = 0L
            pendingPeak = 0f
            silenceMs = 0L
            if (peak < SILENCE_PEAK) return null
            val stream = recognizer.createStream()
            return try {
                stream.acceptWaveform(data, SAMPLE_RATE)
                recognizer.decode(stream)
                val text = AsrTextNormalizer.normalize(
                    recognizer.getResult(stream).text,
                    MAX_TEXT_LENGTH,
                )
                if (text.isBlank()) null else transcriptSegment(start, end, text)
            } finally {
                runCatching { stream.release() }
            }
        }

        override fun release() {
            recognizer.release()
        }
    }

    private companion object {
        const val TAG = "MeetingLive"
        const val SAMPLE_RATE = WavFileWriter.SAMPLE_RATE
        const val NUM_THREADS = 4
        const val MAX_TEXT_LENGTH = 4_000
        const val COMMAND_CAPACITY = 512
        const val FINISH_TIMEOUT_MS = 120_000L
        const val PARTIAL_PUBLISH_INTERVAL_MS = 300L
        const val MAX_STREAMING_SEGMENT_MS = 15_000L
        const val MAX_OFFLINE_SEGMENT_MS = 12_000L
        const val MIN_SEGMENT_MS = 1_000L
        const val SILENCE_HOLD_MS = 800L
        const val SILENCE_RMS = 0.002f
        const val SILENCE_PEAK = 0.001f

        fun transcriptSegment(startMs: Long, endMs: Long, text: String): TranscriptSegment =
            TranscriptSegment(
                id = "",
                startMs = startMs.coerceAtLeast(0L),
                endMs = endMs.coerceAtLeast(startMs),
                text = text,
                speakerId = null,
                source = LiveTranscriptAligner.SOURCE_LIVE_ASR,
            )
    }
}
