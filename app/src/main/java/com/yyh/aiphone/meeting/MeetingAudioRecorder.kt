package com.yyh.aiphone.meeting

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.yyh.aiphone.debug.AppLog
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Records a meeting to a 16 kHz mono PCM16 WAV file.
 *
 * Audio is captured on a dedicated thread with [AudioRecord.READ_BLOCKING]. The [WavFileWriter]
 * stays open across [pause]/[resume] so pauses simply create a gap in wall-clock time without
 * inserting silence. The header is flushed about once per second and again on pause/stop.
 *
 * This class performs blocking disk I/O and must not be driven from the main thread except for the
 * short lifecycle calls. [stop] and [release] are idempotent.
 */
class MeetingAudioRecorder(
    private val outputFile: File,
    private val onError: (Throwable) -> Unit = {},
    /** Receives a copy of each ~100 ms PCM16 chunk with its timeline start (includes pauses). */
    private val onAudioChunk: ((ShortArray, Long) -> Unit)? = null,
) {

    data class Stats(
        /** Duration of captured audio; pauses are excluded. */
        val durationMs: Long,
        /** PCM payload bytes written after the 44-byte WAV header. */
        val bytes: Long,
    )

    private enum class State { IDLE, RECORDING, PAUSED, STOPPED, RELEASED }

    private val lock = Any()

    private var writer: WavFileWriter? = null
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var state = State.IDLE
    private var lastStats = Stats(durationMs = 0L, bytes = 0L)
    /** Total captured samples across pause/resume, used for live transcript timestamps. */
    @Volatile
    private var capturedSamples: Long = 0L

    @Volatile
    private var capturing = false

    @Volatile
    private var lastError: Throwable? = null

    /** True while the microphone is actively being read. */
    val isRecording: Boolean
        get() = synchronized(lock) { state == State.RECORDING }

    /** True after [start] until [stop]/[release]. */
    val isOpen: Boolean
        get() = synchronized(lock) { writer != null && state != State.RELEASED }

    /** Starts the first capture segment. Throws when AudioRecord cannot be initialized. */
    fun start() {
        synchronized(lock) {
            check(state == State.IDLE) { "recorder already started" }
            capturedSamples = 0L
            val newWriter = WavFileWriter(outputFile)
            writer = newWriter
            try {
                startCaptureLocked()
            } catch (error: Throwable) {
                runCatching { newWriter.close() }
                writer = null
                state = State.IDLE
                throw error
            }
            state = State.RECORDING
        }
    }

    /**
     * Stops and releases the microphone but keeps the WAV open. Pausing an already paused or
     * stopped recorder is a no-op.
     */
    fun pause() {
        val record: AudioRecord?
        val thread: Thread?
        synchronized(lock) {
            if (state != State.RECORDING) return
            state = State.PAUSED
            capturing = false
            record = audioRecord
            thread = captureThread
        }
        stopCapture(record, thread)
        synchronized(lock) {
            if (audioRecord === record) audioRecord = null
            if (captureThread === thread) captureThread = null
            runCatching { writer?.flush() }
        }
    }

    /** Reopens the microphone and continues appending to the same WAV. */
    fun resume() {
        synchronized(lock) {
            check(state == State.PAUSED) { "recorder is not paused" }
            startCaptureLocked()
            state = State.RECORDING
        }
    }

    /** Stops capture, closes the WAV and returns the final stats. Safe to call repeatedly. */
    fun stop(): Stats {
        val record: AudioRecord?
        val thread: Thread?
        val activeWriter: WavFileWriter?
        synchronized(lock) {
            if (state == State.RELEASED || state == State.STOPPED) return lastStats
            if (state == State.RECORDING) {
                state = State.PAUSED
                capturing = false
            }
            record = audioRecord
            thread = captureThread
            activeWriter = writer
        }
        stopCapture(record, thread)

        synchronized(lock) {
            if (audioRecord === record) audioRecord = null
            if (captureThread === thread) captureThread = null
            if (activeWriter != null) {
                runCatching { activeWriter.close() }
            }
            lastStats = Stats(
                durationMs = activeWriter?.durationMs ?: 0L,
                bytes = activeWriter?.audioBytes ?: 0L,
            )
            writer = null
            state = State.STOPPED
            return lastStats
        }
    }

    /** Stops if needed and marks the recorder unusable. Never throws. */
    fun release() {
        runCatching { stop() }
        synchronized(lock) {
            capturing = false
            audioRecord = null
            captureThread = null
            writer = null
            state = State.RELEASED
        }
    }

    /** Last capture error, if any. Cleared by [start]. */
    fun error(): Throwable? = lastError

    @SuppressLint("MissingPermission") // The foreground service checks RECORD_AUDIO before start.
    private fun startCaptureLocked() {
        check(state != State.RELEASED) { "recorder is released" }
        val activeWriter = writer ?: throw IllegalStateException("recorder has no WAV writer")
        lastError = null

        val minBufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            throw IOException("设备不支持 16 kHz 单声道录音（$minBufferBytes）")
        }
        val bufferBytes = max(minBufferBytes * 2, MIN_AUDIO_BUFFER_BYTES)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            throw IOException("麦克风初始化失败，请检查录音权限或是否被其他应用占用")
        }
        try {
            record.startRecording()
        } catch (error: Throwable) {
            runCatching { record.release() }
            throw error
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { record.release() }
            throw IOException("麦克风未能开始录音")
        }

        audioRecord = record
        capturing = true
        AppLog.i(
            TAG,
            "麦克风已启动 source=VOICE_RECOGNITION sampleRate=$SAMPLE_RATE " +
                "channels=1 minBuffer=$minBufferBytes buffer=$bufferBytes",
        )
        val thread = Thread({ captureLoop(record, activeWriter) }, THREAD_NAME).apply {
            isDaemon = true
        }
        captureThread = thread
        thread.start()
    }

    private fun captureLoop(record: AudioRecord, activeWriter: WavFileWriter) {
        val buffer = ShortArray(CAPTURE_BUFFER_SHORTS)
        var lastFlushAt = SystemClock.elapsedRealtime()
        var levelWindowStart = lastFlushAt
        var levelSamples = 0L
        var levelSumSquares = 0.0
        var levelPeak = 0f
        try {
            while (capturing) {
                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read > 0) {
                    val chunkStartMs = capturedSamples * 1000L / SAMPLE_RATE
                    capturedSamples += read
                    activeWriter.writeShorts(buffer, 0, read)
                    onAudioChunk?.let { callback ->
                        runCatching { callback(buffer.copyOf(read), chunkStartMs) }
                            .onFailure { error ->
                                AppLog.w(TAG, "实时转写音频回调失败: ${error.message}")
                            }
                    }
                    for (index in 0 until read) {
                        val sample = buffer[index] / 32768f
                        levelSumSquares += sample * sample
                        levelPeak = max(levelPeak, abs(sample))
                        levelSamples++
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - levelWindowStart >= LEVEL_LOG_INTERVAL_MS) {
                        logLevel(levelSamples, levelSumSquares, levelPeak)
                        levelWindowStart = now
                        levelSamples = 0L
                        levelSumSquares = 0.0
                        levelPeak = 0f
                    }
                    if (now - lastFlushAt >= FLUSH_INTERVAL_MS) {
                        activeWriter.flush()
                        lastFlushAt = now
                    }
                } else if (read < 0) {
                    throw IOException("读取麦克风失败（$read）")
                }
            }
        } catch (error: Throwable) {
            if (capturing) {
                capturing = false
                lastError = error
                runCatching { onError(error) }
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            synchronized(lock) {
                if (audioRecord === record) audioRecord = null
                if (captureThread === Thread.currentThread()) captureThread = null
            }
        }
    }

    /** Periodic, text-free audio diagnostics so a silent/failed microphone is visible in logs. */
    private fun logLevel(samples: Long, sumSquares: Double, peak: Float) {
        if (samples <= 0L) return
        val rms = sqrt(sumSquares / samples)
        val dbfs = if (rms > 0.0) (20.0 * log10(rms)).toInt() else -120
        AppLog.i(
            TAG,
            "音频电平 rms=${formatLevel(rms)} peak=${formatLevel(peak)} " +
                "dbfs=$dbfs samples=$samples" +
                if (peak < SILENCE_PEAK) "（接近静音，请检查麦克风占用/权限）" else "",
        )
    }

    private fun formatLevel(value: Float): String =
        String.format(java.util.Locale.US, "%.4f", value)

    private fun formatLevel(value: Double): String =
        String.format(java.util.Locale.US, "%.4f", value)

    private fun stopCapture(record: AudioRecord?, thread: Thread?) {
        if (record != null) {
            runCatching { record.stop() }
        }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(CAPTURE_JOIN_TIMEOUT_MS) }
        }
    }

    companion object {
        const val SAMPLE_RATE: Int = 16_000
        private const val CAPTURE_BUFFER_SHORTS = 3_200 // 100 ms at 16 kHz
        private const val MIN_AUDIO_BUFFER_BYTES = 32_000
        private const val FLUSH_INTERVAL_MS = 1_000L
        private const val LEVEL_LOG_INTERVAL_MS = 15_000L
        private const val SILENCE_PEAK = 0.001f
        private const val CAPTURE_JOIN_TIMEOUT_MS = 3_000L
        private const val THREAD_NAME = "MeetingAudioRecorder"
        private const val TAG = "MeetingRecorder"
    }
}
