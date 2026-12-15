package com.yyh.aiphone.agent

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.data.AppSettings
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.service.AccessibilityActionExecutor
import com.yyh.aiphone.service.ActionExecution
import com.yyh.aiphone.service.ScreenshotResult
import com.yyh.aiphone.service.TtsSpeaker
import com.yyh.aiphone.service.TriggerAccessibilityService
import com.yyh.aiphone.tts.VoiceNarration
import com.yyh.aiphone.ui.OverlayMode
import com.yyh.aiphone.ui.OverlayStatusBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AgentStatus { IDLE, RUNNING, WAITING_HUMAN, WAITING_CHOICE, DONE, ERROR }

data class AgentUiState(
    val status: AgentStatus = AgentStatus.IDLE,
    val goal: String = "",
    val step: Int = 0,
    val maxSteps: Int = AgentStateMachine.MAX_STEPS,
    val lastAction: String = "",
    val message: String = "",
    val candidates: List<AgentCandidate> = emptyList(),
)

/**
 * Owns one agent run: capture → model → safety gate → action → repeat.
 *
 * The machine lives for the lifetime of the accessibility service. A run keeps its goal and step
 * history in local state while [WAITING_HUMAN]/[WAITING_CHOICE], so continuing resumes from the same
 * task instead of rebuilding it. Every terminal state calls `endRun()` in a `finally` block,
 * restoring the IDLE accessibility configuration/SST even when the coroutine is cancelled.
 */
