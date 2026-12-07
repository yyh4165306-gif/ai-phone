package com.yyh.aiphone.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aiphone.agent.ApiConfig
import com.yyh.aiphone.agent.ConnectionTestResult
import com.yyh.aiphone.agent.OpenAiClient
import com.yyh.aiphone.data.AppSettings
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.debug.CrashHandler
import com.yyh.aiphone.debug.DiagnosticsExporter
import com.yyh.aiphone.service.AccessibilityStatus
import com.yyh.aiphone.service.ShizukuManager
import com.yyh.aiphone.service.ShizukuStatus
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ConnectionUiState {
    data object Idle : ConnectionUiState
    data object Testing : ConnectionUiState
    data class Success(
        val model: String,
        val latencyMs: Long,
        val replyPreview: String,
    ) : ConnectionUiState

    data class Failure(val message: String) : ConnectionUiState
}

sealed interface ExportUiState {
    data object Idle : ExportUiState
    data object Working : ExportUiState
    data class Ready(val file: File) : ExportUiState
    data class Error(val message: String) : ExportUiState
}

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository = SettingsRepository(appContext)
    private val client = OpenAiClient(logger = { message -> AppLog.d("OpenAiClient", message) })

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private val _connectionState = MutableStateFlow<ConnectionUiState>(ConnectionUiState.Idle)
    val connectionState: StateFlow<ConnectionUiState> = _connectionState.asStateFlow()

    private val _exportState = MutableStateFlow<ExportUiState>(ExportUiState.Idle)
    val exportState: StateFlow<ExportUiState> = _exportState.asStateFlow()

    val shizukuStatus: StateFlow<ShizukuStatus> = ShizukuManager.status

    private val _accessibilityEnabled = MutableStateFlow(AccessibilityStatus.isEnabled(appContext))
    val accessibilityEnabled: StateFlow<Boolean> = _accessibilityEnabled.asStateFlow()

    private val _crashLogCount = MutableStateFlow(0)
    val crashLogCount: StateFlow<Int> = _crashLogCount.asStateFlow()

    private var apiSaveJob: Job? = null
    private var promptSaveJob: Job? = null

    init {
        viewModelScope.launch {
            repository.settings
                .catch { error ->
                    AppLog.e("Settings", "读取设置失败，使用默认值: ${error.message}", error)
                    emit(AppSettings())
                }
                .collect { stored ->
                    _settings.value = stored
                    _settingsLoaded.value = true
                }
        }
        refreshSystemStatus()
    }

    fun refreshSystemStatus() {
        ShizukuManager.refresh(appContext)
        _accessibilityEnabled.value = AccessibilityStatus.isEnabled(appContext)
        viewModelScope.launch(Dispatchers.IO) {
            _crashLogCount.value = CrashHandler.listCrashLogs(appContext).size
        }
    }

    fun scheduleApiConfigSave(baseUrl: String, apiKey: String, model: String) {
        apiSaveJob?.cancel()
        apiSaveJob = viewModelScope.launch {
            delay(API_SAVE_DEBOUNCE_MS)
            runCatching { repository.saveApiConfig(baseUrl, apiKey, model) }
                .onFailure { AppLog.e("Settings", "保存 API 配置失败: ${it.message}", it) }
        }
    }

    fun onManualPromptChanged(prompt: String) {
        promptSaveJob?.cancel()
        promptSaveJob = viewModelScope.launch {
            delay(PROMPT_SAVE_DEBOUNCE_MS)
            runCatching { repository.setLastManualPrompt(prompt) }
                .onFailure { AppLog.e("Settings", "保存测试指令失败: ${it.message}", it) }
        }
    }

    fun saveManualPromptNow(prompt: String) {
        promptSaveJob?.cancel()
        persist { repository.setLastManualPrompt(prompt) }
    }

    fun testConnection(baseUrl: String, apiKey: String, model: String) {
        if (_connectionState.value is ConnectionUiState.Testing) return
        apiSaveJob?.cancel()
        viewModelScope.launch {
            runCatching { repository.saveApiConfig(baseUrl, apiKey, model) }
                .onFailure { AppLog.w("Settings", "测试前保存配置失败: ${it.message}") }

            _connectionState.value = ConnectionUiState.Testing
            val result = client.testConnection(
                ApiConfig(
                    baseUrl = baseUrl.trim(),
                    apiKey = apiKey,
                    model = model.trim(),
                ),
            )
            _connectionState.value = when (result) {
                is ConnectionTestResult.Success -> {
                    AppLog.i(
                        "OpenAiClient",
                        "连接测试成功: model=${result.model} latency=${result.latencyMs}ms",
                    )
                    ConnectionUiState.Success(
                        model = result.model,
                        latencyMs = result.latencyMs,
                        replyPreview = result.replyPreview,
                    )
                }
                is ConnectionTestResult.Failure -> {
                    AppLog.w("OpenAiClient", "连接测试失败: ${result.message}")
                    ConnectionUiState.Failure(result.message)
                }
            }
        }
    }

    fun setThinkingDisabledByDefault(enabled: Boolean) {
        persist { repository.setThinkingDisabledByDefault(enabled) }
    }

    fun setAutoThinkingOnStuck(enabled: Boolean) {
        persist { repository.setAutoThinkingOnStuck(enabled) }
    }

    fun setVisionFallback(enabled: Boolean) {
        persist { repository.setVisionFallback(enabled) }
    }

    fun setBixbyCaptureEnabled(enabled: Boolean) {
        persist { repository.setBixbyCaptureEnabled(enabled) }
    }

    fun exportDiagnostics() {
        if (_exportState.value is ExportUiState.Working) return
        _exportState.value = ExportUiState.Working
        viewModelScope.launch {
            try {
                val currentSettings = repository.settings.first()
                val shizuku = ShizukuManager.status.value
                val accessibility = AccessibilityStatus.isEnabled(appContext)
                val file = withContext(Dispatchers.IO) {
                    DiagnosticsExporter.build(appContext, currentSettings, shizuku, accessibility)
                }
                AppLog.i("Diagnostics", "诊断包已生成: ${file.name} (${file.length()} bytes)")
                _exportState.value = ExportUiState.Ready(file)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.e("Diagnostics", "导出诊断包失败: ${error.message}", error)
                _exportState.value = ExportUiState.Error(error.message ?: "导出失败")
            }
        }
    }

    fun consumeExport() {
        if (_exportState.value is ExportUiState.Ready || _exportState.value is ExportUiState.Error) {
            _exportState.value = ExportUiState.Idle
        }
    }

    fun clearLogs() {
        AppLog.clear()
    }

    fun requestShizukuPermission(): Boolean = ShizukuManager.requestPermission(appContext)

    fun openShizuku(): Boolean = ShizukuManager.openShizuku(appContext)

    fun openShizukuInstallPage() {
        ShizukuManager.openInstallPage(appContext)
    }

    fun openAccessibilitySettings() {
        AccessibilityStatus.openSettings(appContext)
    }

    private fun persist(action: suspend () -> Unit) {
        viewModelScope.launch {
            runCatching { action() }
                .onFailure { AppLog.e("Settings", "保存设置失败: ${it.message}", it) }
        }
    }

    private companion object {
        const val API_SAVE_DEBOUNCE_MS = 500L
        const val PROMPT_SAVE_DEBOUNCE_MS = 500L
    }
}
