package com.yyh.aiphone.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * DataStore-backed settings. The API key lives only in the app-private preferences file
 * and must never be written to logs or diagnostics in clear text.
 */
class SettingsRepository(context: Context) {

    private val dataStore = context.applicationContext.settingsDataStore

    val settings: Flow<AppSettings> = dataStore.data
        .catch { error ->
            if (error is IOException) {
                emit(emptyPreferences())
            } else {
                throw error
            }
        }
        .map { preferences -> preferences.toAppSettings() }

    val shizukuEnhanced: Flow<Boolean> = settings.map { it.shizukuEnhanced }

    val overlayEnabled: Flow<Boolean> = settings.map { it.overlayEnabled }

    val triggerToken: Flow<String> = settings.map { it.triggerToken }

    suspend fun saveApiConfig(baseUrl: String, apiKey: String, model: String) {
        dataStore.edit { preferences ->
            preferences[Keys.BASE_URL] = baseUrl.trim()
            preferences[Keys.API_KEY] = apiKey
            preferences[Keys.MODEL] = model.trim()
        }
    }

    suspend fun setThinkingDisabledByDefault(enabled: Boolean) {
        dataStore.edit { it[Keys.THINKING_DISABLED_BY_DEFAULT] = enabled }
    }

    suspend fun setAutoThinkingOnStuck(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_THINKING_ON_STUCK] = enabled }
    }

    suspend fun setVisionFallback(enabled: Boolean) {
        dataStore.edit { it[Keys.VISION_FALLBACK] = enabled }
    }

    suspend fun setBixbyCaptureEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.BIXBY_CAPTURE_ENABLED] = enabled }
    }

    suspend fun setShizukuEnhanced(enabled: Boolean) {
        dataStore.edit { it[Keys.SHIZUKU_ENHANCED] = enabled }
    }

    suspend fun setOverlayEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.OVERLAY_ENABLED] = enabled }
    }

    suspend fun setVoiceNarrationEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.VOICE_NARRATION_ENABLED] = enabled }
    }

    /** Empty string restores automatic flagship/mid-range detection. */
    suspend fun setMeetingDeviceTier(tier: String) {
        dataStore.edit { preferences ->
            if (tier.isBlank()) {
                preferences.remove(Keys.MEETING_DEVICE_TIER)
            } else {
                preferences[Keys.MEETING_DEVICE_TIER] = tier
            }
        }
    }

    /** Saves the OpenAI-compatible endpoint/model used for meeting minutes analysis. */
    suspend fun saveMeetingAiConfig(baseUrl: String, apiKey: String, model: String) {
        dataStore.edit { preferences ->
            preferences[Keys.MEETING_AI_BASE_URL] = baseUrl.trim()
            preferences[Keys.MEETING_AI_API_KEY] = apiKey.trim()
            preferences[Keys.MEETING_AI_MODEL] = model.trim()
        }
    }

    suspend fun setLastManualPrompt(prompt: String) {
        dataStore.edit { it[Keys.LAST_MANUAL_PROMPT] = prompt }
    }

    /**
     * Returns the persisted trigger token, generating a 32-character hex token (UUID without
     * dashes) on first use. Never hard-coded and never logged.
     */
    suspend fun ensureTriggerToken(): String {
        var token = ""
        dataStore.edit { preferences ->
            val existing = preferences[Keys.TRIGGER_TOKEN]
                ?.takeIf { it.length == TRIGGER_TOKEN_LENGTH && it.all { char -> char.isHexDigit() } }
            token = existing ?: UUID.randomUUID().toString().replace("-", "")
            if (existing == null) {
                preferences[Keys.TRIGGER_TOKEN] = token
            }
        }
        return token
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun Preferences.toAppSettings(): AppSettings = AppSettings(
        baseUrl = this[Keys.BASE_URL] ?: AppSettings.DEFAULT_BASE_URL,
        apiKey = this[Keys.API_KEY] ?: "",
        model = this[Keys.MODEL] ?: AppSettings.DEFAULT_MODEL,
        thinkingDisabledByDefault = this[Keys.THINKING_DISABLED_BY_DEFAULT] ?: true,
        autoThinkingOnStuck = this[Keys.AUTO_THINKING_ON_STUCK] ?: true,
        visionFallback = this[Keys.VISION_FALLBACK] ?: true,
        bixbyCaptureEnabled = this[Keys.BIXBY_CAPTURE_ENABLED] ?: true,
        shizukuEnhanced = this[Keys.SHIZUKU_ENHANCED] ?: false,
        overlayEnabled = this[Keys.OVERLAY_ENABLED] ?: true,
        voiceNarrationEnabled = this[Keys.VOICE_NARRATION_ENABLED] ?: true,
        meetingDeviceTier = this[Keys.MEETING_DEVICE_TIER] ?: "",
        meetingAiBaseUrl = this[Keys.MEETING_AI_BASE_URL]
            ?: AppSettings.DEFAULT_MEETING_AI_BASE_URL,
        meetingAiApiKey = this[Keys.MEETING_AI_API_KEY]
            ?: AppSettings.DEFAULT_MEETING_AI_API_KEY,
        meetingAiModel = this[Keys.MEETING_AI_MODEL]
            ?: AppSettings.DEFAULT_MEETING_AI_MODEL,
        lastManualPrompt = this[Keys.LAST_MANUAL_PROMPT] ?: "",
        triggerToken = this[Keys.TRIGGER_TOKEN] ?: "",
    )

    private object Keys {
        val BASE_URL = stringPreferencesKey("base_url")
        val API_KEY = stringPreferencesKey("api_key")
        val MODEL = stringPreferencesKey("model")
        val THINKING_DISABLED_BY_DEFAULT = booleanPreferencesKey("thinking_disabled_by_default")
        val AUTO_THINKING_ON_STUCK = booleanPreferencesKey("auto_thinking_on_stuck")
        val VISION_FALLBACK = booleanPreferencesKey("vision_fallback")
        val BIXBY_CAPTURE_ENABLED = booleanPreferencesKey("bixby_capture_enabled")
        val SHIZUKU_ENHANCED = booleanPreferencesKey("shizuku_enhanced")
        val OVERLAY_ENABLED = booleanPreferencesKey("overlay_enabled")
        val VOICE_NARRATION_ENABLED = booleanPreferencesKey("voice_narration_enabled")
        val MEETING_DEVICE_TIER = stringPreferencesKey("meeting_device_tier")
        val MEETING_AI_BASE_URL = stringPreferencesKey("meeting_ai_base_url")
        val MEETING_AI_API_KEY = stringPreferencesKey("meeting_ai_api_key")
        val MEETING_AI_MODEL = stringPreferencesKey("meeting_ai_model")
        val LAST_MANUAL_PROMPT = stringPreferencesKey("last_manual_prompt")
        val TRIGGER_TOKEN = stringPreferencesKey("trigger_token")
    }

    private companion object {
        const val TRIGGER_TOKEN_LENGTH = 32
    }
}
