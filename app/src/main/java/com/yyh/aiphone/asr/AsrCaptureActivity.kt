package com.yyh.aiphone.asr

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.service.TtsVoiceSelector
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Transparent, bottom-card voice capture UI. It is launched in its own task (later by the
 * trigger service) with a request id, captures one utterance while visible, and publishes exactly
 * one [VoiceResult] through [VoiceTriggerBus].
 *
 * Deliberately built with plain Views: Compose cold start would add hundreds of milliseconds to a
 * voice interaction that is already gated by TTS.
 */
class AsrCaptureActivity : ComponentActivity() {

    private var requestId: String = ""
    private var source: VoiceSource = VoiceSource.MANUAL
    private var published = false
    private var destroyed = false
    private var permissionRequested = false
    private var permissionDeniedShown = false
    private var flowStarted = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopRequested = AtomicBoolean(false)

    private lateinit var statusView: TextView
    private lateinit var partialView: TextView
    private lateinit var editText: EditText
    private lateinit var executeButton: Button
    private lateinit var retryButton: Button
    private lateinit var cancelButton: Button
    private lateinit var settingsButton: Button

    private var tts: TextToSpeech? = null
    private var ttsInitializing = false
    private var ttsReady = false
    private var ttsFailed = false
    private var promptCallback: (() -> Unit)? = null
    private var promptTimeout: Runnable? = null
    private var promptToken = 0
    private var neuralPromptJob: Job? = null
    private var currentUtteranceId: String? = null
    private var startDelayRunnable: Runnable? = null

    private var engine: SherpaOnlineAsrEngine? = null
    private var loadJob: Job? = null
    private var waitingForEngine = false
    private var engineLoadFailed = false
    private var capture: AudioCapture? = null
    private var countdownJob: Job? = null
    private var suppressEditWatcher = false

    @Volatile
    private var listening = false

    @Volatile
    private var hasSpeech = false

    @Volatile
    private var lastVoiceAt = 0L

    private var lastPartial = ""
    private var listeningStartedAt = 0L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (destroyed) return@registerForActivityResult
        if (granted) {
            AppLog.i(TAG, "麦克风权限已授予 source=$source")
            afterPermissionGranted()
        } else {
            AppLog.w(TAG, "麦克风权限被拒绝 source=$source")
            showPermissionDenied()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        if (requestId.isBlank()) {
            requestId = UUID.randomUUID().toString()
            AppLog.w(TAG, "缺少 request_id，生成临时请求 $requestId")
        }
        source = runCatching {
            VoiceSource.valueOf(
                intent.getStringExtra(EXTRA_SOURCE) ?: VoiceSource.MANUAL.name,
            )
        }.getOrDefault(VoiceSource.MANUAL)
        permissionRequested = savedInstanceState?.getBoolean(STATE_PERMISSION_REQUESTED) ?: false
        AppLog.i(TAG, "语音请求 requestId=$requestId source=$source")

        window.setGravity(Gravity.BOTTOM)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0f)
        setFinishOnTouchOutside(false)

        setContentView(buildLayout())
        onBackPressedDispatcher.addCallback(this) { cancelAndFinish() }

