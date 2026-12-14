package com.yyh.aiphone.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yyh.aiphone.BuildConfig
import com.yyh.aiphone.agent.AgentStatus
import com.yyh.aiphone.asr.AsrModelCatalog
import com.yyh.aiphone.asr.AsrModelPhase
import com.yyh.aiphone.data.AppSettings
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.service.RunMode
import com.yyh.aiphone.service.ShizukuStatus
import com.yyh.aiphone.service.TriggerAccessibilityService
import com.yyh.aiphone.service.WechatCompatStatus
import com.yyh.aiphone.tts.TtsModelCatalog
import com.yyh.aiphone.tts.TtsModelPhase
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val settingsLoaded by viewModel.settingsLoaded.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val exportState by viewModel.exportState.collectAsStateWithLifecycle()
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val accessibilityEnabled by viewModel.accessibilityEnabled.collectAsStateWithLifecycle()
    val advancedProtection by viewModel.advancedProtection.collectAsStateWithLifecycle()
    val wechatCompatStatus by viewModel.wechatCompatStatus.collectAsStateWithLifecycle()
    val crashLogCount by viewModel.crashLogCount.collectAsStateWithLifecycle()
    val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()
    val shizukuEnhanced by viewModel.shizukuEnhanced.collectAsStateWithLifecycle()
    val overlayEnabled by viewModel.overlayEnabled.collectAsStateWithLifecycle()
    val treeSnapshot by viewModel.treeSnapshot.collectAsStateWithLifecycle()
    val screenshotState by viewModel.screenshotShareState.collectAsStateWithLifecycle()
    val repairMessage by viewModel.repairMessage.collectAsStateWithLifecycle()
    val agentState by viewModel.agentState.collectAsStateWithLifecycle()
    val triggerToken by viewModel.triggerToken.collectAsStateWithLifecycle()
    val asrStatus by viewModel.asrStatus.collectAsStateWithLifecycle()
    val ttsStatus by viewModel.ttsStatus.collectAsStateWithLifecycle()
    val asrPermissionGranted by viewModel.asrPermissionGranted.collectAsStateWithLifecycle()
    val voiceTestText by viewModel.voiceTestText.collectAsStateWithLifecycle()
    val voiceTestError by viewModel.voiceTestError.collectAsStateWithLifecycle()

    val scope = rememberCoroutineScope()
    val clipboard = remember(context) {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }

    var baseUrl by rememberSaveable { mutableStateOf(AppSettings.DEFAULT_BASE_URL) }
    var apiKey by rememberSaveable { mutableStateOf("") }
    var model by rememberSaveable { mutableStateOf(AppSettings.DEFAULT_MODEL) }
    var lastPrompt by rememberSaveable { mutableStateOf("") }
    var showApiKey by rememberSaveable { mutableStateOf(false) }
    var fieldsInitialized by rememberSaveable { mutableStateOf(false) }
    var apiFieldsTouched by rememberSaveable { mutableStateOf(false) }
    var asrPermissionDeniedOnce by rememberSaveable { mutableStateOf(false) }

    val asrPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refreshAsrPermission()
        if (!granted) asrPermissionDeniedOnce = true
    }

    LaunchedEffect(settingsLoaded, settings) {
        if (settingsLoaded && !fieldsInitialized && !apiFieldsTouched) {
            baseUrl = settings.baseUrl
            apiKey = settings.apiKey
            model = settings.model
            lastPrompt = settings.lastManualPrompt
            fieldsInitialized = true
        }
    }

    // Fill the manual-test box with the latest on-device recognition result. Consuming the value
    // (setting it to "") lets the same phrase trigger the effect again next time.
    LaunchedEffect(voiceTestText) {
        val recognized = voiceTestText
        if (recognized.isBlank()) return@LaunchedEffect
        lastPrompt = recognized
        viewModel.onManualPromptChanged(recognized)
        viewModel.consumeVoiceTestText()
    }

    // Never let a restored TextField keep focus/IME after returning to this screen: it swallows
    // scroll gestures and can leave the keyboard open over the settings page.
    LaunchedEffect(Unit) {
        focusManager.clearFocus(force = true)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        focusManager.clearFocus(force = true)
        viewModel.refreshSystemStatus()
        viewModel.refreshAsrPermission()
    }

    LaunchedEffect(repairMessage) {
        val message = repairMessage ?: return@LaunchedEffect
        viewModel.consumeRepairMessage()
        snackbarHostState.showSnackbar(message)
    }

    val successColor = if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)
    val warningColor = if (isSystemInDarkTheme()) Color(0xFFFFB74D) else Color(0xFFE65100)
    val dangerColor = MaterialTheme.colorScheme.error

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) {
                    Text("← 返回功能中心")
                }
            }

            HeaderCard()

            SectionCard(title = "API 配置") {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { value ->
                        baseUrl = value
                        apiFieldsTouched = true
                        viewModel.scheduleApiConfigSave(value, apiKey, model)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Base URL") },
                    supportingText = {
                        if (baseUrl.trim().startsWith("http://", ignoreCase = true)) {
                            Text(
                                text = "警告：HTTP 明文传输会暴露 API Key，建议改用 HTTPS。",
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            Text("OpenAI 兼容接口地址，默认 DeepSeek")
                        }
                    },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { value ->
                        apiKey = value
                        apiFieldsTouched = true
                        viewModel.scheduleApiConfigSave(baseUrl, value, model)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = if (showApiKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        TextButton(onClick = { showApiKey = !showApiKey }) {
                            Text(if (showApiKey) "隐藏" else "显示")
                        }
                    },
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { value ->
                        model = value
                        apiFieldsTouched = true
                        viewModel.scheduleApiConfigSave(baseUrl, apiKey, value)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Model Name") },
                    supportingText = { Text("例如 deepseek-flash") },
                    singleLine = true,
                )

                Button(
                    onClick = { viewModel.testConnection(baseUrl, apiKey, model) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = connectionState !is ConnectionUiState.Testing,
                ) {
                    if (connectionState is ConnectionUiState.Testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("正在测试…")
                    } else {
                        Text("测试连接")
                    }
                }

                when (val state = connectionState) {
                    is ConnectionUiState.Success -> {
                        Text(
                            text = "连接成功 · ${state.model} · ${state.latencyMs} ms",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = successColor,
                        )
                        if (state.replyPreview.isNotBlank()) {
                            Text(
                                text = "回复预览：${state.replyPreview}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is ConnectionUiState.Failure -> {
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    else -> Unit
                }
            }

            SectionCard(title = "模型策略") {
                SwitchRow(
                    title = "默认关闭思考模式",
                    description = "降低延迟和输出 Token 费用，优先命中前缀缓存。",
                    checked = settings.thinkingDisabledByDefault,
                    onCheckedChange = viewModel::setThinkingDisabledByDefault,
                )
                HorizontalDivider()
                SwitchRow(
                    title = "卡死自动开启思考破局",
                    description = "连续 2 步页面无变化时，单次开启思考模式。",
                    checked = settings.autoThinkingOnStuck,
                    onCheckedChange = viewModel::setAutoThinkingOnStuck,
                )
                HorizontalDivider()
                SwitchRow(
                    title = "视觉截图兜底",
                    description = "空树、动作失败或界面连续无变化时，用系统无障碍截屏并发送给支持图片的模型；无需 Shizuku，单任务最多 4 次，仅在执行/抓取时发生。",
                    checked = settings.visionFallback,
                    onCheckedChange = viewModel::setVisionFallback,
                )
                if (settings.baseUrl.isBlank() || settings.apiKey.isBlank() || settings.model.isBlank()) {
                    Text(
                        text = "视觉兜底需要模型支持图片输入（deepseek-flash 已实测支持）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard(title = "语音识别（端侧）") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(
                                if (asrPermissionGranted) successColor else dangerColor,
                                CircleShape,
                            ),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "麦克风权限",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = if (asrPermissionGranted) "已授权" else "未授权",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (asrPermissionGranted) successColor else dangerColor,
                        )
                    }
                    TextButton(
                        onClick = {
                            asrPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                    ) {
                        Text(if (asrPermissionGranted) "重新检查" else "授权麦克风")
                    }
                }
                if (!asrPermissionGranted && asrPermissionDeniedOnce) {
                    Text(
                        text = "权限已被拒绝。若系统不再弹窗，请到应用设置手动开启「麦克风」权限。",
                        style = MaterialTheme.typography.bodySmall,
                        color = warningColor,
                    )
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(intent) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("去应用设置")
                    }
                }
                HorizontalDivider()

                val asrPhase = asrStatus.phase
                val asrBusy = asrPhase == AsrModelPhase.DOWNLOADING ||
                    asrPhase == AsrModelPhase.VERIFYING ||
                    asrPhase == AsrModelPhase.EXTRACTING
                val asrStatusText = when (asrPhase) {
                    AsrModelPhase.NOT_DOWNLOADED -> "未下载"
                    AsrModelPhase.DOWNLOADING ->
                        "下载中 ${(asrStatus.progress * 100).toInt()}%"
                    AsrModelPhase.VERIFYING -> "校验中…"
                    AsrModelPhase.EXTRACTING ->
                        if (asrStatus.progress < 0.5f) {
                            "解压中…"
                        } else {
                            "安装中…"
                        }
                    AsrModelPhase.READY ->
                        "已就绪 · ${formatSize(asrStatus.installedBytes)}"
                    AsrModelPhase.ERROR -> asrStatus.message ?: "出错"
                }
                val asrStatusColor = when (asrPhase) {
                    AsrModelPhase.READY -> successColor
                    AsrModelPhase.ERROR -> dangerColor
                    AsrModelPhase.NOT_DOWNLOADED -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> warningColor
                }
                Text(
                    text = "端侧语音模型：$asrStatusText",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = asrStatusColor,
                )
                if (asrBusy) {
                    LinearProgressIndicator(
                        progress = { asrStatus.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (asrPhase == AsrModelPhase.ERROR && asrStatus.message != null) {
                    Text(
                        text = asrStatus.message.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = dangerColor,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = viewModel::downloadAsrModel,
                        modifier = Modifier.weight(1f),
                        enabled = !asrBusy && asrPhase != AsrModelPhase.READY,
                    ) {
                        Text("下载模型（约 62MB）")
                    }
                    OutlinedButton(
                        onClick = viewModel::cancelAsrDownload,
                        modifier = Modifier.weight(1f),
                        enabled = asrBusy,
                    ) {
                        Text("取消")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = viewModel::verifyAsrModel,
                        modifier = Modifier.weight(1f),
                        enabled = !asrBusy &&
                            (asrPhase == AsrModelPhase.READY ||
                                asrStatus.installedBytes > 0L),
                    ) {
                        Text("重新校验")
                    }
                    OutlinedButton(
                        onClick = viewModel::deleteAsrModel,
                        modifier = Modifier.weight(1f),
                        enabled = !asrBusy &&
                            (asrPhase == AsrModelPhase.READY ||
                                asrStatus.installedBytes > 0L ||
                                asrPhase == AsrModelPhase.ERROR),
                    ) {
                        Text("删除")
                    }
                }
                Text(
                    text = "仅在点击「下载模型」时联网，平时不下载、不更新。压缩包约 62MB，" +
                        "解压后约 76MB，保存在应用私有目录，可随时删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "来源：${AsrModelCatalog.default.displayName} · " +
                        "k2-fsa/sherpa-onnx GitHub Releases。${AsrModelCatalog.default.license}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                if (voiceTestError != null) {
                    Text(
                        text = voiceTestError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = dangerColor,
                    )
                }
                OutlinedButton(
                    onClick = viewModel::startVoiceTest,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = asrPermissionGranted && asrStatus.isReady,
                ) {
                    Text("语音输入测试")
                }
                Text(
                    text = "点击后由语音界面播报“请说”，识别结果会填入下方手动测试输入框；" +
                        "不会自动启动 Agent。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!asrPermissionGranted || !asrStatus.isReady) {
                    Text(
                        text = "需授权麦克风并下载语音模型后才能测试。",
                        style = MaterialTheme.typography.bodySmall,
                        color = warningColor,
                    )
                }
                TextButton(
                    onClick = {
                        val recent = AppLog.entries.value
                            .filter { it.tag in VOICE_LOG_TAGS }
                            .takeLast(300)
                        if (recent.isEmpty()) {
                            scope.launch {
                                snackbarHostState.showSnackbar("暂无语音日志")
                            }
                        } else {
                            val text = recent.joinToString(separator = "\n") {
                                AppLog.formatEntry(it)
                            }
                            clipboard.setPrimaryClip(
                                ClipData.newPlainText("AI Phone 语音日志", text),
                            )
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    "已复制 ${recent.size} 条语音日志",
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("复制语音日志")
                }
            }

            SectionCard(title = "执行语音播报（端侧神经 TTS）") {
                val ttsPhase = ttsStatus.phase
                val ttsBusy = ttsStatus.isBusy
                val ttsStatusText = when (ttsPhase) {
                    TtsModelPhase.NOT_DOWNLOADED -> "未下载"
                    TtsModelPhase.DOWNLOADING ->
                        "下载中 ${(ttsStatus.progress * 100).toInt()}%" +
                            "（${formatSize(ttsStatus.downloadedBytes)} / " +
                            "${formatSize(ttsStatus.totalBytes)}）"
                    TtsModelPhase.VERIFYING -> "校验中…"
                    TtsModelPhase.EXTRACTING ->
                        if (ttsStatus.progress < 0.6f) "解压中…" else "安装中…"
                    TtsModelPhase.READY ->
                        "已就绪 · ${formatSize(ttsStatus.installedBytes)}"
                    TtsModelPhase.ERROR -> ttsStatus.message ?: "出错"
                }
                val ttsStatusColor = when (ttsPhase) {
                    TtsModelPhase.READY -> successColor
                    TtsModelPhase.ERROR -> dangerColor
                    TtsModelPhase.NOT_DOWNLOADED -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> warningColor
                }
                Text(
                    text = "端侧语音模型：$ttsStatusText",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = ttsStatusColor,
                )
                if (ttsBusy) {
                    LinearProgressIndicator(
                        progress = { ttsStatus.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (ttsPhase == TtsModelPhase.ERROR && ttsStatus.message != null) {
                    Text(
                        text = ttsStatus.message.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = dangerColor,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = viewModel::downloadTtsModel,
                        modifier = Modifier.weight(1f),
                        enabled = !ttsBusy && !ttsStatus.isReady,
                    ) {
                        Text("下载模型（约 123MB）")
                    }
                    OutlinedButton(
                        onClick = viewModel::cancelTtsDownload,
                        modifier = Modifier.weight(1f),
                        enabled = ttsBusy,
                    ) {
                        Text("取消")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = viewModel::verifyTtsModel,
                        modifier = Modifier.weight(1f),
                        enabled = !ttsBusy &&
                            (ttsStatus.isReady || ttsStatus.installedBytes > 0L),
                    ) {
                        Text("重新校验")
                    }
                    OutlinedButton(
                        onClick = viewModel::deleteTtsModel,
                        modifier = Modifier.weight(1f),
                        enabled = !ttsBusy &&
                            (ttsStatus.isReady ||
                                ttsStatus.installedBytes > 0L ||
                                ttsPhase == TtsModelPhase.ERROR),
                    ) {
                        Text("删除")
                    }
                }
                Text(
                    text = "仅在点击「下载模型」时联网，平时不下载、不更新。声学包与声码器合计约 " +
                        "123MB，解压后约 130MB，保存在应用私有目录，可随时删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "来源：${TtsModelCatalog.default.displayName} · " +
                        "${TtsModelCatalog.default.source}。" +
                        TtsModelCatalog.default.license,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                SwitchRow(
                    title = "执行过程语音播报",
                    description = "仅当模型就绪时，用端侧神经 TTS 播报每一步动作；输入内容不播报。" +
                        "安全确认与错误提示仍使用系统 TTS。",
                    checked = settings.voiceNarrationEnabled,
                    onCheckedChange = viewModel::setVoiceNarrationEnabled,
                )
                OutlinedButton(
                    onClick = viewModel::previewTts,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = ttsStatus.isReady,
                ) {
                    Text("试听：你好，我是 AI 手机助手")
                }
                if (!ttsStatus.isReady) {
                    Text(
                        text = "模型就绪后才能用于步骤播报和试听；系统 TTS 仍负责安全提示。",
                        style = MaterialTheme.typography.bodySmall,
                        color = warningColor,
                    )
                }
            }

            SectionCard(title = "权限与状态") {
                val running = serviceState.mode == RunMode.RUNNING
                val accessibilityStatus = when {
                    running -> "运行中"
                    serviceState.connected -> "已连接 · 待机"
                    accessibilityEnabled -> "已启用 · 等待连接"
                    else -> "未开启"
                }
                val accessibilityDot = when {
                    running -> warningColor
                    serviceState.connected -> successColor
                    accessibilityEnabled -> warningColor
                    else -> dangerColor
                }
                StatusRow(
                    dotColor = accessibilityDot,
                    title = "无障碍服务",
                    status = accessibilityStatus,
                    actionText = if (accessibilityEnabled) "去设置" else "去开启",
                    onAction = viewModel::openAccessibilitySettings,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "待机事件 ${serviceState.idleEventCount} 次",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = viewModel::resetIdleCounter) {
                        Text("重置")
                    }
                }
                if (serviceState.lastEventPackage != null && serviceState.lastEventAtMillis > 0) {
                    Text(
                        text = "最近事件：${serviceState.lastEventPackage} · " +
                            AppLog.formatTime(serviceState.lastEventAtMillis, "HH:mm:ss"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Android 13+ 侧载安装后，如无障碍开关灰掉，请到「应用信息 → 允许受限设置」后再开启。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!serviceState.connected && accessibilityEnabled) {
                    Text(
                        text = "系统已启用无障碍服务，正在等待连接…",
                        style = MaterialTheme.typography.bodySmall,
                        color = warningColor,
                    )
                }
                HorizontalDivider()
                val advancedProtectionStatus = when (advancedProtection) {
                    true -> "开启"
                    false -> "关闭"
                    null -> "不可用"
                }
                val advancedProtectionColor = when (advancedProtection) {
                    true -> dangerColor
                    false -> successColor
                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(advancedProtectionColor, CircleShape),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "高级保护（Android 17+）",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = advancedProtectionStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = advancedProtectionColor,
                        )
                    }
                    if (advancedProtection == true) {
                        TextButton(onClick = viewModel::openAdvancedProtectionSettings) {
                            Text("去安全设置")
                        }
                    }
                }
                Text(
                    text = if (advancedProtection == true) {
                        "高级保护可能隐藏第三方 App 的无障碍内容（微信抓取为空时可优先关闭它）"
                    } else {
                        "Android 17 高级保护可能限制无障碍读取；如抓取为空请检查此项"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (advancedProtection == true) {
                        dangerColor
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                HorizontalDivider()
                val wechatStatusText = when (wechatCompatStatus) {
                    WechatCompatStatus.READY -> "自动（抓取时临时开启，结束恢复）"
                    WechatCompatStatus.NEED_PERMISSION ->
                        "需要一次性授权 WRITE_SECURE_SETTINGS（可用 Shizuku 或 adb）"
                    WechatCompatStatus.NOT_INSTALLED -> "系统未安装随选朗读，将使用视觉兜底"
                    WechatCompatStatus.ENABLED -> "已开启（临时开启会在结束恢复；手动开启保持）"
                }
                val wechatStatusColor = when (wechatCompatStatus) {
                    WechatCompatStatus.READY, WechatCompatStatus.ENABLED -> successColor
                    WechatCompatStatus.NEED_PERMISSION -> warningColor
                    WechatCompatStatus.NOT_INSTALLED -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(wechatStatusColor, CircleShape),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "微信兼容（自动随选朗读）",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = wechatStatusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = wechatStatusColor,
                        )
                    }
                    if (wechatCompatStatus == WechatCompatStatus.NEED_PERMISSION &&
                        shizukuStatus == ShizukuStatus.READY
                    ) {
                        TextButton(onClick = viewModel::grantWechatCompatPermission) {
                            Text("用 Shizuku 授权")
                        }
                    }
                }
                Text(
                    text = "平时保持关闭；仅抓取微信且界面树为空时临时开启系统随选朗读，" +
                        "抓完或任务结束立即恢复原无障碍列表。不使用第三方 App，不常驻、不发通知。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                SwitchRow(
                    title = "悬浮球（按需加载）",
                    description = "平时不创建悬浮窗；下拉快捷设置点「AI 悬浮球」或下方按钮才加载，120 秒无操作自动收起。",
                    checked = overlayEnabled,
                    onCheckedChange = viewModel::setOverlayEnabled,
                )
                OutlinedButton(
                    onClick = viewModel::activateOverlay,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("立即显示悬浮球")
                }
                Text(
                    text = "添加磁贴：下拉快捷设置 → 编辑 → 添加「AI 悬浮球」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                val shizukuActionLabel = when (shizukuStatus) {
                    ShizukuStatus.READY -> "刷新"
                    ShizukuStatus.NOT_AUTHORIZED -> "授权"
                    ShizukuStatus.NOT_RUNNING -> "打开 Shizuku"
                    ShizukuStatus.NOT_INSTALLED -> "去安装"
                }
                StatusRow(
                    dotColor = when (shizukuStatus) {
                        ShizukuStatus.READY -> successColor
                        ShizukuStatus.NOT_AUTHORIZED, ShizukuStatus.NOT_RUNNING -> warningColor
                        ShizukuStatus.NOT_INSTALLED -> dangerColor
                    },
                    title = "Shizuku",
                    status = shizukuStatus.label,
                    actionText = shizukuActionLabel,
                    onAction = {
                        when (shizukuStatus) {
                            ShizukuStatus.READY -> viewModel.refreshSystemStatus()
                            ShizukuStatus.NOT_AUTHORIZED -> {
                                val started = viewModel.requestShizukuPermission()
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (started) {
                                            "已请求授权，请在 Shizuku 弹窗中允许"
                                        } else {
                                            "无法请求授权，请先启动 Shizuku"
                                        },
                                    )
                                }
                            }
                            ShizukuStatus.NOT_RUNNING -> {
                                if (!viewModel.openShizuku()) {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("未找到 Shizuku，请先安装")
                                    }
                                }
                            }
                            ShizukuStatus.NOT_INSTALLED -> viewModel.openShizukuInstallPage()
                        }
                    },
                )
                Text(
                    text = "核心流程不依赖 Shizuku；uiautomator 兜底/修复无障碍才需要，可不安装。" +
                        "Shizuku 仅在你点击截屏或修复按钮时按需 bind，用完立即 destroy + unbind，不常驻。" +
                        "Shizuku 自身的常驻通知由 Shizuku 控制，与本 App 无关。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                SwitchRow(
                    title = "Shizuku 增强（按需截屏）",
                    description = "开启后「截屏测试」优先使用 Shizuku 的 screencap；仅按钮触发，不保持连接。",
                    checked = shizukuEnhanced,
                    onCheckedChange = viewModel::setShizukuEnhanced,
                )
                if (shizukuEnhanced && shizukuStatus == ShizukuStatus.READY) {
                    OutlinedButton(
                        onClick = viewModel::repairAccessibility,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("修复无障碍")
                    }
                }
                HorizontalDivider()
                SwitchRow(
                    title = "Bixby 语音抢词",
                    description = "开启后唤醒 Bixby 会被接管：关闭 Bixby → 播报“请说” → " +
                        "端侧识别 → 启动 Agent；需麦克风权限和模型就绪。",
                    checked = settings.bixbyCaptureEnabled,
                    onCheckedChange = viewModel::setBixbyCaptureEnabled,
                )
                if (settings.bixbyCaptureEnabled && (!asrPermissionGranted || !asrStatus.isReady)) {
                    Text(
                        text = "当前缺少麦克风权限或语音模型，Bixby 接管不会触发；" +
                            "请先在上方「语音识别（端侧）」完成准备。",
                        style = MaterialTheme.typography.bodySmall,
                        color = warningColor,
                    )
                }
                OutlinedButton(
                    onClick = {
                        val service = TriggerAccessibilityService.current()
                        if (service == null || !service.isConnected) {
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    "无障碍服务未连接：无法模拟 Bixby 触发",
                                )
                            }
                        } else {
                            service.simulateBixbyTrigger()
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    "已请求模拟触发；通过门控后会播报“请说”并打开语音输入",
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("模拟 Bixby 触发（调试）")
                }
                Text(
                    text = "模拟不会唤醒 Bixby，也不会发送 BACK；用于在设置页测试端侧识别与 " +
                        "Agent 启动全链路。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionCard(title = "手动测试") {
                OutlinedTextField(
                    value = lastPrompt,
                    onValueChange = { value ->
                        lastPrompt = value
                        viewModel.onManualPromptChanged(value)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("测试指令") },
                    placeholder = { Text("例如：打开微信给张三发条消息") },
                    minLines = 3,
                )
                Button(
                    onClick = {
                        if (lastPrompt.isBlank()) {
                            scope.launch { snackbarHostState.showSnackbar("请先输入测试指令") }
                        } else if (viewModel.runAgent(lastPrompt)) {
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    "任务已启动；悬浮面板或下方按钮可暂停/继续/终止",
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = agentState.status != AgentStatus.RUNNING &&
                        agentState.status != AgentStatus.WAITING_HUMAN &&
                        agentState.status != AgentStatus.WAITING_CHOICE,
                ) {
                    Text("运行测试")
                }

                val agentColor = when (agentState.status) {
                    AgentStatus.RUNNING, AgentStatus.DONE -> successColor
                    AgentStatus.WAITING_HUMAN, AgentStatus.WAITING_CHOICE -> warningColor
                    AgentStatus.ERROR -> dangerColor
                    AgentStatus.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val agentLabel = when (agentState.status) {
                    AgentStatus.IDLE -> "空闲"
                    AgentStatus.RUNNING -> "执行中"
                    AgentStatus.WAITING_HUMAN -> "等待人工确认"
                    AgentStatus.WAITING_CHOICE -> "等待选择候选"
                    AgentStatus.DONE -> "已完成"
                    AgentStatus.ERROR -> "执行失败"
                }
                Text(
                    text = "Agent：$agentLabel · ${agentState.step}/${agentState.maxSteps} 步",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = agentColor,
                )
                if (agentState.message.isNotBlank()) {
                    Text(
                        text = agentState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = agentColor,
                    )
                }
                if (agentState.lastAction.isNotBlank()) {
                    Text(
                        text = "最近动作：${agentState.lastAction}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                when (agentState.status) {
                    AgentStatus.RUNNING -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = viewModel::pauseAgent,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("暂停")
                            }
                            OutlinedButton(
                                onClick = viewModel::stopAgent,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("终止")
                            }
                        }
                    }

                    AgentStatus.WAITING_HUMAN -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = viewModel::resumeAgent,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("继续")
                            }
                            OutlinedButton(
                                onClick = viewModel::stopAgent,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("终止")
                            }
                        }
                    }

                    AgentStatus.WAITING_CHOICE -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                agentState.candidates.take(4).forEach { candidate ->
                                    Button(
                                        onClick = {
                                            viewModel.chooseAgentCandidate(candidate.number)
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            "${candidate.number} " +
                                                candidate.label
                                                    .replace(Regex("\\s+"), " ")
                                                    .take(6),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = viewModel::stopAgent,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("终止")
                            }
                        }
                    }

                    else -> Unit
                }
            }

            SectionCard(title = "调试与诊断") {
                Text(
                    text = "要抓取微信/支付宝等目标 App，请先加载悬浮球，再打开目标 App，点 AI → 抓取当前界面。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "也可以：打开目标 App → 下拉快捷设置点「AI 悬浮球」→ 点 AI 抓取。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "下方「抓取当前界面」按钮只能抓取 AI Phone 自己的界面。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = viewModel::captureTree,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("抓取当前界面")
                }
                Button(
                    onClick = viewModel::captureScreenshot,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = screenshotState !is ScreenshotUiState.Working,
                ) {
                    if (screenshotState is ScreenshotUiState.Working) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("正在截屏…")
                    } else {
                        Text("截屏测试")
                    }
                }
                Button(
                    onClick = onOpenLogs,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("查看日志")
                }
                OutlinedButton(
                    onClick = {
                        val recent = AppLog.entries.value.takeLast(200)
                        if (recent.isEmpty()) {
                            scope.launch { snackbarHostState.showSnackbar("暂无日志可复制") }
                        } else {
                            val text = recent.joinToString(separator = "\n") { AppLog.formatEntry(it) }
                            clipboard.setPrimaryClip(ClipData.newPlainText("AI Phone 日志", text))
                            scope.launch { snackbarHostState.showSnackbar("已复制最近 ${recent.size} 条日志") }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("复制最近 200 条")
                }
                Button(
                    onClick = { viewModel.exportDiagnostics() },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = exportState !is ExportUiState.Working,
                ) {
                    if (exportState is ExportUiState.Working) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("正在打包…")
                    } else {
                        Text("导出诊断包")
                    }
                }
                OutlinedButton(
                    onClick = {
                        viewModel.clearLogs()
                        scope.launch { snackbarHostState.showSnackbar("日志已清空") }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("清空日志")
                }
                HorizontalDivider()
                Text(
                    text = "Tasker / 调试触发",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "触发 token（首次启动自动生成，勿外泄）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = triggerToken.ifBlank { "生成中…" },
                        modifier = Modifier.weight(1f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    TextButton(
                        onClick = {
                            if (triggerToken.isBlank()) {
                                scope.launch {
                                    snackbarHostState.showSnackbar("token 尚未生成")
                                }
                            } else {
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText("AI Phone trigger token", triggerToken),
                                )
                                scope.launch { snackbarHostState.showSnackbar("已复制触发 token") }
                            }
                        },
                    ) {
                        Text("复制")
                    }
                }
                Text(
                    text = "广播 action：com.yyh.aiphone.RUN_GOAL\n" +
                        "extras：goal（目标，≤1000 字）与 token（上方字符串）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Tasker 配置：Action 选 Send Broadcast，Action 填 " +
                        "com.yyh.aiphone.RUN_GOAL，Extras 填 goal:打开微信… 和 token:上方 token。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = if (crashLogCount == 0) {
                        "崩溃日志：无"
                    } else {
                        "崩溃日志：$crashLogCount 份（已包含在诊断包中）"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (crashLogCount > 0) warningColor else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "阶段三：执行闭环、四道安全门控、TTS 人工确认、悬浮胶囊暂停/继续与" +
                        "断点续传已接入；Bixby 语音抢词与端侧语音输入链路已接入，" +
                        "Bixby 界面类名/事件文本仍需真机校准。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "包名：${context.packageName} · 版本 ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    val snapshotText = treeSnapshot
    if (snapshotText != null) {
        AlertDialog(
            onDismissRequest = viewModel::consumeTreeSnapshot,
            title = { Text("当前界面") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = snapshotText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText("AI Phone 界面文本", snapshotText),
                        )
                        scope.launch { snackbarHostState.showSnackbar("已复制界面文本") }
                    },
                ) {
                    Text("复制")
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::consumeTreeSnapshot) {
                    Text("关闭")
                }
            },
        )
    }
}

@Composable
private fun HeaderCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = "AI Phone",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "手机助手设置 · 省电型无障碍 GUI Agent",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "版本 ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StatusRow(
    dotColor: Color,
    title: String,
    status: String,
    actionText: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(dotColor, CircleShape),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = dotColor,
            )
        }
        TextButton(onClick = onAction) {
            Text(actionText)
        }
    }
}

private val VOICE_LOG_TAGS = setOf(
    "BixbyTrigger",
    "AsrCapture",
    "AsrModel",
    "TtsVoice",
    "Tts",
    "TtsModel",
    "NeuralTts",
)

private fun formatSize(bytes: Long): String = when {
    bytes <= 0L -> "0 MB"
    bytes >= 1024L * 1024L * 1024L ->
        "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))

    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
