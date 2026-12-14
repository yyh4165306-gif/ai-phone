package com.yyh.aiphone.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.agent.AgentUiState
import com.yyh.aiphone.agent.ApiConfig
import com.yyh.aiphone.agent.ConnectionTestResult
import com.yyh.aiphone.agent.OpenAiClient
import com.yyh.aiphone.asr.AsrCaptureActivity
import com.yyh.aiphone.asr.AsrModelPhase
import com.yyh.aiphone.asr.AsrModelStatus
import com.yyh.aiphone.asr.VoiceResult
import com.yyh.aiphone.asr.VoiceSource
import com.yyh.aiphone.asr.VoiceTriggerBus
import com.yyh.aiphone.data.AppSettings
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.debug.CrashHandler
import com.yyh.aiphone.debug.DiagnosticsExporter
import com.yyh.aiphone.service.AccessibilityScreenCapture
import com.yyh.aiphone.service.AccessibilityStatus
import com.yyh.aiphone.service.AdvancedProtectionHelper
import com.yyh.aiphone.service.ScreenshotResult
import com.yyh.aiphone.service.SelectToSpeakController
import com.yyh.aiphone.service.ServiceState
import com.yyh.aiphone.service.ShizukuHelper
import com.yyh.aiphone.service.ShizukuManager
import com.yyh.aiphone.service.ShizukuStatus
import com.yyh.aiphone.service.TriggerAccessibilityService
import com.yyh.aiphone.service.WechatCompatStatus
import com.yyh.aiphone.tts.TtsModelStatus
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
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

