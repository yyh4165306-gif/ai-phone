package com.yyh.aiphone.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import com.yyh.aiphone.debug.AppLog
import java.util.Locale

/**
 * Chooses the most natural available Chinese system voice.
 *
 * Android's default Chinese voice is often the embedded LSTM (`...-lstm-embedded`), which sounds
 * noticeably mechanical. When the device exposes higher-quality or network voices we prefer those,
 * while still falling back to a local voice when there is no network. The selection is logged so
 * the user can report which voice their device actually used.
 */
object TtsVoiceSelector {

    data class Selection(
        val voice: Voice?,
        val label: String,
        val networkRequired: Boolean,
        val quality: Int,
    )

    fun apply(tts: TextToSpeech, context: Context): Selection? {
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
        val chinese = voices.filter { voice ->
            voice.locale.language.equals("zh", ignoreCase = true) ||
                voice.locale.language.equals("cmn", ignoreCase = true)
        }
        if (chinese.isEmpty()) {
            AppLog.w(TAG, "系统 TTS 未提供中文 voice，保留 setLanguage 默认发音人")
            applyProsody(tts)
            return null
        }

        val online = isOnline(context)
        val localVoices = chinese.filter { !it.isNetworkConnectionRequired }
        val candidates = if (online) chinese else localVoices
        if (candidates.isEmpty()) {
            AppLog.w(TAG, "没有可用的离线中文 voice，保留默认发音人")
            applyProsody(tts)
            return null
        }
        val best = candidates.maxWithOrNull(
            compareBy<Voice>(
                { qualityScore(it.quality) },
                { if (it.locale.country.equals("CN", ignoreCase = true)) 1 else 0 },
                { if (it.isNetworkConnectionRequired && online) 1 else 0 },
                { if (!it.isNetworkConnectionRequired) 1 else 0 },
                { -it.name.length },
            ),
        )
        if (best == null) {
            applyProsody(tts)
            return null
        }

        val applied = runCatching { tts.voice = best }.isSuccess
        if (!applied) {
            AppLog.w(TAG, "设置 voice 失败，保留默认发音人：${best.name}")
        }
        applyProsody(tts)
        val label = "${best.name} (${best.locale.toLanguageTag()})"
        AppLog.i(
            TAG,
            "TTS voice 选择=${label} quality=${best.quality} " +
                "network=${best.isNetworkConnectionRequired} online=$online applied=$applied",
        )
        // Log the full candidate list once per process so a robotic-sounding device can be
        // diagnosed without guessing which voices are installed.
        if (loggedCandidates.compareAndSet(false, true)) {
            val summary = chinese.sortedBy { it.name }.joinToString("; ") { voice ->
                "${voice.name}|${voice.locale.toLanguageTag()}|q=${voice.quality}" +
                    "|net=${voice.isNetworkConnectionRequired}"
            }
            AppLog.i(TAG, "系统中文 TTS 发音人候选：$summary")
        }
        return Selection(
            voice = best,
            label = label,
            networkRequired = best.isNetworkConnectionRequired,
            quality = best.quality,
        )
    }

    private fun applyProsody(tts: TextToSpeech) {
        runCatching { tts.setSpeechRate(DEFAULT_RATE) }
        runCatching { tts.setPitch(DEFAULT_PITCH) }
    }

    private fun qualityScore(quality: Int): Int = when (quality) {
        Voice.QUALITY_VERY_HIGH -> 5
        Voice.QUALITY_HIGH -> 4
        Voice.QUALITY_NORMAL -> 3
        Voice.QUALITY_LOW -> 2
        Voice.QUALITY_VERY_LOW -> 1
        else -> 0
    }

    private fun isOnline(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private const val TAG = "TtsVoice"
    private const val DEFAULT_RATE = 0.95f
    private const val DEFAULT_PITCH = 1.03f
    private val loggedCandidates = java.util.concurrent.atomic.AtomicBoolean(false)
}
