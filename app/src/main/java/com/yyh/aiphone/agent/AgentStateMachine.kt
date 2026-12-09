package com.yyh.aiphone.agent

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.service.AccessibilityActionExecutor
import com.yyh.aiphone.service.TtsSpeaker
import com.yyh.aiphone.service.TriggerAccessibilityService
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

enum class AgentStatus { IDLE, RUNNING, WAITING_HUMAN, DONE, ERROR }

data class AgentUiState(
    val status: AgentStatus = AgentStatus.IDLE,
    val goal: String = "",
    val step: Int = 0,
    val maxSteps: Int = AgentStateMachine.MAX_STEPS,
    val lastAction: String = "",
    val message: String = "",
)

/**
 * Owns one agent run: capture → model → safety gate → action → repeat.
 *
 * The machine lives for the lifetime of the accessibility service. A run keeps its goal and step
 * history in local state while [WAITING_HUMAN], so [resume] continues from the same task instead of
 * rebuilding it. Every terminal state calls `endRun()` in a `finally` block, restoring the IDLE
 * accessibility configuration/SST even when the coroutine is cancelled.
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
        if (_state.value.status == AgentStatus.RUNNING ||
            _state.value.status == AgentStatus.WAITING_HUMAN ||
            runJob?.isActive == true
        ) {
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
        if (_state.value.status == AgentStatus.RUNNING ||
            _state.value.status == AgentStatus.WAITING_HUMAN ||
            runJob?.isActive == true
        ) {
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

    fun stop() = runOnMain {
        val status = _state.value.status
        if (status != AgentStatus.RUNNING && status != AgentStatus.WAITING_HUMAN) {
            return@runOnMain
        }
        stopRequested = true
        pauseRequested = false
        resumeSignal?.complete(Unit)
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

                val snapshot = service.captureSnapshot(SNAPSHOT_NODES, allowSelf = false)
                if (snapshot == null || snapshot.nodes.isEmpty()) {
                    finishError(
                        "无法读取当前界面（空树）。请确认目标 App 在前台，" +
                            "必要时关闭高级保护、启用微信兼容或 Shizuku 增强。",
                    )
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

                val tree = snapshot.formatForPrompt()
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
                        endSegment()
                        waitForHuman(
                            "界面连续 $STUCK_PAUSE_THRESHOLD 步没有变化，可能是点击未生效或页面无响应。" +
                                "请手动检查后点击「继续」，或终止任务。",
                            speak = true,
                        )
                        segmentStart = SystemClock.elapsedRealtime()
                        stuckCount = 0
                        lastTree = null
                        lastExecutedAction = null
                        if (stopRequested) {
                            finishStopped()
                            return
                        }
                        continue
                    }

                    if (previousAction != null) {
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

                when (parsed) {
                    is AgentAction.Done -> {
                        finishDone(parsed.summary)
                        return
                    }

                    is AgentAction.AskHuman -> {
                        endSegment()
                        waitForHuman(parsed.reason, speak = true)
                        segmentStart = SystemClock.elapsedRealtime()
                        if (stopRequested) {
                            finishStopped()
                            return
                        }
                        continue
                    }

                    else -> Unit
                }

                when (val gate = SafetyGate.check(parsed, snapshot, goal)) {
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
                    executor.execute(parsed, snapshot)
                } finally {
                    service.overlay?.setActionPassthrough(false)
                }
                steps++
                lastExecutedAction = parsed
                val line = historyLine(steps, parsed, snapshot, executed)
                history.add(line)

                if (executed) {
                    actionFailures = 0
                } else {
                    actionFailures++
                    AppLog.w(TAG, "动作执行失败（连续 $actionFailures 次）: $line")
                }

                updateState {
                    it.copy(
                        step = steps,
                        lastAction = line,
                        message = if (executed) "执行中" else "动作执行失败",
                    )
                }
                OverlayStatusBus.appendStep(line)
                OverlayStatusBus.update(
                    mode = OverlayMode.RUNNING,
                    title = "执行中 $steps/$MAX_STEPS",
                    detail = line,
                )

                if (!executed && actionFailures >= MAX_ACTION_FAILURES) {
                    actionFailures = 0
                    forceThinking = settings.autoThinkingOnStuck
                    endSegment()
                    waitForHuman(
                        "连续动作执行失败，请检查界面后点击「继续」重试",
                        speak = true,
                    )
                    segmentStart = SystemClock.elapsedRealtime()
                    if (stopRequested) {
                        finishStopped()
                        return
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
    // Human pause / terminal states

    private suspend fun waitForHuman(reason: String, speak: Boolean) {
        if (stopRequested) return
        val signal = CompletableDeferred<Unit>()
        resumeSignal = signal
        updateState {
            it.copy(
                status = AgentStatus.WAITING_HUMAN,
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
    // Helpers

    private fun updateState(transform: (AgentUiState) -> AgentUiState) {
        _state.update(transform)
        service.overlay?.setAgentState(_state.value)
    }

    private fun historyLine(
        step: Int,
        action: AgentAction,
        snapshot: ScreenSnapshot,
        success: Boolean,
    ): String {
        val status = if (success) "" else "失败 "
        val body = when (action) {
            is AgentAction.Tap -> {
                val label = action.id?.let { id ->
                    snapshot.nodes.firstOrNull { it.index == id }?.text
                }.orEmpty()
                "tap [${action.id}] ${label.replace(Regex("\\s+"), " ").take(HISTORY_TEXT_LIMIT)}"
            }

            is AgentAction.TapXy ->
                "tap_xy (${action.xNorm},${action.yNorm})"

            is AgentAction.Input ->
                "input [${action.id ?: "-"}] " +
                    "\"${action.text.replace(Regex("\\s+"), " ").take(HISTORY_TEXT_LIMIT)}\""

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

    /** Logs action type/id only; input text and message contents stay out of logs. */
    private fun actionLogName(action: AgentAction?): String = when (action) {
        null -> "unparsed"
        is AgentAction.Tap -> "tap[id=${action.id}]"
        is AgentAction.TapXy -> "tap_xy(${action.xNorm},${action.yNorm})"
        is AgentAction.Input -> "input[id=${action.id} len=${action.text.length}]"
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
        private const val OVERLAY_PASSTHROUGH_SETTLE_MS = 150L
        private const val RETRY_DELAY_MS = 300L
        private const val HISTORY_TEXT_LIMIT = 40
        private const val MAX_ERROR_PREVIEW = 120
    }
}
