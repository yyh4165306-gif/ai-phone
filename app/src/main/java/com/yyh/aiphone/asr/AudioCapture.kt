package com.yyh.aiphone.asr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Minimal 16 kHz mono PCM16 microphone capture for streaming ASR.
 *
 * Audio is delivered as normalized floats plus RMS on a dedicated capture thread. Nothing is
 * written to disk. The owning activity must call [stop]/[release] when it stops being visible.
 */
class AudioCapture(
    context: Context,
    private val onFrame: (samples: FloatArray, rms: Float) -> Unit,
) {

    private class Session(
        val recorder: AudioRecord,
        var thread: Thread? = null,
        val released: AtomicBoolean = AtomicBoolean(false),
    ) {
        @Volatile
        var running: Boolean = true

        fun release() {
            if (released.compareAndSet(false, true)) {
                runCatching { recorder.release() }
            }
        }
    }

    private val appContext = context.applicationContext
    private val lock = Any()
    private var session: Session? = null

    @SuppressLint("MissingPermission")
    fun start() {
        synchronized(lock) {
            check(session == null) { "录音已启动" }
            if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("缺少 RECORD_AUDIO 权限")
            }

            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
            if (minBuffer <= 0) {
                throw IllegalStateException("设备不支持 16 kHz 单声道录音 (code=$minBuffer)")
            }
            val bufferSize = maxOf(minBuffer, FRAME_SAMPLES * 2 * 4)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                CHANNEL,
                ENCODING,
                bufferSize,
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("AudioRecord 初始化失败")
            }
            try {
                recorder.startRecording()
            } catch (error: Exception) {
                recorder.release()
                throw error
            }
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                recorder.release()
                throw IllegalStateException("麦克风启动失败")
            }

            val captureSession = Session(recorder = recorder)
            val thread = Thread({ loop(captureSession) }, "AsrAudioCapture")
            captureSession.thread = thread
            session = captureSession
            thread.start()
        }
    }

    fun stop() {
        val current: Session?
        synchronized(lock) {
            current = session
            session = null
        }
        if (current == null) return
        current.running = false

        // AudioRecord.stop() unblocks read(); the capture thread releases the recorder in its
        // finally block, so a retry can create a fresh AudioRecord immediately afterwards.
        runCatching { current.recorder.stop() }
        if (current.thread !== Thread.currentThread()) {
            runCatching { current.thread?.join(STOP_JOIN_TIMEOUT_MS) }
        }
    }

    fun release() {
        stop()
    }

    private fun loop(captureSession: Session) {
        val recorder = captureSession.recorder
        val shortBuffer = ShortArray(FRAME_SAMPLES)
        try {
            while (captureSession.running) {
                val read = recorder.read(
                    shortBuffer,
                    0,
                    shortBuffer.size,
                    AudioRecord.READ_BLOCKING,
                )
                if (read <= 0) {
                    if (read < 0) break
                    continue
                }
                val samples = FloatArray(read)
                var sumOfSquares = 0.0
                for (index in 0 until read) {
                    val sample = shortBuffer[index] / 32768f
                    samples[index] = sample
                    sumOfSquares += sample * sample
                }
                val rms = sqrt(sumOfSquares / read).toFloat()
                onFrame(samples, rms)
            }
        } catch (_: Exception) {
            // read() reports an error after stop(); normal shutdown path.
        } finally {
            captureSession.running = false
            synchronized(lock) {
                if (session === captureSession) {
                    session = null
                }
            }
            captureSession.release()
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 1024

        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val STOP_JOIN_TIMEOUT_MS = 500L
    }
}
