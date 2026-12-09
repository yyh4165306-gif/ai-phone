package com.yyh.aiphone.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.yyh.aiphone.MainActivity
import com.yyh.aiphone.agent.AgentStatus
import com.yyh.aiphone.agent.AgentUiState
import com.yyh.aiphone.agent.ApiConfig
import com.yyh.aiphone.agent.OpenAiClient
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.debug.DiagnosticsExporter
import com.yyh.aiphone.service.AccessibilityScreenCapture
import com.yyh.aiphone.service.ScreenshotResult
import com.yyh.aiphone.service.SelectToSpeakController
import com.yyh.aiphone.service.TriggerAccessibilityService
import com.yyh.aiphone.service.WechatCompatStatus
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Code-built accessibility overlay: a draggable floating ball plus a status panel and a tree-result
 * panel. Everything is a static View (no timers, polling, background wake-ups or network); work
 * happens only after the user taps a button.
 *
 * Windows use [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY], which the accessibility
 * service already owns, so no SYSTEM_ALERT_WINDOW permission, notification or foreground service is
 * needed. Nothing here is focusable, keeping the target app as the active window.
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class FloatingCapsuleManager(private val service: TriggerAccessibilityService) {

    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val prefs = service.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val darkMode = (service.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val density = service.resources.displayMetrics.density

    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleAttached = false

    private var panelView: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelAttached = false
    private var panelStatusDot: View? = null
    private var panelStatusTitle: TextView? = null
    private var panelDetail: TextView? = null
    private var panelFlow: TextView? = null
    private var taskRow: LinearLayout? = null
    private var panelBrandTitle: TextView? = null
    private var panelGrabButton: TextView? = null
    private var panelScreenshotButton: TextView? = null
    private var panelSettingsButton: TextView? = null
    private var panelCloseButton: TextView? = null
    private var panelHint: TextView? = null

    private var agentState: AgentUiState? = null
    private var agentControls: AgentControls? = null
    private val candidateOverlay = CandidateOverlayManager(service) { number ->
        service.chooseCandidate(number)
    }

    private var resultView: View? = null
    private var resultParams: WindowManager.LayoutParams? = null
    private var resultAttached = false
    private var resultText: String = ""

    private var enabled = true
    private var activated = false
    private var autoHideJob: Job? = null
    private var destroyed = false
    private var capturing = false
    private var screenshotting = false
    private var actionPassthrough = false

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false

    init {
        scope.launch {
            OverlayStatusBus.state.collect { state -> setStatus(state) }
        }
    }

    val isVisible: Boolean
        get() = bubbleAttached

    /**
     * Loads the overlay on demand. Never called automatically when the accessibility service
     * connects; the Quick Settings tile or the settings button calls it explicitly.
     */
    fun activate(): Boolean {
        if (destroyed || !enabled) return false
        activated = true
        show()
        scheduleAutoHide()
        return true
    }

    fun hide() {
        if (destroyed) return
        activated = false
        cancelAutoHide()
        candidateOverlay.hide()
        detachResult()
        detachPanel()
        detachBubble()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        cancelAutoHide()
        candidateOverlay.destroy()
        detachResult()
        detachPanel()
        detachBubble()
        bubbleView = null
        bubbleParams = null
        panelView = null
        panelParams = null
        panelStatusDot = null
        panelStatusTitle = null
        panelDetail = null
        panelFlow = null
        taskRow = null
        panelBrandTitle = null
        panelGrabButton = null
        panelScreenshotButton = null
        panelSettingsButton = null
        panelCloseButton = null
        panelHint = null
        agentState = null
        agentControls = null
        resultView = null
        resultParams = null
        scope.cancel()
    }

    /**
     * Only updates the permission. Turning it off removes the overlay immediately; turning it on
     * deliberately does not show anything until [activate] is called.
     */
    fun setEnabled(enabled: Boolean) {
        if (destroyed) return
        this.enabled = enabled
        if (!enabled) hide()
    }

    fun setStatus(state: OverlayState) {
        if (destroyed) return
        val color = bubbleColor(state.mode)
        bubbleView?.background = oval(bubbleFillColor(state.mode))
        panelStatusDot?.background = oval(color)
        panelStatusTitle?.text = state.title
        panelStatusTitle?.setTextColor(color)
        panelDetail?.text = state.detail
        val recent = state.steps.takeLast(MAX_PANEL_STEPS)
        panelFlow?.text = if (recent.isEmpty()) "暂无执行流程" else recent.joinToString("\n")
        applyPanelMode()

        when (state.mode) {
            OverlayMode.RUNNING, OverlayMode.WAITING_HUMAN, OverlayMode.WAITING_CHOICE ->
                cancelAutoHide()
            OverlayMode.IDLE, OverlayMode.DONE, OverlayMode.ERROR ->
                if (activated) scheduleAutoHide()
        }
    }

    /** Resets the auto-hide countdown after any user interaction with the overlay. */
    fun noteInteraction() {
        if (destroyed || !activated) return
        scheduleAutoHide()
    }

    /**
     * Loads the overlay (if needed) and opens the status panel for an agent run. The panel is kept
     * attached while RUNNING/WAITING_HUMAN; the user can still collapse it and keep the bubble.
     */
    fun showTaskPanel() {
        if (destroyed) return
        if (!activated) {
            if (!activate()) return
        } else {
            show()
        }
        attachPanel()
        setStatus(OverlayStatusBus.state.value)
        renderAgentControls()
        applyPanelMode()
        noteInteraction()
    }

    /** Mirrors the agent state into the status panel and the pause/resume/stop row. */
    fun setAgentState(state: AgentUiState) {
        if (destroyed) return
        agentState = state
        renderAgentControls()
        panelDetail?.text = OverlayStatusBus.state.value.detail.ifBlank { state.message }
        if (state.status == AgentStatus.WAITING_CHOICE && state.candidates.isNotEmpty()) {
            candidateOverlay.show(state.candidates)
        } else {
            candidateOverlay.hide()
        }
        applyPanelMode()
    }

    fun setAgentControls(
        onPause: () -> Unit,
        onResume: () -> Unit,
        onChoose: (Int) -> Unit,
        onStop: () -> Unit,
    ) {
        if (destroyed) return
        agentControls = AgentControls(onPause, onResume, onChoose, onStop)
        renderAgentControls()
    }

    /**
     * While an agent action is injected, make every overlay window non-touchable so a tap that
     * happens to land over the panel/bubble reaches the target app instead. Touchability is
     * restored as soon as the action finishes.
     */
    fun setActionPassthrough(enabled: Boolean) {
        if (destroyed || actionPassthrough == enabled) return
        actionPassthrough = enabled
        updateWindowFlags(bubbleView, bubbleParams)
        updateWindowFlags(panelView, panelParams)
        updateWindowFlags(resultView, resultParams)
        candidateOverlay.setActionPassthrough(enabled)
    }

    private fun updateWindowFlags(view: View?, params: WindowManager.LayoutParams?) {
        if (view == null || params == null) return
        val target = if (actionPassthrough) {
            BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            BASE_FLAGS
        }
        if (params.flags == target) return
        params.flags = target
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    /**
     * Hides every overlay window (bubble, panel, result and candidate badges) while a screenshot is
     * taken for vision fallback, then restores exactly what was visible. Candidate badges are
     * restored only if the agent is still waiting for a choice.
     */
    suspend fun <T> withOverlaysHidden(block: suspend () -> T): T {
        if (destroyed) return block()
        val targets = listOfNotNull(
            bubbleView?.let { view -> view to bubbleParams },
            panelView?.let { view -> view to panelParams },
            resultView?.let { view -> view to resultParams },
        )
        val previousVisibility = targets.map { (view, _) -> view.visibility }
        val previousAlpha = targets.map { (_, params) -> params?.alpha ?: 1f }
        targets.forEach { (view, params) ->
            view.visibility = View.GONE
            params?.let {
                it.alpha = 0f
                runCatching { windowManager.updateViewLayout(view, it) }
            }
        }
        candidateOverlay.hide()
        try {
            delay(HIDE_BEFORE_CAPTURE_MS)
            return block()
        } finally {
            targets.forEachIndexed { index, (view, params) ->
                view.visibility = previousVisibility[index]
                params?.let {
                    it.alpha = previousAlpha[index]
                    runCatching { windowManager.updateViewLayout(view, it) }
                }
            }
            val restoreCandidates = agentState
                ?.takeIf { it.status == AgentStatus.WAITING_CHOICE }
                ?.candidates
                .orEmpty()
            if (!destroyed && restoreCandidates.isNotEmpty()) {
                candidateOverlay.show(restoreCandidates)
            }
        }
    }

    /**
     * Auto-hide is only scheduled while the overlay is loaded and no task is running. During
     * RUNNING/WAITING_HUMAN the overlay must stay visible for the stage-three execution flow.
     */
    fun scheduleAutoHide(delayMs: Long = AUTO_HIDE_MS) {
        if (!activated || destroyed) return
        val mode = OverlayStatusBus.state.value.mode
        if (mode == OverlayMode.RUNNING ||
            mode == OverlayMode.WAITING_HUMAN ||
            mode == OverlayMode.WAITING_CHOICE
        ) {
            cancelAutoHide()
            return
        }
        autoHideJob?.cancel()
        autoHideJob = scope.launch {
            delay(delayMs)
            if (!activated || destroyed) return@launch
            val current = OverlayStatusBus.state.value.mode
            if (current != OverlayMode.RUNNING &&
                current != OverlayMode.WAITING_HUMAN &&
                current != OverlayMode.WAITING_CHOICE
            ) {
                hide()
            }
        }
    }

    private fun cancelAutoHide() {
        autoHideJob?.cancel()
        autoHideJob = null
    }

    private fun show() {
        if (destroyed || !enabled) return
        ensureBubble()
        attachBubble()
        setStatus(OverlayStatusBus.state.value)
    }

    /** Reads the target app tree and shows it in the result panel. */
    suspend fun captureTargetTree() {
        if (destroyed || !activated || capturing) return
        capturing = true
        val previousMode = OverlayStatusBus.state.value.mode
        val bubble = bubbleView
        val previousBubbleVisibility = bubble?.visibility ?: View.VISIBLE
        val previousBubbleAlpha = bubbleParams?.alpha ?: 1f
        var reopenStatusPanel = true
        try {
            // The target app must be the active, unobstructed window while we read its tree.
            detachPanel()
            bubble?.visibility = View.GONE
            bubbleParams?.let { params ->
                params.alpha = 0f
                runCatching { windowManager.updateViewLayout(bubble, params) }
            }
            delay(HIDE_BEFORE_CAPTURE_MS)

            OverlayStatusBus.update(
                mode = OverlayMode.RUNNING,
                title = "正在抓取…",
                detail = "读取目标 App 界面",
            )
            val snapshot = service.captureSnapshot(80)
            if (snapshot == null || snapshot.nodes.isEmpty()) {
                AppLog.w(TAG, "抓取失败: 空树，尝试视觉兜底")
                when (val fallback = tryVisionFallback()) {
                    is VisionFallback.Success -> {
                        resultText = fallback.text
                        showResultPanel(fallback.text, fallback.meta)
                        OverlayStatusBus.update(
                            mode = OverlayMode.IDLE,
                            title = "视觉兜底完成",
                            detail = "via vision",
                        )
                        OverlayStatusBus.appendStep("视觉兜底: ${fallback.meta}")
                        reopenStatusPanel = false
                        AppLog.i(TAG, "视觉兜底成功: ${fallback.meta}")
                        return
                    }
                    is VisionFallback.Failure -> {
                        val message = "${fallback.message}\n\n${emptyTreeHint()}"
                        AppLog.w(TAG, "视觉兜底失败: ${fallback.message}")
                        showToast(message)
                        OverlayStatusBus.update(
                            mode = OverlayMode.ERROR,
                            title = "抓取失败",
                            detail = message,
                        )
                        return
                    }
                    VisionFallback.Disabled -> {
                        val hint = emptyTreeHint()
                        showToast(hint)
                        OverlayStatusBus.update(
                            mode = OverlayMode.ERROR,
                            title = "抓取失败",
                            detail = hint,
                        )
                        return
                    }
                }
            }

            val packageName = snapshot.packageName ?: "未知应用"
            val nodeCount = snapshot.nodes.size
            val sourceSuffix = if (snapshot.source == "uiautomator") " · via uiautomator" else ""
            resultText = snapshot.formatForPrompt()
            showResultPanel(resultText, "app: $packageName · $nodeCount 节点$sourceSuffix")
            reopenStatusPanel = false
            OverlayStatusBus.update(
                mode = if (previousMode == OverlayMode.RUNNING) {
                    OverlayMode.RUNNING
                } else {
                    OverlayMode.IDLE
                },
                title = "已抓取 $nodeCount 个节点",
                detail = packageName,
            )
            OverlayStatusBus.appendStep("抓取界面: $packageName · $nodeCount 节点$sourceSuffix")
            AppLog.i(TAG, "抓取 pkg=$packageName nodes=$nodeCount source=${snapshot.source}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLog.e(TAG, "抓取界面异常: ${error.message}", error)
            val hint = emptyTreeHint()
            showToast(hint)
            OverlayStatusBus.update(
                mode = OverlayMode.ERROR,
                title = "抓取失败",
                detail = hint,
            )
        } finally {
            bubble?.visibility = previousBubbleVisibility
            bubbleParams?.let { params ->
                params.alpha = previousBubbleAlpha
                runCatching { windowManager.updateViewLayout(bubble, params) }
            }
            if (reopenStatusPanel && !destroyed && activated) {
                attachPanel()
            }
            capturing = false
            noteInteraction()
        }
    }

    /**
     * Visual fallback for windows whose accessibility tree is hidden (for example WeChat under
     * Android 17 advanced protection). Uses AccessibilityService.takeScreenshot, so Shizuku is not
     * required. Called only after an explicit grab returned no nodes; reads settings once and makes
     * at most one network request.
     */
    private suspend fun tryVisionFallback(): VisionFallback {
        return try {
            val settingsResult = runCatching {
                SettingsRepository(service).settings.first()
            }
            settingsResult.exceptionOrNull()?.let { error ->
                if (error is CancellationException) throw error
            }
            val settings = settingsResult.getOrNull()
                ?: return VisionFallback.Failure("读取设置失败")
            if (!settings.visionFallback) return VisionFallback.Disabled
            if (settings.apiKey.isBlank() || settings.baseUrl.isBlank() || settings.model.isBlank()) {
                return VisionFallback.Failure("未配置 API，无法视觉兜底")
            }

            val shot = when (val result = service.captureScreenshot(720, 80)) {
                is ScreenshotResult.Success -> result
                is ScreenshotResult.Failure -> {
                    return VisionFallback.Failure("截屏失败：${result.message}")
                }
            }
            if (shot.black) {
                return VisionFallback.Failure(
                    "截图全黑（可能受 FLAG_SECURE/高级保护保护），视觉兜底不可用",
                )
            }

            showToast("无障碍树为空，正在用视觉识别…")
            OverlayStatusBus.update(
                mode = OverlayMode.RUNNING,
                title = "视觉兜底",
                detail = "正在识别截图…",
            )
            AppLog.i(
                TAG,
                "视觉兜底开始 model=${settings.model} " +
                    "${shot.width}x${shot.height} jpeg=${shot.jpeg.size}B",
            )

            val result = OpenAiClient(logger = { AppLog.d("Vision", it) }).describeScreenshot(
                config = ApiConfig(
                    baseUrl = settings.baseUrl,
                    apiKey = settings.apiKey,
                    model = settings.model,
                ),
                jpeg = shot.jpeg,
                width = shot.width,
                height = shot.height,
            )
            val text = result.getOrNull()?.trim().orEmpty()
            val error = result.exceptionOrNull()
            when {
                error != null -> VisionFallback.Failure(
                    "视觉识别失败：${error.message ?: "未知错误"}",
                )
                text.isEmpty() || text.equals("EMPTY", ignoreCase = true) ->
                    VisionFallback.Failure("视觉模型未识别到界面元素")
                else -> VisionFallback.Success(
                    text = text,
                    meta = "vision · ${settings.model} · ${shot.width}x${shot.height}",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLog.w(TAG, "视觉兜底异常: ${error.message}")
            VisionFallback.Failure("视觉兜底异常：${error.message ?: "未知错误"}")
        }
    }

    /** Hides every overlay window, takes an accessibility screenshot, then shares it. */
    fun captureScreenshotAndShare() {
        if (destroyed || screenshotting) return
        screenshotting = true
        val targets = listOfNotNull(
            bubbleView?.let { view -> view to bubbleParams },
            panelView?.let { view -> view to panelParams },
            resultView?.let { view -> view to resultParams },
        )
        val previousVisibility = targets.map { (view, _) -> view.visibility }
        scope.launch {
            try {
                targets.forEach { (view, params) ->
                    view.visibility = View.GONE
                    // Window alpha is a second guarantee against a stale surface being captured.
                    params?.let {
                        it.alpha = 0f
                        runCatching { windowManager.updateViewLayout(view, it) }
                    }
                }
                OverlayStatusBus.update(
                    mode = OverlayMode.RUNNING,
                    title = "正在截屏…",
                    detail = "已临时隐藏悬浮层",
                )
                delay(HIDE_BEFORE_SCREENSHOT_MS)

                when (val result = service.captureScreenshot(720, 70)) {
                    is ScreenshotResult.Success -> {
                        val file = withContext(Dispatchers.IO) {
                            AccessibilityScreenCapture.saveToCache(service, result)
                        }
                        if (file == null) {
                            AppLog.w(TAG, "截屏已获取但保存失败")
                            showToast("截屏已获取，但保存失败")
                            OverlayStatusBus.update(
                                mode = OverlayMode.ERROR,
                                title = "截屏失败",
                                detail = "保存到缓存失败",
                            )
                        } else {
                            val shared = runCatching {
                                DiagnosticsExporter.shareScreenshot(service, file)
                            }.isSuccess
                            when {
                                result.black -> {
                                    showToast("截屏全黑，可能受安全保护")
                                    OverlayStatusBus.update(
                                        mode = OverlayMode.ERROR,
                                        title = "截屏全黑",
                                        detail = "可能受 FLAG_SECURE 保护，已保存并尝试分享",
                                    )
                                }
                                !shared -> {
                                    OverlayStatusBus.update(
                                        mode = OverlayMode.ERROR,
                                        title = "截屏已保存",
                                        detail = "无法打开分享面板",
                                    )
                                }
                                else -> {
                                    OverlayStatusBus.update(
                                        mode = OverlayMode.IDLE,
                                        title = "截屏已分享",
                                        detail = file.name,
                                    )
                                }
                            }
                            OverlayStatusBus.appendStep(
                                "截屏: " + if (result.black) {
                                    "全黑"
                                } else {
                                    "${result.width}x${result.height}"
                                },
                            )
                            AppLog.i(TAG, "截屏 ${file.name} black=${result.black}")
                        }
                    }
                    is ScreenshotResult.Failure -> {
                        AppLog.w(TAG, "截屏失败: ${result.message}")
                        showToast("截屏失败：${result.message}")
                        OverlayStatusBus.update(
                            mode = OverlayMode.ERROR,
                            title = "截屏失败",
                            detail = result.message,
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.e(TAG, "截屏异常: ${error.message}", error)
                showToast("截屏失败：${error.message ?: "未知错误"}")
                OverlayStatusBus.update(
                    mode = OverlayMode.ERROR,
                    title = "截屏失败",
                    detail = error.message ?: "未知错误",
                )
            } finally {
                targets.forEachIndexed { index, (view, params) ->
                    view.visibility = previousVisibility[index]
                    params?.let {
                        it.alpha = 1f
                        runCatching { windowManager.updateViewLayout(view, it) }
                    }
                }
                screenshotting = false
                noteInteraction()
            }
        }
    }

    /** Stage three uses this to mirror agent steps into the same panel. */
    fun updateFlowStep(step: String) {
        OverlayStatusBus.appendStep(step)
    }

    /**
     * True while a task owns the panel (running or waiting for the user). In that state the tool
     * entry points are hidden so the panel only shows live progress and task controls.
     */
    private fun isTaskMode(): Boolean {
        val mode = OverlayStatusBus.state.value.mode
        if (mode == OverlayMode.RUNNING ||
            mode == OverlayMode.WAITING_HUMAN ||
            mode == OverlayMode.WAITING_CHOICE
        ) {
            return true
        }
        return when (agentState?.status) {
            AgentStatus.RUNNING,
            AgentStatus.WAITING_HUMAN,
            AgentStatus.WAITING_CHOICE -> true
            else -> false
        }
    }

    /**
     * TASK hides the tool entry points (brand title, grab/screenshot/settings/close, hint); TOOLS
     * restores them, including after a task ends. "收起" stays visible in both modes so the panel
     * can always be folded back to the bubble.
     */
    private fun applyPanelMode() {
        val visibility = if (isTaskMode()) View.GONE else View.VISIBLE
        panelBrandTitle?.visibility = visibility
        panelGrabButton?.visibility = visibility
        panelScreenshotButton?.visibility = visibility
        panelSettingsButton?.visibility = visibility
        panelCloseButton?.visibility = visibility
        panelHint?.visibility = visibility
        // Restoring the taller TOOLS layout can run past the bottom edge; re-clamp after layout.
        clampPanelOnScreen()
    }

    private fun renderAgentControls() {
        applyPanelMode()
        val row = taskRow ?: return
        row.removeAllViews()
        val state = agentState
        val controls = agentControls
        if (state == null || controls == null) {
            row.visibility = View.GONE
            return
        }
        when (state.status) {
            AgentStatus.RUNNING -> {
                row.orientation = LinearLayout.HORIZONTAL
                row.visibility = View.VISIBLE
                addTaskButton(row, "暂停", primary = true) {
                    noteInteraction()
                    controls.onPause()
                }
                addTaskButton(row, "终止", primary = false) {
                    noteInteraction()
                    controls.onStop()
                }
            }

            AgentStatus.WAITING_HUMAN -> {
                row.orientation = LinearLayout.HORIZONTAL
                row.visibility = View.VISIBLE
                addTaskButton(row, "继续", primary = true) {
                    noteInteraction()
                    controls.onResume()
                }
                addTaskButton(row, "终止", primary = false) {
                    noteInteraction()
                    controls.onStop()
                }
            }

            AgentStatus.WAITING_CHOICE -> {
                // Candidate labels are often long branch names; two equal-width buttons per row
                // leave enough width for a wrapped label while keeping the panel compact.
                row.orientation = LinearLayout.VERTICAL
                row.visibility = View.VISIBLE
                state.candidates.take(4).chunked(2).forEach { candidates ->
                    val candidateRow = LinearLayout(service).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    candidates.forEach { candidate ->
                        addTaskButton(
                            parent = candidateRow,
                            text = "${candidate.number} ${candidateButtonLabel(candidate.label)}",
                            primary = true,
                            maxLines = CANDIDATE_LABEL_MAX_LINES,
                        ) {
                            noteInteraction()
                            controls.onChoose(candidate.number)
                        }
                    }
                    row.addView(
                        candidateRow,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(6) },
                    )
                }
                addFullWidthTaskButton(row, "终止", primary = false) {
                    noteInteraction()
                    controls.onStop()
                }
            }

            else -> row.visibility = View.GONE
        }
        row.requestLayout()
        panelView?.requestLayout()
        clampPanelOnScreen()
    }

    private fun addTaskButton(
        parent: LinearLayout,
        text: String,
        primary: Boolean,
        maxLines: Int? = null,
        onClick: () -> Unit,
    ) {
        val button = actionButton(text, primary, onClick)
        if (maxLines != null) button.maxLines = maxLines
        parent.addView(
            button,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (parent.childCount > 0) leftMargin = dp(8)
            },
        )
    }

    private fun addFullWidthTaskButton(
        parent: LinearLayout,
        text: String,
        primary: Boolean,
        onClick: () -> Unit,
    ) {
        parent.addView(
            actionButton(text, primary, onClick),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) },
        )
    }

    private fun candidateButtonLabel(label: String): String {
        val singleLine = label.replace(Regex("\\s+"), " ").trim()
        return if (singleLine.length > CANDIDATE_LABEL_MAX_LENGTH) {
            singleLine.take(CANDIDATE_LABEL_MAX_LENGTH)
        } else {
            singleLine
        }
    }

    /**
     * The choice layout can make the panel taller than before. After the layout pass, move the
     * existing panel upward if needed; no additional window or overlay is introduced.
     */
    private fun clampPanelOnScreen() {
        val view = panelView ?: return
        val params = panelParams ?: return
        if (!panelAttached) return
        view.post {
            if (destroyed || !panelAttached || panelView !== view) return@post
            val maxY = (screenHeight() - view.height).coerceAtLeast(0)
            val clampedY = params.y.coerceIn(0, maxY)
            if (clampedY == params.y) return@post
            params.y = clampedY
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Bubble

    private fun ensureBubble() {
        if (bubbleView != null) return
        val size = dp(48)
        val state = OverlayStatusBus.state.value
        val view = TextView(service).apply {
            text = "AI"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            contentDescription = "AI Phone 悬浮球"
            background = oval(bubbleFillColor(state.mode))
            elevation = dpF(8f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                noteInteraction()
                togglePanel()
            }
        }
        view.setOnTouchListener { touched, event -> handleBubbleTouch(touched, event) }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            currentWindowFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = clampX(loadPosition(KEY_BUBBLE_X, defaultBubbleX(size)), size)
            y = clampY(loadPosition(KEY_BUBBLE_Y, dp(160)), size)
        }
        bubbleView = view
        bubbleParams = params
    }

    private fun attachBubble() {
        if (bubbleAttached) return
        val view = bubbleView ?: return
        val params = bubbleParams ?: return
        bubbleAttached = runCatching { windowManager.addView(view, params) }
            .onFailure { AppLog.w(TAG, "添加悬浮球失败: ${it.message}") }
            .isSuccess
    }

    private fun detachBubble() {
        val view = bubbleView
        if (bubbleAttached && view != null) {
            runCatching { windowManager.removeView(view) }
        }
        bubbleAttached = false
    }

    private fun handleBubbleTouch(view: View, event: MotionEvent): Boolean {
        val params = bubbleParams ?: return false
        val size = dp(48)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                startX = params.x
                startY = params.y
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && hypot(dx.toDouble(), dy.toDouble()) >= dp(8)) {
                    dragging = true
                }
                if (dragging) {
                    params.x = clampX(startX + dx.roundToInt(), size)
                    params.y = clampY(startY + dy.roundToInt(), size)
                    runCatching { windowManager.updateViewLayout(view, params) }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    savePosition(params.x, params.y)
                } else {
                    view.performClick()
                }
                dragging = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragging) savePosition(params.x, params.y)
                dragging = false
                return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------------------------------------
    // Status panel

    private fun ensurePanel() {
        if (panelView != null) return
        val state = OverlayStatusBus.state.value
        val root = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedRect(panelCardColor(), 20)
            elevation = dpF(12f)
        }

        val brandTitle = label("AI Phone", 18f, textColor(), bold = true)
        root.addView(
            brandTitle,
            fullWidthParams(bottom = dp(4)),
        )

        val statusRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(service).apply { background = oval(bubbleColor(state.mode)) }
        statusRow.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply {
            rightMargin = dp(8)
        })
        val statusTitle = label(state.title, 13f, bubbleColor(state.mode), bold = true)
        statusRow.addView(statusTitle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        root.addView(statusRow, fullWidthParams(bottom = dp(4)))

        val detail = label(state.detail, 11f, secondaryTextColor())
        root.addView(detail, fullWidthParams(bottom = dp(8)))

        root.addView(
            label("执行流程", 11f, secondaryTextColor(), bold = true),
            fullWidthParams(bottom = dp(4)),
        )
        val flow = label("暂无执行流程", 11f, secondaryTextColor(), mono = true).apply {
            maxLines = MAX_PANEL_STEPS
            setLineSpacing(0f, 1.1f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedRect(surfaceVariantColor(), 8)
        }
        root.addView(
            flow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) },
        )

        val taskControls = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        root.addView(
            taskControls,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) },
        )
        taskRow = taskControls

        val grab = actionButton("抓取当前界面", primary = true) {
            noteInteraction()
            scope.launch { captureTargetTree() }
        }
        root.addView(grab, fullWidthParams(bottom = dp(8)))

        val screenshot = actionButton("截屏并分享", primary = false) {
            noteInteraction()
            captureScreenshotAndShare()
        }
        root.addView(screenshot, fullWidthParams(bottom = dp(8)))

        val settings = actionButton("打开设置", primary = false) {
            noteInteraction()
            openSettings()
        }
        root.addView(settings, fullWidthParams(bottom = dp(8)))

        val collapse = actionButton("收起", primary = false) {
            noteInteraction()
            detachPanel()
        }
        root.addView(collapse, fullWidthParams(bottom = dp(8)))

        val closeOverlay = actionButton("关闭悬浮球", primary = false) {
            noteInteraction()
            hide()
        }
        root.addView(closeOverlay, fullWidthParams(bottom = dp(4)))

        val hint = label("打开目标 App → 下拉快捷设置点 AI 悬浮球 → 点 AI 抓取", 10f, secondaryTextColor()).apply {
            gravity = Gravity.CENTER
        }
        root.addView(hint, fullWidthParams(top = dp(6)))

        val params = WindowManager.LayoutParams(
            dp(PANEL_WIDTH_DP),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            currentWindowFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        panelView = root
        panelParams = params
        panelStatusDot = dot
        panelStatusTitle = statusTitle
        panelDetail = detail
        panelFlow = flow
        panelBrandTitle = brandTitle
        panelGrabButton = grab
        panelScreenshotButton = screenshot
        panelSettingsButton = settings
        panelCloseButton = closeOverlay
        panelHint = hint
        applyPanelMode()
    }

    private fun attachPanel() {
        if (panelAttached) return
        ensurePanel()
        val view = panelView ?: return
        val params = panelParams ?: return
        val bubble = bubbleParams
        if (bubble != null) {
            params.x = clampX(bubble.x, dp(PANEL_WIDTH_DP))
            params.y = clampY(bubble.y, dp(48))
        }
        runCatching { windowManager.addView(view, params) }
            .onFailure {
                AppLog.w(TAG, "添加状态面板失败: ${it.message}")
                return
            }
        panelAttached = true
        setStatus(OverlayStatusBus.state.value)
        // Once measured, move the panel up if it would run past the bottom edge.
        view.post {
            val overflow = params.y + view.height - screenHeight()
            if (overflow > 0) {
                params.y = clampY(params.y - overflow, view.height)
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
    }

    private fun detachPanel() {
        val view = panelView
        if (panelAttached && view != null) {
            runCatching { windowManager.removeView(view) }
        }
        panelAttached = false
    }

    private fun togglePanel() {
        if (destroyed) return
        if (panelAttached) detachPanel() else attachPanel()
    }

    // ---------------------------------------------------------------------------------------------
    // Result panel

    private fun showResultPanel(text: String, meta: String) {
        if (destroyed || !activated) return
        detachResult()
        resultText = text
        val view = buildResultPanel(text, meta)
        val params = WindowManager.LayoutParams(
            dp(340),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            currentWindowFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
        }
        runCatching { windowManager.addView(view, params) }
            .onFailure {
                AppLog.w(TAG, "显示结果面板失败: ${it.message}")
                return
            }
        resultView = view
        resultParams = params
        resultAttached = true
    }

    private fun detachResult() {
        val view = resultView
        if (resultAttached && view != null) {
            runCatching { windowManager.removeView(view) }
        }
        resultAttached = false
    }

    private fun buildResultPanel(text: String, meta: String): View {
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedRect(cardColor(), 20)
            elevation = dpF(12f)
        }

        val title = label("当前界面", 16f, textColor(), bold = true)
        val metaView = label(meta, 11f, secondaryTextColor())
        val body = TextView(service).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(textColor())
            setLineSpacing(0f, 1.15f)
        }

        val buttons = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val copy = actionButton("复制全部", primary = true) {
            noteInteraction()
            copyResult()
        }
        val close = actionButton("关闭", primary = false) {
            detachResult()
            noteInteraction()
        }
        buttons.addView(copy, LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f,
        ).apply { rightMargin = dp(8) })
        buttons.addView(close, LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f,
        ))

        val contentWidth = dp(340) - dp(32)
        val titleHeight = measuredHeight(title, contentWidth)
        val metaHeight = measuredHeight(metaView, contentWidth)
        val buttonHeight = measuredHeight(buttons, contentWidth)
        val bodyHeight = measuredHeight(body, contentWidth)

        val fixedHeight = dp(32) + titleHeight + dp(4) + metaHeight + dp(8) +
            dp(10) + buttonHeight
        val maxScrollHeight = (dp(420) - fixedHeight).coerceAtLeast(dp(120))
        val scrollHeight = (bodyHeight + dp(2)).coerceAtMost(maxScrollHeight)

        val scroll = MaxHeightScrollView(service, maxScrollHeight)
        scroll.addView(body, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        card.addView(title, fullWidthParams(bottom = dp(4)))
        card.addView(metaView, fullWidthParams(bottom = dp(8)))
        card.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                scrollHeight,
            ).apply { bottomMargin = dp(10) },
        )
        card.addView(buttons, fullWidthParams())
        return card
    }

    private fun copyResult() {
        val clipboard = service.getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            showToast("无法访问剪贴板")
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("AI Phone 界面文本", resultText))
        showToast("已复制界面文本")
    }

    // ---------------------------------------------------------------------------------------------
    // Settings entry

    private fun openSettings() {
        detachResult()
        detachPanel()
        val intent = Intent(service, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        runCatching { service.startActivity(intent) }
            .onFailure { AppLog.w(TAG, "打开设置失败: ${it.message}") }
    }

    // ---------------------------------------------------------------------------------------------
    // View / color helpers

    private fun fullWidthParams(bottom: Int = 0, top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            bottomMargin = bottom
            topMargin = top
        }

    private fun label(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        mono: Boolean = false,
    ): TextView = TextView(service).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        when {
            mono -> typeface = Typeface.MONOSPACE
            bold -> typeface = Typeface.DEFAULT_BOLD
        }
    }

    private fun actionButton(text: String, primary: Boolean, onClick: () -> Unit): TextView {
        val accent = accentColor()
        val background = if (primary) {
            roundedRect(accent, 12)
        } else {
            roundedRect(Color.TRANSPARENT, 12, accent)
        }
        return TextView(service).apply {
            this.text = text
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.WHITE else accent)
            this.background = background
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun roundedRect(
        color: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpF(radiusDp.toFloat())
        setColor(color)
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    private fun measuredHeight(view: View, widthPx: Int): Int {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return view.measuredHeight
    }

    private fun currentWindowFlags(): Int = if (actionPassthrough) {
        BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    } else {
        BASE_FLAGS
    }

    private fun bubbleColor(mode: OverlayMode): Int = when (mode) {
        OverlayMode.IDLE -> if (darkMode) 0xFF7986CB.toInt() else 0xFF3F51B5.toInt()
        OverlayMode.RUNNING, OverlayMode.DONE ->
            if (darkMode) 0xFF81C784.toInt() else 0xFF2E7D32.toInt()
        OverlayMode.WAITING_HUMAN, OverlayMode.WAITING_CHOICE ->
            if (darkMode) 0xFFFB8C00.toInt() else 0xFFE65100.toInt()
        OverlayMode.ERROR -> if (darkMode) 0xFFEF5350.toInt() else 0xFFBA1A1A.toInt()
    }

    private fun accentColor(): Int = if (darkMode) 0xFF7986CB.toInt() else 0xFF3F51B5.toInt()

    /** The task panel is slightly translucent; the result panel keeps [cardColor] opaque. */
    private fun panelCardColor(): Int = alphaColor(cardColor(), PANEL_BG_ALPHA)

    /** Bubble fill is translucent, while the "AI" label and status accents remain opaque. */
    private fun bubbleFillColor(mode: OverlayMode): Int =
        alphaColor(bubbleColor(mode), BUBBLE_FILL_ALPHA)

    private fun alphaColor(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha shl 24)

    private fun cardColor(): Int = if (darkMode) 0xFF1E1E1E.toInt() else 0xFFFFFFFF.toInt()

    private fun textColor(): Int = if (darkMode) 0xFFE6E1E5.toInt() else 0xFF1C1B1F.toInt()

    private fun secondaryTextColor(): Int =
        if (darkMode) 0xFFCAC4D0.toInt() else 0xFF49454F.toInt()

    private fun surfaceVariantColor(): Int =
        if (darkMode) 0xFF2B2B2B.toInt() else 0xFFF2F2F7.toInt()

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun dpF(value: Float): Float = value * density

    private fun screenWidth(): Int = service.resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = service.resources.displayMetrics.heightPixels

    private fun clampX(x: Int, widthPx: Int): Int =
        x.coerceIn(0, (screenWidth() - widthPx).coerceAtLeast(0))

    private fun clampY(y: Int, heightPx: Int): Int =
        y.coerceIn(0, (screenHeight() - heightPx).coerceAtLeast(0))

    private fun defaultBubbleX(size: Int): Int =
        (screenWidth() - size - dp(8)).coerceAtLeast(0)

    private fun loadPosition(key: String, default: Int): Int = prefs.getInt(key, default)

    private fun savePosition(x: Int, y: Int) {
        prefs.edit().putInt(KEY_BUBBLE_X, x).putInt(KEY_BUBBLE_Y, y).apply()
    }

    private fun showToast(message: String) {
        Toast.makeText(service, message, Toast.LENGTH_LONG).show()
    }

    /**
     * Empty-tree hint with the current WeChat compatibility state. Computing it only reads the
     * enabled-service list; it never enables SST or changes any system setting.
     */
    private fun emptyTreeHint(): String {
        val sstHint = when (SelectToSpeakController.status(service)) {
            WechatCompatStatus.NEED_PERMISSION ->
                "微信兼容需要一次性授权 WRITE_SECURE_SETTINGS（可用 Shizuku 或 adb）。"
            WechatCompatStatus.NOT_INSTALLED ->
                "系统未安装随选朗读，将使用视觉兜底。"
            WechatCompatStatus.READY ->
                "SST 自动切换失败，已尝试视觉兜底。"
            WechatCompatStatus.ENABLED ->
                "SST 当前已开启但仍为空，已尝试视觉兜底。"
        }
        return "$sstHint\n\n$BASE_EMPTY_TREE_HINT"
    }

    /** Standard scroll view whose measured height never exceeds [maxHeightPx]. */
    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val bounded = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, bounded)
        }
    }

    private data class AgentControls(
        val onPause: () -> Unit,
        val onResume: () -> Unit,
        val onChoose: (Int) -> Unit,
        val onStop: () -> Unit,
    )

    private sealed interface VisionFallback {
        data class Success(val text: String, val meta: String) : VisionFallback
        data class Failure(val message: String) : VisionFallback
        data object Disabled : VisionFallback
    }

    private companion object {
        const val TAG = "Overlay"
        const val PREFS_NAME = "overlay_prefs"
        const val KEY_BUBBLE_X = "bubble_x"
        const val KEY_BUBBLE_Y = "bubble_y"
        const val MAX_PANEL_STEPS = 3
        const val PANEL_WIDTH_DP = 300
        const val PANEL_BG_ALPHA = 0xE6
        const val BUBBLE_FILL_ALPHA = 0xCC
        const val CANDIDATE_LABEL_MAX_LENGTH = 16
        const val CANDIDATE_LABEL_MAX_LINES = 3
        const val AUTO_HIDE_MS = 120_000L
        const val HIDE_BEFORE_SCREENSHOT_MS = 120L
        const val HIDE_BEFORE_CAPTURE_MS = 150L
        const val BASE_EMPTY_TREE_HINT =
            "可尝试：1) 关闭三星高级保护；2) 用 Shizuku 增强（uiautomator 兜底）；" +
                "3) 确认微信不在 Secure Folder/应用分身。"

        const val BASE_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    }
}
