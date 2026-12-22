package com.yyh.aiphone.data

/**
 * Persisted user configuration. Defaults match the DeepSeek OpenAI-compatible endpoint.
 */
data class AppSettings(
    val baseUrl: String = DEFAULT_BASE_URL,
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
    val thinkingDisabledByDefault: Boolean = true,
    val autoThinkingOnStuck: Boolean = true,
    val visionFallback: Boolean = true,
    val bixbyCaptureEnabled: Boolean = true,
    val shizukuEnhanced: Boolean = false,
    val overlayEnabled: Boolean = true,
    /** Speak step narration with the on-device neural TTS when its model is ready. */
    val voiceNarrationEnabled: Boolean = true,
    /** "" = auto-detect; otherwise MeetingDeviceTier name (FLAGSHIP/MIDRANGE). */
    val meetingDeviceTier: String = "",
    /** OpenAI-compatible endpoint used only for meeting minutes/summary analysis. */
    val meetingAiBaseUrl: String = DEFAULT_MEETING_AI_BASE_URL,
    val meetingAiApiKey: String = DEFAULT_MEETING_AI_API_KEY,
    val meetingAiModel: String = DEFAULT_MEETING_AI_MODEL,
    val lastManualPrompt: String = "",
    /** Random secret required by the `RUN_GOAL` broadcast. Generated on first run. */
    val triggerToken: String = "",
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_MODEL = "deepseek-flash"
        /** Local LAN Magpie gateway; the phone reaches it through the host's LAN proxy. */
        const val DEFAULT_MEETING_AI_BASE_URL = "http://192.168.1.23:3425/v1"
        const val DEFAULT_MEETING_AI_API_KEY = "magpie"
        /** Magpie's DeepSeek routing group; can be changed from the model picker. */
        const val DEFAULT_MEETING_AI_MODEL = "auto/deepseek-v4.1-flash"
    }
}