class AgentStateMachine(
    private val service: TriggerAccessibilityService,
    private val settingsRepository: SettingsRepository,
    private val openAiClient: OpenAiClient = OpenAiClient(
        logger = { message -> AppLog.d("OpenAiClient", message) },
    ),
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val executor = AccessibilityActionExecutor(service)
    private val tts = TtsSpeaker(service)

    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    @Volatile
    private var destroyed = false

    @Volatile
    private var stopRequested = false

    @Volatile
    private var pauseRequested = false

    @Volatile
    private var resumeSignal: CompletableDeferred<Unit>? = null

    @Volatile
    private var choiceSignal: CompletableDeferred<Int>? = null

    private var runJob: Job? = null

    /**
     * Starts a new run. Returns false when the service is disconnected, the goal is blank, or a run
     * is already active. UI callers invoke this on the main thread; background callers are posted to
     * the main thread.
     */
    fun start(goal: String): Boolean {
        if (destroyed || !service.isConnected) return false
        val normalized = goal.trim()
        if (normalized.isEmpty()) return false
        if (isActiveStatus(_state.value.status) || runJob?.isActive == true) {
            return false
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { startOnMain(normalized) }
            return true
        }
        return startOnMain(normalized)
    }

    private fun startOnMain(goal: String): Boolean {
        if (destroyed) return false
        if (isActiveStatus(_state.value.status) || runJob?.isActive == true) {
            return false
        }
        if (!service.beginRun()) {
            updateState {
                AgentUiState(
                    status = AgentStatus.ERROR,
                    goal = goal,
                    step = 0,
                    maxSteps = MAX_STEPS,
                    lastAction = "",
                    message = "无障碍服务未连接或无法进入执行模式",
                )
            }
            OverlayStatusBus.update(
                mode = OverlayMode.ERROR,
                title = "无法开始",
                detail = "无障碍服务未连接或无法进入执行模式",
            )
            return false
        }

        stopRequested = false
        pauseRequested = false
        resumeSignal = null
        choiceSignal = null
        updateState {
            AgentUiState(
                status = AgentStatus.RUNNING,
                goal = goal,
                step = 0,
                maxSteps = MAX_STEPS,
                lastAction = "",
                message = "准备执行",
            )
        }
        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "执行中 0/$MAX_STEPS",
            detail = "准备执行",
            steps = emptyList(),
        )
        service.overlay?.setAgentState(_state.value)
        service.overlay?.showTaskPanel()
        AppLog.i(TAG, "Agent 启动 goal=${goal.take(80)}")
        runJob = scope.launch { runLoop(goal) }
        return true
    }

    /** Requests a pause; the loop enters WAITING_HUMAN after the current action finishes. */
    fun pause() = runOnMain {
        if (_state.value.status != AgentStatus.RUNNING) return@runOnMain
        pauseRequested = true
        updateState { it.copy(message = "正在暂停…") }
        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "正在暂停…",
            detail = "当前步骤结束后暂停",
        )
        AppLog.i(TAG, "Agent 请求暂停")
    }

    /** Continues a paused run. Goal/history are kept; the next iteration captures a fresh tree. */
    fun resume() = runOnMain {
        if (_state.value.status != AgentStatus.WAITING_HUMAN) return@runOnMain
        pauseRequested = false
        updateState { it.copy(status = AgentStatus.RUNNING, message = "已确认，继续执行") }
        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "执行中 ${_state.value.step}/$MAX_STEPS",
            detail = "已确认，继续执行",
        )
        resumeSignal?.complete(Unit)
        AppLog.i(TAG, "Agent 继续执行")
    }

    /**
     * Selects one candidate while [AgentStatus.WAITING_CHOICE]. Out-of-range numbers and repeated
     * taps after the first completion are ignored (debounce). This is also the future voice/ASR
     * entry point, so no other choice path is needed.
     */
    fun choose(number: Int) = runOnMain {
        if (_state.value.status != AgentStatus.WAITING_CHOICE) return@runOnMain
        val candidates = _state.value.candidates
        if (number !in 1..candidates.size) return@runOnMain
        val signal = choiceSignal ?: return@runOnMain
        if (signal.isCompleted) return@runOnMain
        if (signal.complete(number)) {
            AppLog.i(TAG, "选择候选 $number/${candidates.size}")
        }
    }

    fun stop() = runOnMain {
        val status = _state.value.status
        if (status != AgentStatus.RUNNING &&
            status != AgentStatus.WAITING_HUMAN &&
            status != AgentStatus.WAITING_CHOICE
        ) {
            return@runOnMain
        }
        stopRequested = true
        pauseRequested = false
        resumeSignal?.complete(Unit)
        choiceSignal?.complete(0)
        val job = runJob
        if (job == null || !job.isActive) {
            finishStopped()
            service.endRun()
            tts.shutdownAfterSpeech(0L)
        } else {
            AppLog.i(TAG, "Agent 请求终止")
            job.cancel()
        }
    }

    fun destroy() {
        destroyed = true
        stopRequested = true
        resumeSignal?.complete(Unit)
        choiceSignal?.complete(0)
        runJob?.cancel()
        runJob = null
        tts.shutdown()
        scope.cancel()
    }

    // ---------------------------------------------------------------------------------------------
    // Main loop

    private suspend fun runLoop(goal: String) {
        val history = ArrayList<String>()
        var steps = 0
        var activeMs = 0L
        var segmentStart = SystemClock.elapsedRealtime()
        var lastTree: String? = null
        var lastExecutedAction: AgentAction? = null
        var stuckCount = 0
        var thinkingUsedForStuck = false
        var forceThinking = false
        var actionFailures = 0
        var iterations = 0
        var pendingSnapshot: PendingSnapshot? = null
        val visionPolicy = VisionFallbackPolicy()
        val searchTracker = SearchContextTracker()
        val waitGuard = ConsecutiveWaitGuard()

        fun endSegment() {
            val now = SystemClock.elapsedRealtime()
            activeMs += (now - segmentStart).coerceAtLeast(0L)
            segmentStart = now
        }

        try {
            while (steps < MAX_STEPS) {
                if (stopRequested) {
                    finishStopped()
                    return
                }
                if (activeMs >= MAX_ACTIVE_MS) {
                    finishError("执行超时（30 分钟），已停止")
                    return
                }
                if (iterations++ >= MAX_ITERATIONS) {
                    finishError("执行循环次数过多，已停止")
                    return
                }
                if (pauseRequested) {
                    pauseRequested = false
                    endSegment()
                    waitForHuman("已暂停，点击「继续」接着执行", speak = false)
                    segmentStart = SystemClock.elapsedRealtime()
                    if (stopRequested) {
                        finishStopped()
                        return
                    }
                    continue
                }

                if (service.isOwnAppForeground()) {
                    finishError(
                        "当前前台是 AI Phone 自己（设置页），已停止以避免修改配置。" +
                            "请先打开目标 App 或回到桌面后再运行。",
                    )
                    return
                }

                // Read settings before capturing so an empty tree can go straight to vision with a
                // fully validated API config (the previous order failed before reading the key).
                val settings = settingsRepository.settings.first()
                val config = ApiConfig(
                    baseUrl = settings.baseUrl.trim(),
                    apiKey = settings.apiKey,
                    model = settings.model.trim(),
                )
                if (config.baseUrl.isBlank() ||
                    config.apiKey.isBlank() ||
                    config.model.isBlank()
                ) {
                    finishError("未配置 API：请在设置页填写 Base URL、API Key 和模型名")
                    return
                }

                val pending = pendingSnapshot
                pendingSnapshot = null
                val nowMillis = SystemClock.elapsedRealtime()
                val freshPending = pending?.takeIf { it.isFresh(nowMillis) }
                if (pending != null && freshPending == null) {
                    AppLog.w(
                        TAG,
                        "丢弃过期 pendingSnapshot age=${nowMillis - pending.capturedAtMillis}ms",
                    )
                }
                var snapshot = freshPending?.snapshot
                    ?: service.captureSnapshot(SNAPSHOT_NODES, allowSelf = false)
                if (snapshot == null || snapshot.nodes.isEmpty()) {
                    when (
                        val vision = captureVisionSnapshot(
                            config = config,
                            settings = settings,
                            trigger = VisionFallbackTrigger.EMPTY_TREE,
                            policy = visionPolicy,
                            preferredPackage = snapshot?.packageName,
                        )
                    ) {
                        is VisionResult.Success -> {
                            snapshot = vision.snapshot
                            history.add(visionHistoryLine(vision.snapshot))
                        }

                        is VisionResult.Failure -> {
                            finishError(emptyTreeMessage(vision.message))
                            return
                        }

                        VisionResult.Disabled -> {
                            finishError(emptyTreeMessage("视觉兜底未开启（可在设置中打开）"))
                            return
                        }

                        VisionResult.BudgetExhausted -> {
                            finishError(emptyTreeMessage("本次任务视觉兜底次数已用完"))
                            return
                        }
                    }
                }
                if (snapshot.nodes.isEmpty()) {
                    finishError(emptyTreeMessage(null))
                    return
                }
                if (snapshot.packageName == service.packageName) {
                    // The debug capture path deliberately allows reading AI Phone's own settings,
                    // but the execution loop must never tap/type into them (it could overwrite the
                    // API config). Require the user to leave the settings screen first.
                    finishError(
                        "当前前台是 AI Phone 自己（设置页），已停止以避免修改配置。" +
                            "请先打开目标 App 或回到桌面后再运行。",
                    )
                    return
                }

                var tree = snapshot.formatForPrompt()
                val sameTree = tree == lastTree
                val previousAction = lastExecutedAction
                val expectsChange = previousAction != null &&
                    previousAction !is AgentAction.Input &&
                    previousAction !is AgentAction.Wait &&
                    previousAction !is AgentAction.AskHuman &&
                    previousAction !is AgentAction.Done

                if (sameTree && expectsChange) {
                    stuckCount++
                    if (stuckCount >= STUCK_PAUSE_THRESHOLD) {
                        val vision = if (visionPolicy.canUse(VisionFallbackTrigger.STUCK)) {
                            captureVisionSnapshot(
                                config = config,
                                settings = settings,
                                trigger = VisionFallbackTrigger.STUCK,
                                policy = visionPolicy,
                                preferredPackage = snapshot.packageName,
                            )
                        } else {
                            VisionResult.BudgetExhausted
                        }
                        when (vision) {
                            is VisionResult.Success -> {
                                history.add(visionHistoryLine(vision.snapshot))
                                snapshot = vision.snapshot
                                tree = snapshot.formatForPrompt()
                                stuckCount = 0
                                thinkingUsedForStuck = false
                                lastTree = tree
                                lastExecutedAction = null
                                visionPolicy.resetStuckCycle()
                                AppLog.i(TAG, "卡死视觉兜底成功，改用视觉树继续")
                            }

                            is VisionResult.Failure -> {
                                endSegment()
                                waitForHuman(
                                    "界面连续 $STUCK_PAUSE_THRESHOLD 步没有变化，可能是点击未生效或页面无响应。" +
                                        "视觉兜底失败：${vision.message}。请手动检查后点击「继续」，或终止任务。",
                                    speak = true,
                                )
                                segmentStart = SystemClock.elapsedRealtime()
                                stuckCount = 0
                                lastTree = null
                                lastExecutedAction = null
                                visionPolicy.resetStuckCycle()
                                if (stopRequested) {
                                    finishStopped()
                                    return
                                }
                                continue
                            }

                            VisionResult.Disabled -> {
                                endSegment()
                                waitForHuman(
                                    "界面连续 $STUCK_PAUSE_THRESHOLD 步没有变化，可能是点击未生效或页面无响应。" +
                                        "视觉兜底未开启。请手动检查后点击「继续」，或终止任务。",
                                    speak = true,
                                )
                                segmentStart = SystemClock.elapsedRealtime()
                                stuckCount = 0
                                lastTree = null
                                lastExecutedAction = null
                                visionPolicy.resetStuckCycle()
                                if (stopRequested) {
                                    finishStopped()
                                    return
                                }
                                continue
                            }

                            VisionResult.BudgetExhausted -> {
                                endSegment()
                                waitForHuman(
                                    "界面连续 $STUCK_PAUSE_THRESHOLD 步没有变化，可能是点击未生效或页面无响应。" +
                                        "本次任务视觉兜底次数已用完。请手动检查后点击「继续」，或终止任务。",
                                    speak = true,
                                )
                                segmentStart = SystemClock.elapsedRealtime()
                                stuckCount = 0
                                lastTree = null
                                lastExecutedAction = null
                                visionPolicy.resetStuckCycle()
                                if (stopRequested) {
                                    finishStopped()
                                    return
                                }
                                continue
                            }
                        }
                    } else {
                        // The first retry repeats the gesture; the second prefers a node-level
                        // ACTION_CLICK, which works when a coordinate tap is swallowed by the app.
                        val retried = executor.retryLastAction(
                            previousAction,
                            snapshot,
                            useNodeAction = stuckCount >= 2,
                        )
                        if (retried) {
                            delay(UI_RECHECK_MS)
                            val retrySnapshot = service.captureSnapshot(
                                SNAPSHOT_NODES,
                                allowSelf = false,
                            )
                            val retryTree = retrySnapshot
                                ?.takeIf { it.nodes.isNotEmpty() }
                                ?.formatForPrompt()
                            if (retryTree != null && retryTree != tree) {
                                lastTree = retryTree
                                stuckCount = 0
                                lastExecutedAction = null
                                OverlayStatusBus.appendStep("界面无变化，已自动重试上一步")
                                AppLog.i(TAG, "界面无变化，重试上一步后已刷新")
                                continue
                            }
                        }
                    }
                } else {
                    stuckCount = 0
                    thinkingUsedForStuck = false
                    visionPolicy.resetStuckCycle()
                }
                lastTree = tree

                val autoThinking = settings.autoThinkingOnStuck &&
                    (
                        forceThinking ||
                            (
                                !thinkingUsedForStuck &&
                                    (
                                        stuckCount >= STUCK_THRESHOLD ||
                                            actionFailures >= MAX_ACTION_FAILURES
                                        )
                                )
                        )
                val thinking = autoThinking || !settings.thinkingDisabledByDefault
                if (autoThinking) {
                    forceThinking = false
                    thinkingUsedForStuck = true
                    AppLog.i(TAG, "连续步骤无变化，单次开启思考模式")
                }

                val messages = listOf(
                    ChatMessage(role = "system", content = AgentPrompt.SYSTEM_PROMPT),
                    ChatMessage(
                        role = "user",
                        content = AgentPrompt.buildUserMessage(
                            goal,
                            history,
                            tree,
                            stuckHint = stuckCount > 0,
                            visionHint = snapshot.source == "vision",
                        ),
                    ),
                )

                var parsed: AgentAction? = null
                var lastError: String? = null
                var attemptThinking = thinking
                for (attempt in 1..MAX_MODEL_ATTEMPTS) {
                    if (stopRequested) {
                        finishStopped()
                        return
                    }
                    val startedAt = SystemClock.elapsedRealtime()
                    val result = openAiClient.complete(
                        config = config,
                        messages = messages,
                        maxTokens = MAX_TOKENS,
                        thinking = attemptThinking,
                    )
                    val latencyMs = SystemClock.elapsedRealtime() - startedAt
                    val failure = result.exceptionOrNull()
                    if (failure != null) {
                        lastError = failure.message ?: failure.javaClass.simpleName
                        AppLog.w(
                            TAG,
                            "第 $attempt 次模型请求失败 ${latencyMs}ms: $lastError",
                        )
                        if (attempt < MAX_MODEL_ATTEMPTS) delay(RETRY_DELAY_MS)
                        continue
                    }

                    val content = result.getOrNull().orEmpty()
                    parsed = AgentAction.parse(content)
                    AppLog.i(
                        TAG,
                        "step=$steps attempt=$attempt thinking=$attemptThinking " +
                            "latency=${latencyMs}ms action=${actionLogName(parsed)}",
                    )
                    if (parsed != null) break
                    lastError = "无法解析模型输出：${content.take(MAX_ERROR_PREVIEW)}"
                    AppLog.w(TAG, lastError)
                    if (attemptThinking) {
                        // Reasoning models can spend the whole budget on reasoning_content and return
                        // no JSON at all. Fall back to non-thinking for the remaining attempts.
                        attemptThinking = false
                        AppLog.w(TAG, "思考模式未返回 JSON，改用非思考模式重试")
                    }
                    if (attempt < MAX_MODEL_ATTEMPTS) delay(RETRY_DELAY_MS)
                }

                if (parsed == null) {
                    finishError(
                        "模型连续返回无法解析的动作（${lastError ?: "未知原因"}），已停止",
                    )
                    return
                }

                val activeSearch = searchTracker.active(snapshot.packageName)
                val action = SearchChoicePromoter.promote(
                    action = parsed,
                    snapshot = snapshot,
                    afterSearchInput = activeSearch != null,
                    context = activeSearch,
                )
                if (action !== parsed) {
                    AppLog.i(TAG, "搜索结果存在多个候选，自动转为 choose")
                }
                if (action !is AgentAction.Wait) {
                    waitGuard.reset()
                }
                when (action) {
                    is AgentAction.Done -> {
                        searchTracker.clear()
                        narrateDone(settings, action.summary)
                        finishDone(action.summary)
                        return
                    }

                    is AgentAction.AskHuman -> {
                        searchTracker.clear()
                        endSegment()
                        waitForHuman(action.reason, speak = true)
                        segmentStart = SystemClock.elapsedRealtime()
                        if (stopRequested) {
                            finishStopped()
                            return
                        }
                        continue
                    }

                    is AgentAction.Choose -> {
                        searchTracker.clear()
                        val candidates = CandidateResolver.build(action.ids, snapshot)
                        if (candidates.size < 2) {
                            endSegment()
                            waitForHuman(
                                "模型请求从候选中选择，但当前界面只有 ${candidates.size} 个有效候选。" +
                                    "请手动点击目标后点击「继续」。",
                                speak = true,
                            )
                            segmentStart = SystemClock.elapsedRealtime()
                            if (stopRequested) {
                                finishStopped()
                                return
                            }
                            continue
                        }
                        service.overlay?.showTaskPanel()
                        if (service.overlay?.isVisible != true) {
                            val message = "找到 ${candidates.size} 个候选，但悬浮层不可用，" +
                                "无法显示选择按钮；请开启悬浮球后重试。"
                            tts.speak("找到 ${candidates.size} 个结果，但悬浮层不可用，请开启悬浮球后重试")
                            finishError(message)
                            return
                        }
                        endSegment()
                        val outcome = waitForChoice(
                            reason = action.reason,
                            candidates = candidates,
                            goal = goal,
                            currentStep = steps,
                            settings = settings,
                        )
                        segmentStart = SystemClock.elapsedRealtime()
                        when (outcome) {
                            is ChoiceOutcome.Executed -> {
                                steps = outcome.step
                                lastExecutedAction = outcome.action
                                lastTree = outcome.snapshot.formatForPrompt()
                                if (outcome.success) {
                                    actionFailures = 0
                                } else {
                                    actionFailures++
                                    AppLog.w(TAG, "候选点击失败（连续 $actionFailures 次）: ${outcome.line}")
                                }
                                history.add(outcome.line)
                                if (!outcome.success && actionFailures >= MAX_ACTION_FAILURES) {
                                    actionFailures = 0
                                    forceThinking = settings.autoThinkingOnStuck
                                    endSegment()
                                    waitForHuman(
                                        "连续动作执行失败，请检查界面后点击「继续」重试",
                                        speak = true,
                                    )
                                    segmentStart = SystemClock.elapsedRealtime()
                                }
                                if (stopRequested) {
                                    finishStopped()
                                    return
                                }
                                continue
                            }

                            is ChoiceOutcome.Pause -> {
                                endSegment()
                                waitForHuman(outcome.reason, speak = true)
                                segmentStart = SystemClock.elapsedRealtime()
                                if (stopRequested) {
                                    finishStopped()
                                    return
                                }
                                continue
                            }

                            is ChoiceOutcome.Fatal -> {
                                finishError(outcome.message)
                                return
                            }

                            ChoiceOutcome.Stopped -> {
                                if (stopRequested) {
                                    finishStopped()
                                    return
                                }
                                continue
                            }
                        }
                    }

                    else -> Unit
                }

                // Back/Home/OpenApp leave the search flow; a new Input will either start a fresh
                // search context or clear it after the executor resolves the field semantics.
                when (action) {
                    is AgentAction.Input,
                    is AgentAction.OpenApp,
                    AgentAction.Back,
                    AgentAction.Home,
                    -> searchTracker.clear()

                    else -> Unit
                }

                when (val gate = SafetyGate.check(action, snapshot, goal)) {
                    is GateResult.Pause -> {
                        endSegment()
                        waitForHuman(gate.reason, speak = true)
                        segmentStart = SystemClock.elapsedRealtime()
                        if (stopRequested) {
                            finishStopped()
                            return
                        }
                        continue
                    }

                    GateResult.Allow -> Unit
                }

                if (pauseRequested) {
                    pauseRequested = false
                    endSegment()
                    waitForHuman("已暂停，点击「继续」接着执行", speak = false)
                    segmentStart = SystemClock.elapsedRealtime()
                    if (stopRequested) {
                        finishStopped()
                        return
                    }
                    continue
                }

                val executed = try {
                    service.overlay?.setActionPassthrough(true)
                    // Window flag changes reach SurfaceFlinger asynchronously; without this short
                    // settle the gesture can still land on the touchable task panel and open
                    // settings instead of the target app.
                    delay(OVERLAY_PASSTHROUGH_SETTLE_MS)
                    executor.execute(action, snapshot)
                } finally {
                    service.overlay?.setActionPassthrough(false)
                }
                steps++
                lastExecutedAction = executed.action
                when {
                    action is AgentAction.Input -> {
                        val inputAction = executed.action as? AgentAction.Input
                        val searchInputExecuted = executed.success &&
                            inputAction != null &&
                            executed.searchInput
                        val searchQuery = inputAction?.let { executed.originalText ?: it.text }
                        if (searchInputExecuted && searchQuery != null) {
                            searchTracker.start(searchQuery, snapshot.packageName)
                        } else {
                            searchTracker.clear()
                        }
                    }

                    action is AgentAction.Tap ||
                        action is AgentAction.TapXy ||
                        action is AgentAction.Swipe ||
                        action is AgentAction.Wait -> searchTracker.consumeAction()

                    else -> searchTracker.clear()
                }
                waitGuard.observe(action, executed.success)
                val line = historyLine(steps, executed, snapshot)
                history.add(line)
                if (executed.success) {
                    narrateAction(settings, executed.action, snapshot)
                }

                if (executed.success) {
                    actionFailures = 0
                } else {
                    actionFailures++
                    AppLog.w(TAG, "动作执行失败（连续 $actionFailures 次）: $line")
                }

                updateState {
                    it.copy(
                        step = steps,
                        lastAction = line,
                        message = if (executed.success) "执行中" else "动作执行失败",
                    )
                }
                OverlayStatusBus.appendStep(line)
                OverlayStatusBus.update(
                    mode = OverlayMode.RUNNING,
                    title = "执行中 $steps/$MAX_STEPS",
                    detail = line,
                )

                // Map search results can appear asynchronously after the model taps the search
                // submit button. Wait once, then hand a fresh result tree to the next iteration so
                // the local candidate promotion sees all branches instead of only the first one.
                if (executed.success &&
                    activeSearch != null &&
                    isSearchSubmitTap(action, snapshot)
                ) {
                    delay(SEARCH_SETTLE_MS)
                    val settled = service.captureSnapshot(SNAPSHOT_NODES, allowSelf = false)
                    if (settled != null && settled.nodes.isNotEmpty()) {
                        pendingSnapshot = PendingSnapshot(
                            snapshot = settled,
                            capturedAtMillis = SystemClock.elapsedRealtime(),
                        )
                        AppLog.i(
                            TAG,
                            "搜索提交后等待 ${SEARCH_SETTLE_MS}ms，已刷新结果树 " +
                                "nodes=${settled.nodes.size}",
                        )
                    }
                }

                if (!executed.success) {
                    val nodeMissing = isNodeMissing(action, snapshot)
                    var visionFailure: String? = null
                    if (nodeMissing || actionFailures >= MAX_ACTION_FAILURES) {
                        when (
                            val vision = captureVisionSnapshot(
                                config = config,
                                settings = settings,
                                trigger = VisionFallbackTrigger.ACTION_FAILURE,
                                policy = visionPolicy,
                                preferredPackage = snapshot.packageName,
                            )
                        ) {
                            is VisionResult.Success -> {
                                pendingSnapshot = PendingSnapshot(
                                    snapshot = vision.snapshot,
                                    capturedAtMillis = SystemClock.elapsedRealtime(),
                                )
                                history.add(visionHistoryLine(vision.snapshot))
                                actionFailures = 0
                                forceThinking = settings.autoThinkingOnStuck
                                AppLog.i(TAG, "动作失败视觉兜底成功，下一轮使用视觉树")
                                continue
                            }

                            is VisionResult.Failure -> visionFailure = vision.message
                            VisionResult.Disabled -> visionFailure = "视觉兜底未开启"
                            VisionResult.BudgetExhausted -> visionFailure =
                                "本次任务视觉兜底次数已用完"
                        }
                    }
                    if (actionFailures >= MAX_ACTION_FAILURES) {
                        actionFailures = 0
                        forceThinking = settings.autoThinkingOnStuck
                        endSegment()
                        waitForHuman(
                            "连续动作执行失败，请检查界面后点击「继续」重试" +
                                visionFailureSuffix(visionFailure),
                            speak = true,
                        )
                        segmentStart = SystemClock.elapsedRealtime()
                        if (stopRequested) {
                            finishStopped()
                            return
                        }
                    }
                }

                if (waitGuard.reachedThreshold()) {
                    waitGuard.reset()
                    val vision = if (visionPolicy.canUse(VisionFallbackTrigger.WAIT_LOOP)) {
                        captureVisionSnapshot(
                            config = config,
                            settings = settings,
                            trigger = VisionFallbackTrigger.WAIT_LOOP,
                            policy = visionPolicy,
                            preferredPackage = snapshot.packageName,
                        )
                    } else {
                        VisionResult.BudgetExhausted
                    }
                    when (vision) {
                        is VisionResult.Success -> {
                            pendingSnapshot = PendingSnapshot(
                                snapshot = vision.snapshot,
                                capturedAtMillis = SystemClock.elapsedRealtime(),
                            )
                            history.add(visionHistoryLine(vision.snapshot))
                            AppLog.i(TAG, "连续等待无进展，视觉兜底成功，改用视觉树继续")
                            continue
                        }

                        is VisionResult.Failure -> {
                            endSegment()
                            waitForHuman(
                                "连续等待无进展，视觉兜底失败：${vision.message}，" +
                                    "请手动检查后继续",
                                speak = true,
                            )
                            segmentStart = SystemClock.elapsedRealtime()
                            if (stopRequested) {
                                finishStopped()
                                return
                            }
                            continue
                        }

                        VisionResult.Disabled -> {
                            endSegment()
                            waitForHuman(
                                "连续等待无进展，视觉兜底未开启，请手动检查后继续",
                                speak = true,
                            )
                            segmentStart = SystemClock.elapsedRealtime()
                            if (stopRequested) {
                                finishStopped()
                                return
                            }
                            continue
                        }

                        VisionResult.BudgetExhausted -> {
                            endSegment()
                            waitForHuman(
                                "连续等待无进展，本次任务视觉兜底次数已用完，" +
                                    "请手动检查后继续",
                                speak = true,
                            )
                            segmentStart = SystemClock.elapsedRealtime()
                            if (stopRequested) {
                                finishStopped()
                                return
                            }
                            continue
                        }
                    }
                }
            }

            finishError("已达到最多 $MAX_STEPS 步仍未完成，请调整目标后重试")
        } catch (error: CancellationException) {
            if (stopRequested) {
                finishStopped()
            } else {
                throw error
            }
        } catch (error: Exception) {
            AppLog.e(TAG, "执行异常: ${error.message}", error)
            finishError("执行异常：${error.message ?: error.javaClass.simpleName}")
        } finally {
            service.endRun()
            service.hideImeIfVisible()
            tts.shutdownAfterSpeech()
            runJob = null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Choice / human pause / terminal states

    /**
     * Shows the candidates, speaks the numbered prompt and suspends. After a valid selection it
     * re-captures the page, relocates the chosen node, runs SafetyGate, taps, increments the step
     * and returns the history line for the caller to append.
     */
    private suspend fun waitForChoice(
        reason: String,
        candidates: List<AgentCandidate>,
        goal: String,
        currentStep: Int,
        settings: AppSettings,
    ): ChoiceOutcome {
        if (stopRequested) return ChoiceOutcome.Stopped
        val signal = CompletableDeferred<Int>()
        choiceSignal = signal
        updateState {
            it.copy(
                status = AgentStatus.WAITING_CHOICE,
                candidates = candidates,
                message = reason.ifBlank { "请选择第几个" },
            )
        }
        OverlayStatusBus.update(
            mode = OverlayMode.WAITING_CHOICE,
            title = "请选择 1-${candidates.size}",
            detail = reason.ifBlank { choiceSummary(candidates) },
        )
        OverlayStatusBus.appendStep("候选：${choiceSummary(candidates)}")
        service.overlay?.showTaskPanel()
        if (service.overlay?.isVisible != true) {
            choiceSignal = null
            updateState {
                it.copy(status = AgentStatus.RUNNING, candidates = emptyList())
            }
            tts.speak("悬浮层不可用，无法显示候选，请开启悬浮球后重试")
            return ChoiceOutcome.Fatal(
                "找到 ${candidates.size} 个候选，但悬浮层不可用，无法显示选择按钮；" +
                    "请开启悬浮球后重试。",
            )
        }
        tts.speak("找到 ${candidates.size} 个结果，请选择第几个：${choiceSummary(candidates)}")
        AppLog.i(TAG, "WAITING_CHOICE reason=$reason count=${candidates.size}")

        val number = try {
            signal.await()
        } finally {
            if (choiceSignal === signal) choiceSignal = null
        }
        if (stopRequested) {
            updateState { it.copy(candidates = emptyList()) }
            return ChoiceOutcome.Stopped
        }
        val chosen = candidates.getOrNull(number - 1)
            ?: run {
                updateState {
                    it.copy(status = AgentStatus.RUNNING, candidates = emptyList())
                }
                return ChoiceOutcome.Pause("选择无效，请重新选择")
            }

        updateState {
            it.copy(
                status = AgentStatus.RUNNING,
                candidates = emptyList(),
                message = "已选择 ${chosen.number}，正在执行",
            )
        }
        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "执行中 $currentStep/$MAX_STEPS",
            detail = "已选择 ${chosen.number} ${chosen.label}",
        )

        val refreshed = service.captureSnapshot(SNAPSHOT_NODES, allowSelf = false)
        if (refreshed == null || refreshed.nodes.isEmpty()) {
            return ChoiceOutcome.Pause(
                "选择后无法读取当前界面，请手动点击目标后点击「继续」。",
            )
        }
        if (refreshed.packageName == service.packageName) {
            return ChoiceOutcome.Pause(
                "选择后前台变成了 AI Phone 设置页，请回到目标 App 后点击「继续」。",
            )
        }
        val target = CandidateResolver.relocate(chosen, refreshed)
            ?: return ChoiceOutcome.Pause(
                "选择后界面已变化，找不到「${chosen.label.take(HISTORY_TEXT_LIMIT)}」，" +
                    "请手动点击目标后点击「继续」。",
            )
        when (val gate = SafetyGate.check(AgentAction.Tap(target.index), refreshed, goal)) {
            is GateResult.Pause -> return ChoiceOutcome.Pause(gate.reason)
            GateResult.Allow -> Unit
        }

        val executed = try {
            service.overlay?.setActionPassthrough(true)
            delay(OVERLAY_PASSTHROUGH_SETTLE_MS)
            executor.execute(AgentAction.Tap(target.index), refreshed)
        } finally {
            service.overlay?.setActionPassthrough(false)
        }
        val step = currentStep + 1
        val line = historyChoiceLine(step, chosen, candidates.size, target, executed.success)
        updateState {
            it.copy(
                step = step,
                lastAction = line,
                message = if (executed.success) "执行中" else "动作执行失败",
            )
        }
        OverlayStatusBus.appendStep(line)
        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "执行中 $step/$MAX_STEPS",
            detail = line,
        )
        if (executed.success) {
            narrateAction(settings, executed.action, refreshed)
        }
        return ChoiceOutcome.Executed(
            step = step,
            line = line,
            action = executed.action,
            snapshot = refreshed,
            success = executed.success,
        )
    }

    private suspend fun waitForHuman(reason: String, speak: Boolean) {
        if (stopRequested) return
        val signal = CompletableDeferred<Unit>()
        resumeSignal = signal
        updateState {
            it.copy(
                status = AgentStatus.WAITING_HUMAN,
                candidates = emptyList(),
                message = reason,
            )
        }
        OverlayStatusBus.update(
            mode = OverlayMode.WAITING_HUMAN,
            title = "等待人工确认",
            detail = reason,
        )
        OverlayStatusBus.appendStep("暂停：$reason")
        if (speak) tts.speak(reason)
        AppLog.i(TAG, "WAITING_HUMAN: $reason")

        try {
            signal.await()
        } finally {
            if (resumeSignal === signal) resumeSignal = null
        }

        if (!stopRequested) {
            updateState {
                it.copy(
                    status = AgentStatus.RUNNING,
                    message = "已确认，继续执行",
                )
            }
            OverlayStatusBus.update(
                mode = OverlayMode.RUNNING,
                title = "执行中 ${_state.value.step}/$MAX_STEPS",
                detail = "已确认，继续执行",
            )
            OverlayStatusBus.appendStep("继续执行")
            AppLog.i(TAG, "从 WAITING_HUMAN 恢复")
        }
    }

    private fun finishDone(summary: String) {
        updateState {
            it.copy(
                status = AgentStatus.DONE,
                lastAction = "done",
                message = summary,
                candidates = emptyList(),
            )
        }
        OverlayStatusBus.update(
            mode = OverlayMode.DONE,
            title = "已完成",
            detail = summary,
        )
        OverlayStatusBus.appendStep("完成：$summary")
        AppLog.i(TAG, "Agent 完成 steps=${_state.value.step} summary=${summary.take(120)}")
    }

    private fun finishError(message: String) {
        updateState {
            it.copy(
                status = AgentStatus.ERROR,
                message = message,
                candidates = emptyList(),
            )
        }
        OverlayStatusBus.update(
            mode = OverlayMode.ERROR,
            title = "执行失败",
            detail = message,
        )
        OverlayStatusBus.appendStep("失败：$message")
        tts.speak("任务执行失败，请查看悬浮面板")
        AppLog.e(TAG, "Agent 失败: $message")
    }

    private fun finishStopped() {
        updateState {
            it.copy(
                status = AgentStatus.IDLE,
                message = "已终止",
                candidates = emptyList(),
            )
        }
        OverlayStatusBus.update(
            mode = OverlayMode.IDLE,
            title = "已终止",
            detail = _state.value.goal,
        )
        OverlayStatusBus.appendStep("任务已终止")
        AppLog.i(TAG, "Agent 已终止")
    }

    // ---------------------------------------------------------------------------------------------
    // Vision fallback

    private suspend fun captureVisionSnapshot(
        config: ApiConfig,
        settings: AppSettings,
        trigger: VisionFallbackTrigger,
        policy: VisionFallbackPolicy,
        preferredPackage: String?,
    ): VisionResult {
        if (!settings.visionFallback) return VisionResult.Disabled
        if (!policy.canUse(trigger)) return VisionResult.BudgetExhausted

        val metrics = service.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        if (width <= 0 || height <= 0) {
            return VisionResult.Failure("无法获取屏幕尺寸")
        }
        val packageName = (preferredPackage ?: service.activePackageName())
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return VisionResult.Failure("无法确认前台应用")

        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "视觉兜底",
            detail = "正在截屏…",
        )
        val shot = try {
            val overlay = service.overlay
            if (overlay != null) {
                overlay.withOverlaysHidden {
                    service.captureScreenshot(VISION_MAX_WIDTH, VISION_QUALITY)
                }
            } else {
                service.captureScreenshot(VISION_MAX_WIDTH, VISION_QUALITY)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return VisionResult.Failure(
                "截屏异常：${error.message ?: error.javaClass.simpleName}",
            )
        }
        val screenshot = when (shot) {
            is ScreenshotResult.Success -> shot
            is ScreenshotResult.Failure -> return VisionResult.Failure(shot.message)
        }
        if (screenshot.black) {
            // FLAG_SECURE/advanced-protection frames must never be uploaded.
            return VisionResult.Failure(
                "截图全黑（可能受 FLAG_SECURE/高级保护保护），视觉兜底不可用",
            )
        }
        val packageBeforeVision = service.activePackageName()
        if (packageBeforeVision.isNullOrBlank() || packageBeforeVision != packageName) {
            return VisionResult.Failure(
                "前台应用已变化（$packageName → ${packageBeforeVision ?: "未知"}），" +
                    "视觉兜底已取消",
            )
        }

        policy.onUsed(trigger)
        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "视觉兜底",
            detail = "正在识别截图…",
        )
        // Tell the model the dimensions of the JPEG it actually receives. Passing the display
        // metrics here made models estimate pixel centres on the scaled image and divide by the
        // display width (e.g. 720/1080), shifting every coordinate up-left. Coordinates are
        // normalized 0..999, so the parser still maps them onto the real display below.
        val result = openAiClient.describeScreenshot(
            config = config,
            jpeg = screenshot.jpeg,
            width = screenshot.width,
            height = screenshot.height,
            maxTokens = VISION_MAX_TOKENS,
        )
        AppLog.i(
            TAG,
            "视觉截图尺寸 jpeg=${screenshot.width}x${screenshot.height} " +
                "screen=${width}x$height",
        )
        val text = result.getOrNull()?.trim().orEmpty()
        val error = result.exceptionOrNull()
        if (error != null) {
            return VisionResult.Failure("视觉识别失败：${error.message ?: "未知错误"}")
        }
        if (text.isEmpty()) {
            return VisionResult.Failure("视觉模型返回为空")
        }
        val packageAfterVision = service.activePackageName()
        if (packageAfterVision.isNullOrBlank()) {
            return VisionResult.Failure("识别完成后无法确认前台应用")
        }
        if (packageAfterVision != packageName) {
            return VisionResult.Failure(
                "识别完成后前台应用已变化（$packageName → $packageAfterVision），请重新抓取",
            )
        }
        val parsed = VisionTreeParser.parse(text, width, height, packageName)
            ?: return VisionResult.Failure("视觉模型未识别到有效界面元素")
        OverlayStatusBus.update(
            mode = OverlayMode.RUNNING,
            title = "视觉兜底",
            detail = "识别 ${parsed.nodes.size} 个元素",
        )
        OverlayStatusBus.appendStep(visionHistoryLine(parsed))
        AppLog.i(TAG, "视觉兜底成功 trigger=$trigger nodes=${parsed.nodes.size}")
        return VisionResult.Success(parsed)
    }

    private fun emptyTreeMessage(visionDetail: String?): String {
        val base = "无法读取当前界面（空树）。请确认目标 App 在前台，" +
            "必要时关闭高级保护、启用微信兼容或 Shizuku 增强。"
        return if (visionDetail.isNullOrBlank()) {
            base
        } else {
            "$base\n视觉兜底失败：$visionDetail"
        }
    }

    private fun visionHistoryLine(snapshot: ScreenSnapshot): String =
        "视觉兜底：识别 ${snapshot.nodes.size} 个元素"

    private fun visionFailureSuffix(message: String?): String =
        if (message.isNullOrBlank()) "" else "；视觉兜底失败：$message"

    // ---------------------------------------------------------------------------------------------
    // Helpers

    /**
     * Enqueues a short neural-TTS narration for a successfully executed action. Only runs when the
     * user enabled narration and the on-device model is installed; [NeuralTtsPlayer.speak] never
     * blocks, so the agent's step timing and history stay untouched.
     */
    private fun narrateAction(
        settings: AppSettings,
        action: AgentAction,
        snapshot: ScreenSnapshot,
    ) {
        if (!settings.voiceNarrationEnabled) return
        val app = service.application as? AiPhoneApp ?: return
        if (!app.ttsModelManager.isReady()) return
        val text = VoiceNarration.describe(action, snapshot) ?: return
        app.neuralTts.speak(text)
    }

    private fun narrateDone(settings: AppSettings, summary: String) {
        if (!settings.voiceNarrationEnabled) return
        val app = service.application as? AiPhoneApp ?: return
        if (!app.ttsModelManager.isReady()) return
        app.neuralTts.speak(VoiceNarration.describeDone(summary))
    }

    private fun isActiveStatus(status: AgentStatus): Boolean =
        status == AgentStatus.RUNNING ||
            status == AgentStatus.WAITING_HUMAN ||
            status == AgentStatus.WAITING_CHOICE

    private fun isNodeMissing(action: AgentAction, snapshot: ScreenSnapshot): Boolean =
        when (action) {
            is AgentAction.Tap -> action.id != null &&
                snapshot.nodes.none { it.index == action.id }

            is AgentAction.Input -> action.id != null &&
                snapshot.nodes.none { it.index == action.id }

            else -> false
        }

    /** True for a tap on a "搜索"/"Search" submit control in the current snapshot. */
    private fun isSearchSubmitTap(action: AgentAction, snapshot: ScreenSnapshot): Boolean {
        if (action !is AgentAction.Tap) return false
        val id = action.id ?: return false
        val label = snapshot.nodes.firstOrNull { it.index == id }?.text.orEmpty()
        if (label.isBlank()) return false
        return label.contains("搜索") || label.contains("search", ignoreCase = true)
    }

    private fun choiceSummary(candidates: List<AgentCandidate>): String =
        candidates.take(CandidateResolver.MAX_CANDIDATES).joinToString("，") { candidate ->
            "${candidate.number} ${candidate.label.replace(Regex("\\s+"), " ").take(20)}"
        }

    private fun updateState(transform: (AgentUiState) -> AgentUiState) {
        _state.update(transform)
        service.overlay?.setAgentState(_state.value)
    }

    private fun historyLine(
        step: Int,
        execution: ActionExecution,
        snapshot: ScreenSnapshot,
    ): String {
        val status = if (execution.success) "" else "失败 "
        val action = execution.action
        val body = when (action) {
            is AgentAction.Tap -> {
                val label = action.id?.let { id ->
                    snapshot.nodes.firstOrNull { it.index == id }?.text
                }.orEmpty()
                "tap [${action.id}] ${label.replace(Regex("\\s+"), " ").take(HISTORY_TEXT_LIMIT)}"
            }

            is AgentAction.TapXy ->
                "tap_xy (${action.xNorm},${action.yNorm})"

            is AgentAction.Input -> {
                val written = action.text.replace(Regex("\\s+"), " ").take(HISTORY_TEXT_LIMIT)
                val original = execution.originalText
                val pinyinNote = if (execution.pinyinConverted && original != null) {
                    " (拼音，原文\"${original.replace(Regex("\\s+"), " ").take(HISTORY_TEXT_LIMIT)}\")"
                } else {
                    ""
                }
                "input [${action.id ?: "-"}] \"$written\"$pinyinNote"
            }

            is AgentAction.Choose ->
                "choose ${action.ids.joinToString("/")} " +
                    action.reason.replace(Regex("\\s+"), " ").take(HISTORY_TEXT_LIMIT)

            is AgentAction.Swipe ->
                "swipe (${action.fromX},${action.fromY})->(${action.toX},${action.toY})"

            AgentAction.Back -> "back"
            AgentAction.Home -> "home"
            is AgentAction.OpenApp -> "open_app ${action.pkg}"
            is AgentAction.Wait -> "wait ${action.ms}ms"
            is AgentAction.AskHuman -> "ask_human ${action.reason.take(HISTORY_TEXT_LIMIT)}"
            is AgentAction.Done -> "done ${action.summary.take(HISTORY_TEXT_LIMIT)}"
        }
        return "Step$step: $status$body"
    }

    private fun historyChoiceLine(
        step: Int,
        chosen: AgentCandidate,
        total: Int,
        target: UiNode,
        success: Boolean,
    ): String {
        val status = if (success) "" else "失败 "
        val label = target.text.ifBlank { chosen.label }
            .replace(Regex("\\s+"), " ")
            .take(HISTORY_TEXT_LIMIT)
        return "Step$step: ${status}choose ${chosen.number}/$total [id=${target.index}] $label"
    }

    /** Logs action type/id only; input text and message contents stay out of logs. */
    private fun actionLogName(action: AgentAction?): String = when (action) {
        null -> "unparsed"
        is AgentAction.Tap -> "tap[id=${action.id}]"
        is AgentAction.TapXy -> "tap_xy(${action.xNorm},${action.yNorm})"
        is AgentAction.Input -> "input[id=${action.id} len=${action.text.length}]"
        is AgentAction.Choose -> "choose(ids=${action.ids.joinToString("/")})"
        is AgentAction.Swipe -> "swipe"
        AgentAction.Back -> "back"
        AgentAction.Home -> "home"
        is AgentAction.OpenApp -> "open_app(${action.pkg})"
        is AgentAction.Wait -> "wait(${action.ms})"
        is AgentAction.AskHuman -> "ask_human"
        is AgentAction.Done -> "done"
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            Handler(Looper.getMainLooper()).post(block)
        }
    }

    private sealed interface ChoiceOutcome {
        data class Executed(
            val step: Int,
            val line: String,
            val action: AgentAction,
            val snapshot: ScreenSnapshot,
            val success: Boolean,
        ) : ChoiceOutcome

        data class Pause(val reason: String) : ChoiceOutcome
        data class Fatal(val message: String) : ChoiceOutcome
        data object Stopped : ChoiceOutcome
    }

    private sealed interface VisionResult {
        data class Success(val snapshot: ScreenSnapshot) : VisionResult
        data class Failure(val message: String) : VisionResult
        data object Disabled : VisionResult
        data object BudgetExhausted : VisionResult
    }

    companion object {
        const val MAX_STEPS = 999

        private const val TAG = "Agent"
        private const val MAX_ACTIVE_MS = 30 * 60 * 1000L
        private const val MAX_ITERATIONS = 1500
        private const val MAX_MODEL_ATTEMPTS = 3
        private const val MAX_ACTION_FAILURES = 2
        private const val MAX_TOKENS = 192
        private const val SNAPSHOT_NODES = 80
        private const val STUCK_THRESHOLD = 2
        private const val STUCK_PAUSE_THRESHOLD = 3
        private const val UI_RECHECK_MS = 700L
        private const val SEARCH_SETTLE_MS = 900L
        private const val OVERLAY_PASSTHROUGH_SETTLE_MS = 150L
        private const val RETRY_DELAY_MS = 300L
        private const val HISTORY_TEXT_LIMIT = 40
        private const val MAX_ERROR_PREVIEW = 120
        private const val VISION_MAX_WIDTH = 720
        private const val VISION_QUALITY = 70
        private const val VISION_MAX_TOKENS = 2048
    }
}