sealed interface ScreenshotUiState {
    data object Idle : ScreenshotUiState
    data object Working : ScreenshotUiState
    data class Ready(val file: File, val black: Boolean) : ScreenshotUiState
    data class Failure(val message: String) : ScreenshotUiState
}

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val app = application as AiPhoneApp
    private val repository = SettingsRepository(appContext)
    private val client = OpenAiClient(logger = { message -> AppLog.d("OpenAiClient", message) })

    /** App-scoped on-device ASR install state. Downloading only happens on explicit user action. */
    val asrStatus: StateFlow<AsrModelStatus> = app.asrModelManager.status

    /** App-scoped on-device neural TTS install state. */
    val ttsStatus: StateFlow<TtsModelStatus> = app.ttsModelManager.status

    private val _asrPermissionGranted = MutableStateFlow(hasAudioPermission())
    val asrPermissionGranted: StateFlow<Boolean> = _asrPermissionGranted.asStateFlow()

    private val _voiceTestText = MutableStateFlow("")
    val voiceTestText: StateFlow<String> = _voiceTestText.asStateFlow()

    private val _voiceTestError = MutableStateFlow<String?>(null)
    val voiceTestError: StateFlow<String?> = _voiceTestError.asStateFlow()

    private var pendingVoiceTestRequestId: String? = null

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val shizukuEnhanced: StateFlow<Boolean> = repository.shizukuEnhanced
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val overlayEnabled: StateFlow<Boolean> = repository.overlayEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val serviceState: StateFlow<ServiceState> = TriggerAccessibilityService.state

    val agentState: StateFlow<AgentUiState> = TriggerAccessibilityService.agentState

    val triggerToken: StateFlow<String> = repository.triggerToken
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val _treeSnapshot = MutableStateFlow<String?>(null)
    val treeSnapshot: StateFlow<String?> = _treeSnapshot.asStateFlow()

    private val _screenshotShareState =
        MutableStateFlow<ScreenshotUiState>(ScreenshotUiState.Idle)
    val screenshotShareState: StateFlow<ScreenshotUiState> = _screenshotShareState.asStateFlow()

    private val _repairMessage = MutableStateFlow<String?>(null)
    val repairMessage: StateFlow<String?> = _repairMessage.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private val _connectionState = MutableStateFlow<ConnectionUiState>(ConnectionUiState.Idle)
    val connectionState: StateFlow<ConnectionUiState> = _connectionState.asStateFlow()

    private val _exportState = MutableStateFlow<ExportUiState>(ExportUiState.Idle)
    val exportState: StateFlow<ExportUiState> = _exportState.asStateFlow()

    val shizukuStatus: StateFlow<ShizukuStatus> = ShizukuManager.status

    private val _accessibilityEnabled = MutableStateFlow(AccessibilityStatus.isEnabled(appContext))
    val accessibilityEnabled: StateFlow<Boolean> = _accessibilityEnabled.asStateFlow()

    private val _advancedProtection = MutableStateFlow<Boolean?>(null)
    val advancedProtection: StateFlow<Boolean?> = _advancedProtection.asStateFlow()

    private val _wechatCompatStatus =
        MutableStateFlow(SelectToSpeakController.status(appContext))
    val wechatCompatStatus: StateFlow<WechatCompatStatus> = _wechatCompatStatus.asStateFlow()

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
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repository.ensureTriggerToken() }
                .onFailure { AppLog.w("Trigger", "生成触发 token 失败: ${it.message}") }
        }
        viewModelScope.launch {
            VoiceTriggerBus.lastResult.collect { result ->
                val pending = pendingVoiceTestRequestId ?: return@collect
                val voiceResult = result ?: return@collect
                if (voiceResult.requestId != pending) return@collect
                pendingVoiceTestRequestId = null
                when (voiceResult) {
                    is VoiceResult.Execute -> {
                        _voiceTestError.value = null
                        _voiceTestText.value = voiceResult.text
                    }

                    is VoiceResult.Cancelled -> {
                        _voiceTestError.value = "语音输入已取消"
                    }

                    is VoiceResult.Error -> {
                        _voiceTestError.value = voiceResult.error.message
                    }
                }
            }
        }
        refreshSystemStatus()
    }

    fun refreshSystemStatus() {
        ShizukuManager.refresh(appContext)
        _accessibilityEnabled.value = AccessibilityStatus.isEnabled(appContext)
        _advancedProtection.value = AdvancedProtectionHelper.isEnabled(appContext)
        _wechatCompatStatus.value = SelectToSpeakController.status(appContext)
        refreshAsrPermission()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.asrModelManager.refresh() }
                .onFailure { AppLog.w("AsrModel", "刷新语音模型状态失败: ${it.message}") }
            runCatching { app.ttsModelManager.refresh() }
                .onFailure { AppLog.w("TtsModel", "刷新 TTS 模型状态失败: ${it.message}") }
            _crashLogCount.value = CrashHandler.listCrashLogs(appContext).size
        }
    }

    fun refreshAsrPermission() {
        _asrPermissionGranted.value = hasAudioPermission()
    }

    private fun hasAudioPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun downloadAsrModel() {
        val phase = app.asrModelManager.status.value.phase
        if (phase == AsrModelPhase.DOWNLOADING ||
            phase == AsrModelPhase.VERIFYING ||
            phase == AsrModelPhase.EXTRACTING
        ) {
            return
        }
        viewModelScope.launch {
            try {
                app.asrModelManager.download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e("AsrModel", "下载语音模型失败: ${error.message}", error)
            }
        }
    }

    fun cancelAsrDownload() {
        app.asrModelManager.cancel()
    }

    fun deleteAsrModel() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.asrModelManager.delete() }
                .onFailure { AppLog.e("AsrModel", "删除语音模型失败: ${it.message}", it) }
        }
    }

    fun verifyAsrModel() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.asrModelManager.verify() }
                .onFailure { AppLog.e("AsrModel", "校验语音模型失败: ${it.message}", it) }
        }
    }

    fun downloadTtsModel() {
        if (app.ttsModelManager.status.value.isBusy) return
        viewModelScope.launch {
            try {
                app.ttsModelManager.download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e("TtsModel", "下载 TTS 模型失败: ${error.message}", error)
            }
        }
    }

    fun cancelTtsDownload() {
        app.ttsModelManager.cancel()
    }

    fun deleteTtsModel() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.ttsModelManager.delete() }
                .onFailure { AppLog.e("TtsModel", "删除 TTS 模型失败: ${it.message}", it) }
        }
    }

    fun verifyTtsModel() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.ttsModelManager.verify() }
                .onFailure { AppLog.e("TtsModel", "校验 TTS 模型失败: ${it.message}", it) }
        }
    }

    fun setVoiceNarrationEnabled(enabled: Boolean) {
        persist { repository.setVoiceNarrationEnabled(enabled) }
    }

    /** User-initiated preview. Only plays when the on-device model is installed and ready. */
    fun previewTts() {
        viewModelScope.launch {
            val ready = withContext(Dispatchers.IO) {
                app.ttsModelManager.refresh()
                app.ttsModelManager.isReady()
            }
            if (!ready) {
                _repairMessage.value = "语音模型未就绪，请先下载模型"
                return@launch
            }
            app.neuralTts.speak("你好，我是 AI 手机助手")
        }
    }

    /**
     * Opens [AsrCaptureActivity] exactly like the Bixby path does, but with the MANUAL source.
     * The recognized text is delivered through [voiceTestText]; no agent is started.
     */
    fun startVoiceTest() {
        refreshAsrPermission()
        if (!_asrPermissionGranted.value) {
            _voiceTestError.value = "需要麦克风权限，请先授权"
            return
        }
        app.asrModelManager.refresh()
        if (!app.asrModelManager.isReady()) {
            _voiceTestError.value = "语音模型未就绪，请先下载模型"
            return
        }
        if (pendingVoiceTestRequestId != null) {
            _voiceTestError.value = "语音输入正在进行"
            return
        }

        _voiceTestError.value = null
        val requestId = VoiceTriggerBus.newRequest(VoiceSource.MANUAL)
        pendingVoiceTestRequestId = requestId
        runCatching {
            AsrCaptureActivity.start(appContext, requestId, VoiceSource.MANUAL)
        }.onFailure { error ->
            AppLog.w("AsrCapture", "启动语音测试失败: ${error.message}")
            pendingVoiceTestRequestId = null
            VoiceTriggerBus.cancelRequest(requestId)
            _voiceTestError.value = "无法启动语音输入：${error.message ?: "未知错误"}"
        }
    }

    fun consumeVoiceTestText() {
        _voiceTestText.value = ""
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

    fun setShizukuEnhanced(enabled: Boolean) {
        persist { repository.setShizukuEnhanced(enabled) }
    }

    fun setOverlayEnabled(enabled: Boolean) {
        // Apply immediately: off removes the overlay; on only grants permission and does not show.
        TriggerAccessibilityService.current()?.setOverlayEnabled(enabled)
        persist { repository.setOverlayEnabled(enabled) }
    }

    fun activateOverlay() {
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            _repairMessage.value = "请先开启无障碍服务"
            return
        }
        _repairMessage.value = if (service.activateOverlay()) {
            "悬浮球已加载，120 秒无操作自动收起"
        } else {
            "请先开启无障碍服务"
        }
    }

    /**
     * Starts the agent from the manual-test card / debug UI. Returns false and surfaces a snackbar
     * message when the service is disconnected, the prompt is empty, or a task is already running.
     */
    fun runAgent(goal: String): Boolean {
        val prompt = goal.trim()
        if (prompt.isEmpty()) {
            _repairMessage.value = "请先输入测试指令"
            return false
        }
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            _repairMessage.value = if (AccessibilityStatus.isEnabled(appContext)) {
                "无障碍服务已启用，正在连接，请稍后重试"
            } else {
                "无障碍服务未连接：请先在系统设置中开启 AI Phone 无障碍服务"
            }
            return false
        }

        // The manual-test card lives inside AI Phone. Start from the launcher so the agent's
        // own-app guard does not abort before it can open the target app.
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val leftSettings = runCatching { appContext.startActivity(home) }.isSuccess
        viewModelScope.launch {
            if (leftSettings) {
                val deadline = SystemClock.elapsedRealtime() + SELF_FOREGROUND_WAIT_MS
                while (SystemClock.elapsedRealtime() < deadline && service.isOwnAppForeground()) {
                    delay(100)
                }
            }
            if (!service.startAgent(prompt)) {
                _repairMessage.value = "任务已在运行，或无障碍服务未就绪"
            }
        }
        saveManualPromptNow(prompt)
        return true
    }

    fun pauseAgent() {
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            _repairMessage.value = "无障碍服务未连接"
            return
        }
        service.pauseAgent()
    }

    fun resumeAgent() {
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            _repairMessage.value = "无障碍服务未连接"
            return
        }
        service.resumeAgent()
    }

    fun stopAgent() {
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            _repairMessage.value = "无障碍服务未连接"
            return
        }
        service.stopAgent()
    }

    /** Manual candidate choice from the settings screen (same entry as overlay badges/voice). */
    fun chooseAgentCandidate(number: Int) {
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            _repairMessage.value = "无障碍服务未连接"
            return
        }
        service.chooseCandidate(number)
    }

    fun toggleAgentPause() = pauseAgent()

    fun toggleAgentResume() = resumeAgent()

    fun toggleAgentStop() = stopAgent()

    fun captureTree() {

        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            _treeSnapshot.value = "无障碍服务未连接：请先在系统设置中开启 AI Phone 无障碍服务。"
            return
        }
        viewModelScope.launch {
            try {
                val snapshot = service.captureSnapshot()
                val text = snapshot
                    ?.takeIf { it.nodes.isNotEmpty() }
                    ?.formatForPrompt()
                    ?: emptyTreeMessage()
                _treeSnapshot.value = text
                AppLog.i("Snapshot", "抓取当前界面:\n${text.take(2000)}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.w("Snapshot", "抓取当前界面失败: ${error.message}")
                _treeSnapshot.value = "抓取失败：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    fun consumeTreeSnapshot() {
        _treeSnapshot.value = null
    }

    fun captureScreenshot() {
        if (_screenshotShareState.value is ScreenshotUiState.Working) return
        _screenshotShareState.value = ScreenshotUiState.Working
        viewModelScope.launch {
            try {
                val useShizuku = shizukuEnhanced.value && ShizukuHelper.isReady()
                val result = if (useShizuku) {
                    val shizukuResult = captureScreenshotViaShizuku()
                    if (shizukuResult is ScreenshotUiState.Failure) {
                        AppLog.w(
                            "Screenshot",
                            "Shizuku 截屏失败，回退无障碍截屏: ${shizukuResult.message}",
                        )
                        captureScreenshotViaAccessibility()
                    } else {
                        shizukuResult
                    }
                } else {
                    captureScreenshotViaAccessibility()
                }
                _screenshotShareState.value = result
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.e("Screenshot", "截屏失败: ${error.message}", error)
                _screenshotShareState.value =
                    ScreenshotUiState.Failure(error.message ?: "截屏失败")
            }
        }
    }

    fun consumeScreenshotShare() {
        if (_screenshotShareState.value is ScreenshotUiState.Ready ||
            _screenshotShareState.value is ScreenshotUiState.Failure
        ) {
            _screenshotShareState.value = ScreenshotUiState.Idle
        }
    }

    fun repairAccessibility() {
        if (!shizukuEnhanced.value) {
            _repairMessage.value = "请先开启 Shizuku 增强"
            return
        }
        viewModelScope.launch {
            val ok = ShizukuHelper.enableAccessibilityService(appContext)
            _repairMessage.value = if (ok) {
                "已通过 Shizuku 修复无障碍服务"
            } else {
                "修复失败：请确认 Shizuku 已运行、已授权且无障碍服务存在"
            }
            refreshSystemStatus()
        }
    }

    /** One-time grant for WeChat compatibility; Shizuku runs the same command as adb. */
    fun grantWechatCompatPermission() {
        viewModelScope.launch {
            val granted = SelectToSpeakController.grantControlViaShizuku(appContext)
            _repairMessage.value = if (granted) {
                "已授予 WRITE_SECURE_SETTINGS，微信兼容已就绪"
            } else {
                "授权失败：请确认 Shizuku 已运行并授权，或改用 adb 授权"
            }
            refreshSystemStatus()
        }
    }

    private fun emptyTreeMessage(): String {
        val prefix = when (_wechatCompatStatus.value) {
            WechatCompatStatus.NEED_PERMISSION ->
                "微信兼容需要一次性授权 WRITE_SECURE_SETTINGS（可用 Shizuku 或 adb）。"
            WechatCompatStatus.NOT_INSTALLED ->
                "系统未安装随选朗读，将使用视觉兜底。"
            WechatCompatStatus.READY, WechatCompatStatus.ENABLED ->
                "SST 自动切换失败，已尝试视觉兜底。"
        }
        return "未能读取当前界面：无障碍树为空。$prefix"
    }

    fun consumeRepairMessage() {
        _repairMessage.value = null
    }

    fun resetIdleCounter() {
        val service = TriggerAccessibilityService.current()
        if (service == null) {
            _repairMessage.value = "无障碍服务未连接：请先在系统设置中开启 AI Phone 无障碍服务。"
            return
        }
        service.resetIdleCounter()
    }

    fun exportDiagnostics() {
        if (_exportState.value is ExportUiState.Working) return
        _exportState.value = ExportUiState.Working
        viewModelScope.launch {
            try {
                val currentSettings = repository.settings.first()
                val shizuku = ShizukuManager.status.value
                val accessibility = AccessibilityStatus.isEnabled(appContext)
                val serviceState = TriggerAccessibilityService.state.value
                val file = withContext(Dispatchers.IO) {
                    DiagnosticsExporter.build(
                        appContext,
                        currentSettings,
                        shizuku,
                        accessibility,
                        serviceState,
                    )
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
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(intent) }
            .onFailure {
                AppLog.w("Settings", "打开无障碍设置失败: ${it.message}")
                _repairMessage.value = "无法打开无障碍设置，请手动进入系统设置 → 无障碍"
            }
    }

    /** Opens the system security page where Android 17's advanced protection toggle lives. */
    fun openAdvancedProtectionSettings() {
        val intent = Intent(Settings.ACTION_SECURITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(intent) }
            .onFailure {
                AppLog.w("Settings", "打开安全设置失败: ${it.message}")
                _repairMessage.value = "无法打开系统安全设置，请手动进入设置 → 安全与隐私"
            }
    }

    private suspend fun captureScreenshotViaShizuku(): ScreenshotUiState {
        val jpeg = ShizukuHelper.screenshotJpeg(maxWidth = 720, quality = 70)
            ?: return ScreenshotUiState.Failure(
                "Shizuku 截屏失败：请确认 Shizuku 已运行并授权，或关闭“Shizuku 增强”改用无障碍截屏。",
            )
        val decoded = withContext(Dispatchers.IO) {
            val bitmap = runCatching {
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            }.getOrNull() ?: return@withContext null
            try {
                Triple(bitmap.width, bitmap.height, AccessibilityScreenCapture.isBlackFrame(bitmap))
            } finally {
                runCatching { bitmap.recycle() }
            }
        } ?: return ScreenshotUiState.Failure("Shizuku 返回的截屏数据无法解析")

        return saveScreenshot(
            ScreenshotResult.Success(
                jpeg = jpeg,
                width = decoded.first,
                height = decoded.second,
                black = decoded.third,
            ),
        )
    }

    private suspend fun captureScreenshotViaAccessibility(): ScreenshotUiState {
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            return ScreenshotUiState.Failure(
                "无障碍服务未连接：请先在系统设置中开启 AI Phone 无障碍服务。",
            )
        }
        return when (val result = service.captureScreenshot(maxWidth = 720, quality = 70)) {
            is ScreenshotResult.Success -> saveScreenshot(result)
            is ScreenshotResult.Failure -> ScreenshotUiState.Failure(result.message)
        }
    }

    private suspend fun saveScreenshot(result: ScreenshotResult.Success): ScreenshotUiState {
        val file = withContext(Dispatchers.IO) {
            AccessibilityScreenCapture.saveToCache(appContext, result)
        } ?: return ScreenshotUiState.Failure("截屏已获取，但保存到缓存失败")

        AppLog.i(
            "Screenshot",
            "截屏已保存: ${file.name} (${result.width}x${result.height}, black=${result.black})",
        )
        return ScreenshotUiState.Ready(file, result.black)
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
        const val SELF_FOREGROUND_WAIT_MS = 2_500L
    }
}