        when {
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED -> afterPermissionGranted()

            permissionRequested -> showPermissionDenied()

            else -> {
                permissionRequested = true
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_PERMISSION_REQUESTED, permissionRequested)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!flowStarted && permissionDeniedShown &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            afterPermissionGranted()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && flowStarted && !published) {
            // Never keep the microphone open while the capture UI is not visible.
            AppLog.i(TAG, "语音界面进入后台，停止本次录音")
            cancelAndFinish()
        }
    }

    override fun onDestroy() {
        destroyed = true
        AppLog.i(TAG, "语音界面销毁 published=$published requestId=$requestId")
        cancelPrompt()
        countdownJob?.cancel()
        countdownJob = null
        mainHandler.removeCallbacksAndMessages(null)
        listening = false
        capture?.let { audio ->
            runCatching { audio.stop() }
            runCatching { audio.release() }
        }
        capture = null
        loadJob?.cancel()
        loadJob = null
        runCatching { engine?.release() }
        engine = null
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        if (!published) {
            publishResult(VoiceResult.Cancelled(requestId, "Activity 已关闭"))
        }
        super.onDestroy()
    }

    private fun buildLayout(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bottom = insets.getInsets(WindowInsets.Type.systemBars()).bottom
            view.setPadding(0, 0, 0, bottom)
            insets
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(20))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xF7FFFFFF.toInt())
            }
            elevation = dp(12).toFloat()
        }
        root.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dp(12), dp(12), dp(12), dp(24))
            },
        )

        card.addView(
            TextView(this).apply {
                text = "语音输入"
                setTextColor(0xFF6B7280.toInt())
                textSize = 13f
            },
        )

        statusView = TextView(this).apply {
            text = "正在准备…"
            setTextColor(0xFF111827.toInt())
            textSize = 17f
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(statusView)

        partialView = TextView(this).apply {
            setTextColor(0xFF111827.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            minHeight = dp(56)
            visibility = View.GONE
        }
        card.addView(partialView)

        editText = EditText(this).apply {
            setTextColor(0xFF111827.toInt())
            textSize = 18f
            minLines = 1
            maxLines = 3
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    if (!suppressEditWatcher) onUserEdited()
                }
            })
        }
        card.addView(editText)

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        card.addView(buttonRow)

        executeButton = makeButton("执行")
        retryButton = makeButton("重说")
        cancelButton = makeButton("取消")
        settingsButton = makeButton("去设置")
        addButton(buttonRow, executeButton)
        addButton(buttonRow, retryButton)
        addButton(buttonRow, cancelButton)
        addButton(buttonRow, settingsButton)

        executeButton.setOnClickListener { executeCurrent() }
        retryButton.setOnClickListener { retryListening() }
        cancelButton.setOnClickListener { cancelAndFinish() }
        settingsButton.setOnClickListener { openAppSettings() }

        executeButton.visibility = View.GONE
        retryButton.visibility = View.GONE
        settingsButton.visibility = View.GONE
        cancelButton.visibility = View.GONE

        return root
    }

    private fun makeButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
    }

    private fun addButton(row: LinearLayout, button: Button) {
        val params = LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f,
        )
        params.marginEnd = dp(4)
        row.addView(button, params)
    }

    private fun afterPermissionGranted() {
        if (flowStarted || published || destroyed) return
        flowStarted = true
        permissionDeniedShown = false

        val manager = (application as AiPhoneApp).asrModelManager
        manager.refresh()
        if (!manager.isReady()) {
            AppLog.w(TAG, "语音模型未就绪，无法开麦")
            showModelMissing()
            publishResult(VoiceResult.Error(requestId, AsrError.modelNotReady()))
            return
        }

        AppLog.i(TAG, "语音模型就绪，开始引擎加载与“请说”提示")
        showListening()
        // Load the native model while TTS says "请说" so the microphone can open right after.
        startEngineLoadIfNeeded()
        speakPromptThenListen()
    }

    private fun showListening() {
        statusView.text = "请说"
        partialView.visibility = View.VISIBLE
        partialView.text = ""
        editText.visibility = View.GONE
        executeButton.visibility = View.GONE
        retryButton.visibility = View.GONE
        settingsButton.visibility = View.GONE
        cancelButton.visibility = View.VISIBLE
        cancelButton.text = "取消"
    }

    private fun showFinal(text: String) {
        statusView.text = "识别完成，可直接编辑"
        partialView.visibility = View.GONE
        editText.visibility = View.VISIBLE
        setEditTextSilently(text)
        executeButton.visibility = View.VISIBLE
        retryButton.visibility = View.VISIBLE
        cancelButton.visibility = View.VISIBLE
        cancelButton.text = "取消"
        settingsButton.visibility = View.GONE
        startCountdown()
    }

    private fun showRetry(message: String) {
        countdownJob?.cancel()
        countdownJob = null
        statusView.text = message
        partialView.visibility = View.GONE
        editText.visibility = View.GONE
        executeButton.visibility = View.GONE
        retryButton.visibility = View.VISIBLE
        cancelButton.visibility = View.VISIBLE
        cancelButton.text = "取消"
        settingsButton.visibility = View.GONE
    }

    private fun showPermissionDenied() {
        permissionDeniedShown = true
        statusView.text = "需要麦克风权限才能语音输入"
        partialView.visibility = View.GONE
        editText.visibility = View.GONE
        executeButton.visibility = View.GONE
        retryButton.visibility = View.GONE
        settingsButton.visibility = View.VISIBLE
        cancelButton.visibility = View.VISIBLE
        cancelButton.text = "取消"
    }

    private fun showModelMissing() {
        statusView.text = "语音模型未就绪，请到设置下载"
        partialView.visibility = View.GONE
        editText.visibility = View.GONE
        executeButton.visibility = View.GONE
        retryButton.visibility = View.GONE
        settingsButton.visibility = View.GONE
        cancelButton.visibility = View.VISIBLE
        cancelButton.text = "关闭"
    }

    private fun setEditTextSilently(text: String) {
        suppressEditWatcher = true
        editText.setText(text)
        editText.setSelection(text.length)
        suppressEditWatcher = false
    }

    private fun startCountdown() {
        countdownJob?.cancel()
        countdownJob = lifecycleScope.launch {
            statusView.text = "2 秒后自动执行"
            delay(COUNTDOWN_STEP_MS)
            statusView.text = "1 秒后自动执行"
            delay(COUNTDOWN_STEP_MS)
            countdownJob = null
            executeCurrent()
        }
    }

    private fun onUserEdited() {
        if (countdownJob?.isActive == true) {
            countdownJob?.cancel()
            countdownJob = null
            statusView.text = "已取消自动执行，点“执行”继续"
        }
    }

    private fun executeCurrent() {
        if (published || destroyed) return
        countdownJob?.cancel()
        countdownJob = null
        val text = AsrTextNormalizer.normalize(editText.text?.toString().orEmpty())
        if (!AsrTextNormalizer.isUsable(text)) {
            AppLog.w(TAG, "执行被拒绝：文本不可用")
            statusView.text = "没有可执行的内容，请重说"
            return
        }
        AppLog.i(TAG, "执行语音结果（${text.length}字）：${text.take(80)}")
        publishResult(VoiceResult.Execute(requestId, text))
        finishAndRemoveTask()
    }

    private fun retryListening() {
        if (published || destroyed) return
        countdownJob?.cancel()
        countdownJob = null
        stopRequested.set(false)
        engineLoadFailed = false
        startEngineLoadIfNeeded()
        showListening()
        speakPromptThenListen()
    }

    private fun cancelAndFinish() {
        cancelPrompt()
        countdownJob?.cancel()
        countdownJob = null
        stopRequested.set(true)
        listening = false
        mainHandler.removeCallbacks(maxDurationRunnable)
        mainHandler.removeCallbacks(noSpeechRunnable)
        val audio = capture
        capture = null
        audio?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        if (!published) {
            AppLog.i(TAG, "语音输入取消 requestId=$requestId")
            publishResult(VoiceResult.Cancelled(requestId, "用户取消"))
        }
        finishAndRemoveTask()
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
            .onFailure { AppLog.w(TAG, "无法打开应用设置：${it.message}") }
    }

    private fun publishResult(result: VoiceResult) {
        if (published) return
        published = true
        AppLog.i(TAG, "发布语音结果 ${result::class.simpleName} requestId=$requestId")
        VoiceTriggerBus.publish(result)
    }

    // ---------------------------------------------------------------------------------------
    // TTS prompt
    // ---------------------------------------------------------------------------------------

    private fun speakPromptThenListen() {
        cancelPrompt()
        showListening()
        val token = ++promptToken
        promptCallback = {
            if (token == promptToken && !destroyed) {
                scheduleStartListening()
            }
        }
        val app = application as AiPhoneApp
        if (app.ttsModelManager.isReady()) {
            speakPromptWithNeuralTts(app, token)
        } else {
            AppLog.i(TAG, "神经 TTS 模型未就绪，使用系统 TTS 播报“请说”")
            startSystemPromptPlayback(token)
        }
    }

    private fun speakPromptWithNeuralTts(app: AiPhoneApp, token: Int) {
        val startedAt = SystemClock.elapsedRealtime()
        AppLog.i(TAG, "神经 TTS 请说开始 timeout=${NEURAL_PROMPT_TIMEOUT_MS}ms")
        neuralPromptJob = lifecycleScope.launch {
            val played = try {
                app.neuralTts.speakAwait(NEURAL_PROMPT_TEXT, NEURAL_PROMPT_TIMEOUT_MS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e(TAG, "神经 TTS 请说异常: ${error.message}", error)
                false
            }
            if (token != promptToken || destroyed || published) {
                AppLog.i(
                    TAG,
                    "忽略过期的神经 TTS 请说结果 token=$token current=$promptToken " +
                        "destroyed=$destroyed published=$published",
                )
                return@launch
            }
            neuralPromptJob = null
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (played) {
                AppLog.i(TAG, "神经 TTS 请说完成 ${elapsed}ms")
                completePrompt()
            } else {
                AppLog.w(TAG, "神经 TTS 请说失败或超时 ${elapsed}ms，回退系统 TTS")
                startSystemPromptPlayback(token)
            }
        }
    }

    /** Starts the system TTS prompt and keeps [promptCallback]/[promptToken] intact. */
    private fun startSystemPromptPlayback(token: Int) {
        if (destroyed || token != promptToken || promptCallback == null) return
        val timeout = Runnable {
            if (token == promptToken) {
                // Do not let a late TTS tail leak into the microphone.
                runCatching { tts?.stop() }
                completePrompt()
            }
        }
        promptTimeout?.let { mainHandler.removeCallbacks(it) }
        promptTimeout = timeout
        mainHandler.postDelayed(timeout, PROMPT_TIMEOUT_MS)
        ensureTts()
    }

    private fun ensureTts() {
        if (destroyed) {
            completePrompt()
            return
        }
        if (ttsFailed) {
            completePrompt()
            return
        }
        if (ttsReady) {
            speakPromptNow()
            return
        }
        if (ttsInitializing) return

        ttsInitializing = true
        var created: TextToSpeech? = null
        created = TextToSpeech(applicationContext) { status ->
            ttsInitializing = false
            if (destroyed) {
                runCatching { created?.shutdown() }
                return@TextToSpeech
            }
            if (status != TextToSpeech.SUCCESS) {
                AppLog.w(TAG, "TTS 初始化失败 status=$status，跳过播报")
                ttsFailed = true
                runCatching { created?.shutdown() }
                tts = null
                completePrompt()
                return@TextToSpeech
            }
            val language = runCatching {
                created?.setLanguage(Locale.SIMPLIFIED_CHINESE)
            }.getOrNull()
            if (language == TextToSpeech.LANG_MISSING_DATA ||
                language == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                AppLog.w(TAG, "TTS 不支持中文，跳过播报")
                ttsFailed = true
                runCatching { created?.shutdown() }
                tts = null
                completePrompt()
                return@TextToSpeech
            }
            created?.let { TtsVoiceSelector.apply(it, applicationContext) }
            created?.setOnUtteranceProgressListener(utteranceListener)
            tts = created
            ttsReady = true
            speakPromptNow()
        }
    }

    @Suppress("DEPRECATION")
    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            mainHandler.post {
                if (utteranceId == null || utteranceId == currentUtteranceId) {
                    completePrompt()
                }
            }
        }

        override fun onError(utteranceId: String?) {
            mainHandler.post {
                if (utteranceId == null || utteranceId == currentUtteranceId) {
                    completePrompt()
                }
            }
        }
    }

    private fun speakPromptNow() {
        if (promptCallback == null) return
        val engine = tts ?: run {
            completePrompt()
            return
        }
        val utteranceId = "asr-prompt-$promptToken"
        currentUtteranceId = utteranceId
        val result = runCatching {
            engine.speak(
                "请说",
                TextToSpeech.QUEUE_FLUSH,
                null,
                utteranceId,
            )
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            completePrompt()
        }
    }

    private fun completePrompt() {
        val callback = promptCallback ?: return
        promptCallback = null
        currentUtteranceId = null
        promptTimeout?.let { mainHandler.removeCallbacks(it) }
        promptTimeout = null
        AppLog.i(TAG, "“请说”播报完成，准备开麦")
        callback()
    }

    private fun scheduleStartListening() {
        if (destroyed || published) return
        startDelayRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            startDelayRunnable = null
            beginListening()
        }
        startDelayRunnable = runnable
        mainHandler.postDelayed(runnable, PROMPT_TO_MIC_DELAY_MS)
    }

    private fun cancelPrompt() {
        promptToken++
        neuralPromptJob?.cancel()
        neuralPromptJob = null
        promptCallback = null
        currentUtteranceId = null
        promptTimeout?.let { mainHandler.removeCallbacks(it) }
        promptTimeout = null
        startDelayRunnable?.let { mainHandler.removeCallbacks(it) }
        startDelayRunnable = null
    }

    // ---------------------------------------------------------------------------------------
    // Recognition
    // ---------------------------------------------------------------------------------------

    private fun beginListening() {
        if (destroyed || published || listening) return
        val currentEngine = engine
        if (currentEngine != null) {
            startCapture()
            return
        }

        val manager = (application as AiPhoneApp).asrModelManager
        manager.refresh()
        if (!manager.isReady()) {
            showModelMissing()
            publishResult(VoiceResult.Error(requestId, AsrError.modelNotReady()))
            return
        }

        if (!engineLoadFailed) {
            startEngineLoadIfNeeded()
        }
        val currentLoad = loadJob
        if (engine != null) {
            startCapture()
            return
        }
        if (currentLoad != null && currentLoad.isActive) {
            waitForEngine(currentLoad)
            return
        }
        showRetry("语音模型加载失败，请重试")
    }

    private fun startEngineLoadIfNeeded() {
        if (engine != null || loadJob?.isActive == true) return
        val manager = (application as AiPhoneApp).asrModelManager
        val startedAt = SystemClock.elapsedRealtime()
        AppLog.i(TAG, "开始加载端侧语音模型 dir=${manager.installedDir().absolutePath}")
        loadJob = lifecycleScope.launch {
            var loadedEngine: SherpaOnlineAsrEngine? = null
            try {
                withContext(Dispatchers.IO) {
                    val created = SherpaOnlineAsrEngine.load(manager.installedDir())
                    loadedEngine = created
                    if (!isActive) {
                        created.release()
                        loadedEngine = null
                        throw CancellationException("模型加载已取消")
                    }
                }
                val ready = loadedEngine ?: throw IllegalStateException("语音模型加载失败")
                loadedEngine = null
                loadJob = null
                if (destroyed || published) {
                    ready.release()
                    return@launch
                }
                engine = ready
                engineLoadFailed = false
                AppLog.i(
                    TAG,
                    "端侧语音模型加载完成 ${SystemClock.elapsedRealtime() - startedAt}ms",
                )
            } catch (cancelled: CancellationException) {
                loadedEngine?.let { runCatching { it.release() } }
                loadedEngine = null
                loadJob = null
                AppLog.i(TAG, "端侧语音模型加载取消")
                throw cancelled
            } catch (error: Throwable) {
                loadedEngine?.let { runCatching { it.release() } }
                loadedEngine = null
                loadJob = null
                engineLoadFailed = true
                AppLog.e(
                    TAG,
                    "加载语音模型失败（${SystemClock.elapsedRealtime() - startedAt}ms）",
                    error,
                )
            }
        }
    }

    private fun waitForEngine(load: Job) {
        if (waitingForEngine) return
        waitingForEngine = true
        statusView.text = "正在加载语音模型…"
        lifecycleScope.launch {
            load.join()
            waitingForEngine = false
            if (destroyed || published || listening) return@launch
            if (engine != null) {
                // The user already heard the first "请说" and may have started speaking while
                // the model was loading. Prompt again so the microphone opens right after a
                // fresh prompt instead of silently dropping the beginning of the utterance.
                // The next beginListening() sees engine != null and starts capture directly.
                speakPromptThenListen()
            } else {
                showRetry("语音模型加载失败，请重试")
            }
        }
    }

    private fun startCapture() {
        if (destroyed || published || listening) return
        val currentEngine = engine ?: return
        try {
            currentEngine.reset()
        } catch (error: Throwable) {
            AppLog.e(TAG, "重置识别流失败", error)
            runCatching { currentEngine.release() }
            if (engine === currentEngine) engine = null
            engineLoadFailed = false
            showRetry("语音模型加载失败，请重试")
            return
        }

        val audio = AudioCapture(applicationContext) { samples, rms ->
            onAudioFrame(samples, rms)
        }
        try {
            audio.start()
        } catch (error: Exception) {
            AppLog.e(TAG, "启动麦克风失败", error)
            runCatching { audio.release() }
            showRetry("无法启动麦克风，请重试")
            return
        }

        capture = audio
        hasSpeech = false
        lastPartial = ""
        stopRequested.set(false)
        lastVoiceAt = SystemClock.elapsedRealtime()
        listeningStartedAt = lastVoiceAt
        listening = true
        AppLog.i(
            TAG,
            "麦克风已打开，开始流式识别（最长 ${MAX_RECORD_MS}ms，无语音 ${NO_SPEECH_TIMEOUT_MS}ms）",
        )
        showListening()
        mainHandler.postDelayed(maxDurationRunnable, MAX_RECORD_MS)
        mainHandler.postDelayed(noSpeechRunnable, NO_SPEECH_TIMEOUT_MS)
    }

    private fun onAudioFrame(samples: FloatArray, rms: Float) {
        if (!listening || destroyed) return
        val currentEngine = engine ?: return
        try {
            currentEngine.accept(samples)
            currentEngine.decode()
        } catch (error: Exception) {
            AppLog.e(TAG, "流式识别失败", error)
            requestStop(StopReason.ERROR)
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (rms >= SPEECH_RMS_THRESHOLD) {
            hasSpeech = true
            lastVoiceAt = now
        }

        val partial = currentEngine.partialText()
        if (partial != lastPartial) {
            lastPartial = partial
            mainHandler.post {
                if (!destroyed && listening) {
                    partialView.text = partial
                }
            }
        }

        if (currentEngine.isEndpoint()) {
            requestStop(StopReason.ENDPOINT)
            return
        }
        if (hasSpeech && now - lastVoiceAt >= SILENCE_STOP_MS) {
            requestStop(StopReason.SILENCE)
        }
    }

    private fun requestStop(reason: StopReason) {
        if (stopRequested.compareAndSet(false, true)) {
            mainHandler.post { finishListening(reason) }
        }
    }

    private val maxDurationRunnable = Runnable {
        if (listening) finishListening(StopReason.MAX_DURATION)
    }

    private val noSpeechRunnable = Runnable {
        if (listening && !hasSpeech) finishListening(StopReason.NO_SPEECH)
    }

    private fun finishListening(reason: StopReason) {
        if (!listening) return
        listening = false
        stopRequested.set(true)
        mainHandler.removeCallbacks(maxDurationRunnable)
        mainHandler.removeCallbacks(noSpeechRunnable)
        val duration = if (listeningStartedAt > 0) {
            SystemClock.elapsedRealtime() - listeningStartedAt
        } else {
            0L
        }
        AppLog.i(
            TAG,
            "停止录音 reason=$reason duration=${duration}ms hasSpeech=$hasSpeech",
        )

        val audio = capture
        capture = null
        audio?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }

        val currentEngine = engine
        if (currentEngine == null) {
            showRetry("语音识别不可用，请重试")
            return
        }

        statusView.text = "正在识别…"
        partialView.visibility = View.VISIBLE
        lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching { currentEngine.finish() }
                    .onFailure { AppLog.e(TAG, "识别收尾失败", it) }
                    .getOrDefault("")
            }
            if (destroyed || published) return@launch
            if (reason == StopReason.ERROR) {
                showRetry("语音识别出错，请重试")
                return@launch
            }
            val text = AsrTextNormalizer.normalize(raw)
            val preview = text.replace(Regex("\\s+"), " ").take(80)
            AppLog.i(TAG, "识别结果 raw=${raw.length}字 normalized=${text.length}字：$preview")
            if (!AsrTextNormalizer.isUsable(text)) {
                AppLog.w(TAG, "识别结果不可用，转重试")
                showRetry(
                    if (reason == StopReason.NO_SPEECH) {
                        "没有听到声音，请重试"
                    } else {
                        "没有听清，请再说一次"
                    },
                )
                return@launch
            }
            showFinal(text)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private enum class StopReason {
        SILENCE,
        ENDPOINT,
        MAX_DURATION,
        NO_SPEECH,
        ERROR,
    }

    companion object {
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_SOURCE = "source"

        private const val TAG = "AsrCapture"
        private const val STATE_PERMISSION_REQUESTED = "permission_requested"
        private const val PROMPT_TIMEOUT_MS = 2500L
        private const val NEURAL_PROMPT_TEXT = "请说"
        private const val NEURAL_PROMPT_TIMEOUT_MS = 8000L
        private const val PROMPT_TO_MIC_DELAY_MS = 200L
        private const val MAX_RECORD_MS = 8000L
        private const val NO_SPEECH_TIMEOUT_MS = 5000L
        private const val SILENCE_STOP_MS = 800L
        private const val SPEECH_RMS_THRESHOLD = 0.008f
        private const val COUNTDOWN_STEP_MS = 1000L

        /** Opens the capture UI in its own task. Does not start the agent. */
        fun start(context: Context, requestId: String, source: VoiceSource) {
            val intent = Intent(context, AsrCaptureActivity::class.java)
                .putExtra(EXTRA_REQUEST_ID, requestId)
                .putExtra(EXTRA_SOURCE, source.name)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            context.startActivity(intent)
        }
    }
}
