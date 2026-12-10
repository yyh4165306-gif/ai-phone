package com.yyh.aiphone.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import com.yyh.aiphone.debug.AppLog
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lazy Android TTS used only for human-confirmation pauses and hard errors. No engine is created
 * until the first prompt, and [shutdownAfterSpeech] releases it as soon as the utterance has had
 * time to finish. Initialization failures are logged once and never crash the agent.
 */
class TtsSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val utteranceCounter = AtomicInteger(0)

    private var engine: TextToSpeech? = null
    private var initializing = false
    private var ready = false
    private var failed = false
    private var pendingText: String? = null
    private var lastSpokenAt = 0L
    private var shutdownRunnable: Runnable? = null

    fun speak(text: String) {
        val message = text.trim()
        if (message.isEmpty() || failed) return
        lastSpokenAt = SystemClock.elapsedRealtime()
        vibrate()
        ensureEngine()
        if (ready) {
            speakNow(message)
        } else {
            pendingText = message
        }
    }

    /**
     * Shuts the engine down immediately, or after a short grace period when it just spoke. The
     * grace keeps the confirmation prompt audible without leaving a resident TTS engine.
     */
    fun shutdownAfterSpeech(graceMs: Long = DEFAULT_RELEASE_GRACE_MS) {
        cancelScheduledShutdown()
        if (engine == null && !initializing) return
        val elapsed = lastSpokenAt + graceMs - SystemClock.elapsedRealtime()
        if (lastSpokenAt <= 0L || elapsed <= 0L) {
            shutdown()
            return
        }
        val runnable = Runnable { shutdown() }
        shutdownRunnable = runnable
        handler.postDelayed(runnable, elapsed)
    }

    fun shutdown() {
        cancelScheduledShutdown()
        pendingText = null
        ready = false
        initializing = false
        val current = engine
        engine = null
        if (current != null) {
            runCatching { current.stop() }
            runCatching { current.shutdown() }
        }
    }

    private fun ensureEngine() {
        if (engine != null || initializing || failed) return
        initializing = true
        var created: TextToSpeech? = null
        created = TextToSpeech(appContext) { status ->
            initializing = false
            if (status != TextToSpeech.SUCCESS) {
                AppLog.w(TAG, "TTS 初始化失败 status=$status，后续静默")
                failed = true
                runCatching { created?.shutdown() }
                engine = null
                pendingText = null
                return@TextToSpeech
            }
            val language = runCatching {
                created?.setLanguage(Locale.SIMPLIFIED_CHINESE)
            }.getOrNull()
            ready = language != TextToSpeech.LANG_MISSING_DATA &&
                language != TextToSpeech.LANG_NOT_SUPPORTED
            if (!ready) {
                AppLog.w(TAG, "TTS 不支持中文，后续静默")
                failed = true
                runCatching { created?.shutdown() }
                engine = null
                pendingText = null
                return@TextToSpeech
            }
            created?.let { TtsVoiceSelector.apply(it, appContext) }
            val queued = pendingText
            pendingText = null
            if (queued != null) speakNow(queued)
        }
        engine = created
    }

    private fun speakNow(text: String) {
        val current = engine ?: return
        val utteranceId = "aiphone-${utteranceCounter.incrementAndGet()}"
        val result = runCatching {
            current.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            AppLog.w(TAG, "TTS speak 调用失败 result=$result")
        }
    }

    private fun vibrate() {
        runCatching {
            val vibrator = appContext.getSystemService(VibratorManager::class.java)
                ?.defaultVibrator
                ?: return
            vibrator.vibrate(
                VibrationEffect.createOneShot(
                    VIBRATION_MS,
                    VibrationEffect.DEFAULT_AMPLITUDE,
                ),
            )
        }
    }

    private fun cancelScheduledShutdown() {
        shutdownRunnable?.let { handler.removeCallbacks(it) }
        shutdownRunnable = null
    }

    private companion object {
        const val TAG = "Tts"
        const val DEFAULT_RELEASE_GRACE_MS = 5_000L
        const val VIBRATION_MS = 120L
    }
}
