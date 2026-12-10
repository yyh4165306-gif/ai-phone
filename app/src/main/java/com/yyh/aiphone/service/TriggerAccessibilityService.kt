package com.yyh.aiphone.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.yyh.aiphone.agent.AgentStateMachine
import com.yyh.aiphone.agent.AgentUiState
import com.yyh.aiphone.agent.ScreenSnapshot
import com.yyh.aiphone.agent.UiautomatorTreeParser
import com.yyh.aiphone.agent.UiTreePruner
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.trigger.BixbyVoiceTrigger
import com.yyh.aiphone.ui.FloatingCapsuleManager
import com.yyh.aiphone.ui.OverlayMode
import com.yyh.aiphone.ui.OverlayStatusBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class RunMode { IDLE, RUNNING }

data class ServiceState(
    val connected: Boolean = false,
    val mode: RunMode = RunMode.IDLE,
    val idleEventCount: Long = 0,
    val lastEventPackage: String? = null,
    val lastEventAtMillis: Long = 0,
)

/**
 * Minimal accessibility shell.
 *
 * IDLE uses an AutoJs6-compatible service info: `packageNames = null` so third-party apps expose
 * their content, but only [AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED] is subscribed. Non-Bixby
 * packages are ignored in code without any tree work, so idle cost stays close to zero.
 * RUNNING widens event types and flags; the tree itself is read exclusively through
 * [captureSnapshot] on demand.
 */
class TriggerAccessibilityService : AccessibilityService() {

    private var serviceScope: CoroutineScope? = null
    private var overlayManager: FloatingCapsuleManager? = null
    private var bixbyTrigger: BixbyVoiceTrigger? = null
    @Volatile
    private var agentMachine: AgentStateMachine? = null
    @Volatile
    private var lastRunEndedAt: Long = 0L
    @Volatile
    private var sstRestoreList: String? = null
    @Volatile
    private var sstEnabledByUs: Boolean = false

    val overlay: FloatingCapsuleManager?
        get() = overlayManager

    val agent: AgentStateMachine?
        get() = agentMachine

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastLoggedPackage = null
        applyIdleConfig()
        _state.update { it.copy(connected = true) }
        OverlayStatusBus.update(
            mode = OverlayMode.IDLE,
            title = "待机",
            detail = "无障碍已连接",
        )
        startOverlay()
        startAgentMachine()
        AppLog.i(
            TAG,
            "无障碍服务已连接：AutoJs6 兼容模式（全包内容可读，仅窗口状态事件）" +
                " isAccessibilityTool=${runCatching { serviceInfo?.isAccessibilityTool }.getOrNull()}",
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val packageName = event.packageName?.toString()

        // Our own overlay updates contents while the panel is open. They are not idle activity of
        // another app, and counting them would make the battery metric misleading.
        if (packageName != null && packageName == this.packageName) return

        when (_state.value.mode) {
            RunMode.IDLE -> {
                // IDLE now listens to all packages for reliable content access (AutoJs6-style),
                // but only window-state events. Code-level filtering keeps the trigger/counter
                // limited to Bixby; other app switches are ignored without any tree work.
                if (packageName == null || packageName !in BIXBY_PACKAGES) return
                // Ignore events queued from the brief RUNNING window used by a debug/overlay read.
                if (SystemClock.uptimeMillis() - lastRunEndedAt < IDLE_GRACE_MS) return
                _state.update {
                    it.copy(
                        idleEventCount = it.idleEventCount + 1,
                        lastEventPackage = packageName ?: it.lastEventPackage,
                        lastEventAtMillis = System.currentTimeMillis(),
                    )
                }
                // Only log when the source package changes to avoid log spam / extra I/O.
                if (packageName != null && packageName != lastLoggedPackage) {
                    lastLoggedPackage = packageName
                    AppLog.d(
                        TAG,
                        "IDLE 事件来自 $packageName (type=${AccessibilityEvent.eventTypeToString(event.eventType)})",
                    )
                }
                val texts = buildList<CharSequence?> {
                    event.text?.let { addAll(it) }
                    event.contentDescription?.let { add(it) }
                }
                // Async hand-off: the detector/gates/Activity must never block this callback.
                bixbyTrigger?.onBixbyEvent(
                    packageName = packageName,
                    className = event.className?.toString(),
                    eventType = event.eventType,
                    texts = texts,
                )
            }

            RunMode.RUNNING -> {
                // While running the agent reads the tree on demand; events only refresh a timestamp.
                _state.update {
                    it.copy(lastEventAtMillis = System.currentTimeMillis())
                }
            }
        }
    }

    override fun onInterrupt() {
        AppLog.w(TAG, "无障碍服务被中断")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        restoreSstAsync("onUnbind")
        teardownOverlay()
        clearInstance()
        AppLog.i(TAG, "无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        restoreSstAsync("onDestroy")
        teardownOverlay()
        clearInstance()
        AppLog.i(TAG, "无障碍服务已销毁")
        super.onDestroy()
    }

    val isConnected: Boolean
        get() = instance === this

    /**
     * True when AI Phone's own application window is the active window. The accessibility overlay
     * itself is not an application window, so it does not count. The agent uses this to refuse to
     * run while the settings screen is foreground, which prevents it from editing its own config.
     */
    suspend fun isOwnAppForeground(): Boolean = withContext(Dispatchers.Main.immediate) {
        val activeApp = runCatching {
            windows.firstOrNull { window ->
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive
            }
        }.getOrNull() ?: return@withContext false
        val root = runCatching { activeApp.root }.getOrNull() ?: return@withContext false
        try {
            root.packageName?.toString() == packageName
        } finally {
            runCatching { root.recycle() }
        }
    }

    /**
     * Package of the active application window, used to label a vision snapshot when the normal
     * accessibility tree is empty. Recycles the temporary root immediately.
     */
    suspend fun activePackageName(): String? = withContext(Dispatchers.Main.immediate) {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return@withContext null
        try {
            root.packageName?.toString()
        } finally {
            runCatching { root.recycle() }
        }
    }

    /**
     * Switches to RUNNING: all packages/windows become readable. Must be called on the main thread.
     * Idempotent when already RUNNING.
     */
    fun beginRun(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            AppLog.w(TAG, "beginRun 必须在主线程调用")
            return false
        }
        if (!isConnected) {
            AppLog.w(TAG, "无障碍服务未连接，无法开始执行")
            return false
        }
        val info = serviceInfo ?: run {
            AppLog.w(TAG, "serviceInfo 为空，无法切换到 RUNNING")
            return false
        }

        info.packageNames = null
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED
        info.flags = FULL_FLAGS
        info.notificationTimeout = NOTIFICATION_TIMEOUT_MS
        serviceInfo = info
        _state.update { it.copy(mode = RunMode.RUNNING) }
        AppLog.i(TAG, "进入 RUNNING：放开全部窗口 flags=${info.flags}")
        return true
    }

    /** Restores the IDLE whitelist. Safe to call repeatedly and from any thread. */
    fun endRun() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { endRun() }
            return
        }
        if (!isConnected) {
            AppLog.w(TAG, "无障碍服务未连接，忽略 endRun")
            return
        }
        // A real task may have left SST enabled for its whole run. Restore it even if the mode was
        // already reset, so an interrupted task cannot leave the user's system in SST mode.
        restoreSstAsync("endRun")
        if (_state.value.mode == RunMode.IDLE) return
        applyIdleConfig()
    }

    fun resetIdleCounter() {
        _state.update { it.copy(idleEventCount = 0) }
        AppLog.i(TAG, "待机事件计数已重置")
    }

    /**
     * On-demand tree read. If called while IDLE (debug button), temporarily widens access, reads the
     * tree, then immediately restores IDLE. Never called from onAccessibilityEvent.
     */
    suspend fun captureSnapshot(maxNodes: Int = 60, allowSelf: Boolean = true): ScreenSnapshot? {
        val wasRunning = _state.value.mode == RunMode.RUNNING
        var switchedToRunning = false
        var snapshot: ScreenSnapshot? = null
        try {
            if (!wasRunning) {
                // NonCancellable makes the begin/flag hand-off atomic with respect to cancellation.
                switchedToRunning = withContext(NonCancellable + Dispatchers.Main.immediate) {
                    beginRun()
                }
                if (!switchedToRunning) return null
                // packageNames/flags are applied asynchronously by the system; give Samsung's
                // accessibility client enough time to refresh the target window contents.
                delay(300)
            }
            snapshot = withContext(Dispatchers.Default) {
                try {
                    UiTreePruner.prune(this@TriggerAccessibilityService, maxNodes, allowSelf)
                } catch (error: Exception) {
                    AppLog.w(TAG, "读取无障碍树失败: ${error.message}")
                    null
                }
            }
            if (snapshot == null || snapshot.nodes.isEmpty()) {
                AppLog.w(
                    TAG,
                    "首次抓取为空 (pkg=${snapshot?.packageName}), 250ms 后重试",
                )
                delay(250)
                snapshot = withContext(Dispatchers.Default) {
                    runCatching {
                        UiTreePruner.prune(this@TriggerAccessibilityService, maxNodes, allowSelf)
                    }.getOrNull()
                }
            }
            if (snapshot == null || snapshot.nodes.isEmpty()) {
                // WeChat 8.0.55+ can hide its whole tree until another accessibility client is
                // active. Try a temporary Select to Speak session before the heavier fallbacks.
                snapshot = captureViaWechatSst(snapshot, maxNodes)
            }
            if (snapshot == null || snapshot.nodes.isEmpty()) {
                snapshot = captureViaUiautomatorFallback()
            }
            snapshot?.let {
                AppLog.i(
                    TAG,
                    "抓取完成 pkg=${it.packageName} nodes=${it.nodes.size} " +
                        "truncated=${it.truncated} source=${it.source}",
                )
            }
            return snapshot
        } finally {
            if (switchedToRunning) {
                // A debug/overlay capture only borrowed SST for this one snapshot. Restore before
                // leaving the temporary RUNNING window so the system is never left with SST on.
                restoreSstForManualCapture()
                // Always restore IDLE, even when the caller was cancelled mid-capture.
                withContext(NonCancellable + Dispatchers.Main.immediate) { endRun() }
                // Only mirror a debug/overlay capture. A real RUNNING task owns its own status and
                // must not be overwritten by this temporary switch.
                snapshot?.let { captured ->
                    OverlayStatusBus.update(
                        mode = OverlayMode.IDLE,
                        title = "已抓取 ${captured.nodes.size} 个节点",
                        detail = captured.packageName ?: "未知应用",
                    )
                }
            }
        }
    }

    /** Convenience wrapper used by the executor after open_app/home fallbacks. */
    suspend fun captureAfterAction(maxNodes: Int = 80): ScreenSnapshot? =
        captureSnapshot(maxNodes)

    /**
     * Starts the agent if the service is connected and no task is already running. Returns false
     * for a rejected start so the settings screen can tell the user; a call from a background
     * thread is posted to the main thread (the caller optimistically gets true).
     */
    fun startAgent(goal: String): Boolean {
        if (!isConnected) {
            AppLog.w(TAG, "startAgent 失败：无障碍服务未连接")
            return false
        }
        if (goal.isBlank()) return false
        if (MeetingSessionBus.isActive) {
            AppLog.w(TAG, "startAgent 失败：会议正在录制")
            return false
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { startAgentOnMain(goal) }
            return true
        }
        return startAgentOnMain(goal)
    }

    private fun startAgentOnMain(goal: String): Boolean {
        if (MeetingSessionBus.isActive) {
            AppLog.w(TAG, "startAgent 失败：会议正在录制")
            return false
        }
        val machine = agentMachine ?: run {
            AppLog.w(TAG, "startAgent 失败：AgentStateMachine 未创建")
            return false
        }
        val started = machine.start(goal)
        if (started) {
            overlayManager?.activate()
            overlayManager?.showTaskPanel()
        }
        return started
    }

    fun pauseAgent() {
        agentMachine?.pause()
    }

    fun resumeAgent() {
        agentMachine?.resume()
    }

    fun stopAgent() {
        agentMachine?.stop()
    }

    /** Forwards a numbered manual choice from the panel, badge or (future) voice command. */
    fun chooseCandidate(number: Int) {
        agentMachine?.choose(number)
    }

    /**
     * Settings/ADB debug entry: runs the voice capture chain without Bixby detection or BACK.
     * Real trigger gates (switch, idle, agent, screen, call, model, permission) still apply.
     */
    fun simulateBixbyTrigger() {
        val trigger = bixbyTrigger
        if (trigger == null || !trigger.simulate()) {
            AppLog.w(TAG, "无法模拟 Bixby 触发：语音触发器未创建")
        }
    }

    /**
     * Closes an IME left open by the agent after typing. Only sends BACK when an input-method
     * window is actually present, so it never navigates the target app by accident.
     */
    fun hideImeIfVisible() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { hideImeIfVisible() }
            return
        }
        val hasIme = runCatching {
            windows.any { window -> window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }.getOrDefault(false)
        if (hasIme) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            AppLog.i(TAG, "任务结束：已关闭输入法")
        }
    }

    /**
     * WeChat compatibility: when the target is WeChat and the tree is empty, temporarily append
     * the system Select to Speak service, wait for WeChat to expose its window again, and retry the
     * same accessibility prune. SST stays enabled only for the lifetime of the caller's task; see
     * [restoreSstForManualCapture] and [endRun].
     */
    private suspend fun captureViaWechatSst(
        emptySnapshot: ScreenSnapshot?,
        maxNodes: Int,
    ): ScreenSnapshot? {
        if (!isWechatTarget(emptySnapshot)) return null

        if (SelectToSpeakController.isEnabled(this)) {
            AppLog.i(TAG, "SST 已开启（用户手动），直接重试微信树")
            return pruneQuietly(maxNodes)
        }
        if (!SelectToSpeakController.isInstalled(this)) {
            AppLog.i(TAG, "微信空树：系统未安装随选朗读，继续原有兜底")
            return null
        }
        if (!SelectToSpeakController.canControl(this) && !ShizukuHelper.isReady()) {
            AppLog.w(TAG, "微信兼容需要 WRITE_SECURE_SETTINGS 或 Shizuku，继续原有兜底")
            return null
        }

        val previous = withContext(NonCancellable) {
            SelectToSpeakController.enable(this@TriggerAccessibilityService)
        } ?: run {
            AppLog.w(TAG, "SST 自动启用失败（已开启/无权限/写入失败），继续原有兜底")
            return null
        }
        // Track the restore list before any suspension point. If this capture is cancelled during
        // the waits below, the finally block can still return the system to its previous state.
        if (sstRestoreList == null) {
            sstRestoreList = previous
            sstEnabledByUs = true
        }
        AppLog.i(TAG, "SST 已临时启用，切换一次系统窗口以刷新微信树")
        var compatible = false
        try {
            // Opening and closing Quick Settings changes the focused system window without leaving
            // WeChat. On Android 17 this is what makes WeChat rebuild its accessibility tree after
            // Select to Speak becomes active; launching an app from the background is blocked.
            performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            delay(400)
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(600)
            delay(SST_FIRST_RETRY_MS)
            var snapshot = pruneQuietly(maxNodes)
            if (snapshot == null || snapshot.nodes.isEmpty() || snapshot.packageName != WECHAT_PACKAGE) {
                AppLog.i(
                    TAG,
                    "SST 首次重试仍不可用（pkg=${snapshot?.packageName}），" +
                        "${SST_SECOND_RETRY_MS}ms 后再试",
                )
                delay(SST_SECOND_RETRY_MS)
                snapshot = pruneQuietly(maxNodes)
            }
            if (snapshot == null || snapshot.nodes.isEmpty() || snapshot.packageName != WECHAT_PACKAGE) {
                AppLog.w(
                    TAG,
                    "SST 兼容抓取失败或抓到非微信窗口（pkg=${snapshot?.packageName}），恢复原无障碍列表",
                )
                return null
            }
            compatible = true
            AppLog.i(
                TAG,
                "SST 兼容抓取成功 pkg=${snapshot.packageName} nodes=${snapshot.nodes.size}",
            )
            return snapshot
        } finally {
            if (!compatible) {
                restoreTrackedSst("SST 兼容抓取失败/取消")
            }
        }
    }

    /**
     * WeChat may expose its package even when the window root has no children. Prefer the pruned
     * snapshot's package, then fall back to the active root/window roots (only for empty trees).
     */
    private fun isWechatTarget(snapshot: ScreenSnapshot?): Boolean {
        if (snapshot?.packageName == WECHAT_PACKAGE) return true

        val active = runCatching { rootInActiveWindow }.getOrNull()
        try {
            if (active?.packageName?.toString() == WECHAT_PACKAGE) return true
        } finally {
            if (active != null) runCatching { active.recycle() }
        }

        return runCatching {
            windows.any { window ->
                val root = runCatching { window.root }.getOrNull() ?: return@any false
                try {
                    root.packageName?.toString() == WECHAT_PACKAGE
                } finally {
                    runCatching { root.recycle() }
                }
            }
        }.getOrDefault(false)
    }

    private suspend fun pruneQuietly(maxNodes: Int): ScreenSnapshot? =
        withContext(Dispatchers.Default) {
            runCatching {
                UiTreePruner.prune(this@TriggerAccessibilityService, maxNodes)
            }.onFailure { error ->
                AppLog.w(TAG, "SST 重试读取无障碍树失败: ${error.message}")
            }.getOrNull()
        }

    /** Manual/overlay capture: restore SST synchronously before returning the snapshot. */
    private suspend fun restoreSstForManualCapture() {
        restoreTrackedSst("手动抓取结束")
    }

    /** Restores the list recorded by [captureViaWechatSst] and clears the tracking fields. */
    private suspend fun restoreTrackedSst(reason: String) {
        val previous = sstRestoreList ?: return
        if (!sstEnabledByUs) {
            sstRestoreList = null
            return
        }
        sstRestoreList = null
        sstEnabledByUs = false
        val restored = withContext(NonCancellable + Dispatchers.IO) {
            SelectToSpeakController.restore(this@TriggerAccessibilityService, previous)
        }
        AppLog.i(TAG, "SST 恢复${if (restored) "成功" else "失败"}（$reason）")
    }

    /**
     * Real task end / service teardown: best-effort restore on an independent IO coroutine so
     * teardown cannot cancel it. A process kill can still interrupt this, which is why the list is
     * only changed for the duration of a task.
     */
    private fun restoreSstAsync(reason: String) {
        if (sstRestoreList == null) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            restoreTrackedSst(reason)
        }
    }

    /**
     * Android 17 advanced protection can hide every child of third-party windows from
     * accessibility. When Shizuku is ready we run a one-shot `uiautomator dump` for the current
     * screen, parse it with the same compact format, and discard the temporary file. This is only
     * called after both accessibility reads returned empty, and it never keeps Shizuku bound.
     */
    private suspend fun captureViaUiautomatorFallback(): ScreenSnapshot? {
        if (!ShizukuHelper.isReady()) {
            AppLog.i(TAG, "无障碍树为空，Shizuku 未就绪，跳过 uiautomator 兜底")
            return null
        }
        AppLog.i(TAG, "无障碍树为空，尝试 Shizuku uiautomator 兜底")
        return try {
            val xml = ShizukuHelper.dumpUiHierarchy() ?: run {
                AppLog.w(TAG, "uiautomator 兜底未返回界面树")
                return null
            }
            val metrics = resources.displayMetrics
            val fallback = UiautomatorTreeParser.parse(
                xml,
                metrics.widthPixels,
                metrics.heightPixels,
            )
            if (fallback == null || fallback.nodes.isEmpty()) {
                AppLog.w(TAG, "uiautomator 兜底解析为空")
                null
            } else {
                AppLog.i(
                    TAG,
                    "uiautomator 兜底成功 pkg=${fallback.packageName} " +
                        "nodes=${fallback.nodes.size} source=${fallback.source}",
                )
                fallback
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLog.w(TAG, "uiautomator 兜底失败: ${error.message}")
            null
        }
    }

    /** Immediately hides or removes the floating ball when the settings switch changes. */
    fun setOverlayEnabled(enabled: Boolean) {
        overlayManager?.setEnabled(enabled)
    }

    /**
     * Loads the floating ball on demand. Returns false when the service is disconnected, the
     * manager is not ready, or the user disabled the overlay in settings.
     */
    fun activateOverlay(): Boolean {
        if (!isConnected) return false
        val manager = overlayManager ?: return false
        return manager.activate()
    }

    fun hideOverlay() {
        overlayManager?.hide()
    }

    val isOverlayVisible: Boolean
        get() = overlayManager?.isVisible == true

    /**
     * Takes a display screenshot through the accessibility API. Does not require Shizuku and does
     * not depend on the IDLE/RUNNING package filter.
     */
    suspend fun captureScreenshot(
        maxWidth: Int = 720,
        quality: Int = 70,
    ): com.yyh.aiphone.service.ScreenshotResult =
        AccessibilityScreenCapture.capture(this, maxWidth, quality)

    /**
     * Creates the overlay manager once per service connection and follows the persisted switch.
     * It only grants/removes permission; the overlay itself is loaded explicitly through
     * [activateOverlay]. The collector is cancelled in onUnbind/onDestroy so no window or
     * coroutine survives.
     */
    private fun startOverlay() {
        serviceScope?.cancel()
        bixbyTrigger?.destroy()
        bixbyTrigger = null
        overlayManager?.destroy()
        overlayManager = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope
        val trigger = BixbyVoiceTrigger(this, scope)
        bixbyTrigger = trigger
        val manager = FloatingCapsuleManager(this)
        manager.setAgentControls(
            onPause = { pauseAgent() },
            onResume = { resumeAgent() },
            onChoose = { number -> chooseCandidate(number) },
            onStop = { stopAgent() },
        )
        overlayManager = manager
        scope.launch {
            SettingsRepository(this@TriggerAccessibilityService).overlayEnabled
                .catch { error ->
                    AppLog.w(TAG, "读取悬浮球开关失败: ${error.message}")
                    emit(true)
                }
                .collect { enabled -> manager.setEnabled(enabled) }
        }
    }

    /** Creates the agent for this service connection and mirrors its state for the settings UI. */
    private fun startAgentMachine() {
        agentMachine?.destroy()
        val scope = serviceScope ?: return
        val machine = AgentStateMachine(this, SettingsRepository(this))
        agentMachine = machine
        scope.launch {
            machine.state.collect { state -> _agentState.value = state }
        }
        AppLog.i(TAG, "AgentStateMachine 已创建")
    }

    private fun teardownOverlay() {
        agentMachine?.destroy()
        agentMachine = null
        _agentState.value = AgentUiState()
        bixbyTrigger?.destroy()
        bixbyTrigger = null
        overlayManager?.destroy()
        overlayManager = null
        serviceScope?.cancel()
        serviceScope = null
        OverlayStatusBus.reset()
    }

    private fun applyIdleConfig() {
        val info = serviceInfo ?: run {
            AppLog.w(TAG, "serviceInfo 为空，无法应用 IDLE 配置")
            return
        }
        info.packageNames = null
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        info.flags = FULL_FLAGS
        info.notificationTimeout = NOTIFICATION_TIMEOUT_MS
        serviceInfo = info
        _state.update { it.copy(mode = RunMode.IDLE) }
        lastRunEndedAt = SystemClock.uptimeMillis()
        AppLog.i(
            TAG,
            "进入 IDLE：packageNames=null, eventTypes=windowStateChanged, flags=$FULL_FLAGS",
        )
    }

    private fun clearInstance() {
        if (instance !== this) return
        instance = null
        _state.update { it.copy(connected = false, mode = RunMode.IDLE) }
    }

    companion object {
        private const val TAG = "Accessibility"
        private const val NOTIFICATION_TIMEOUT_MS = 100L
        private const val IDLE_GRACE_MS = 800L
        private const val WECHAT_PACKAGE = "com.tencent.mm"
        private const val SST_FIRST_RETRY_MS = 1_500L
        private const val SST_SECOND_RETRY_MS = 600L

        private const val FULL_FLAGS = AccessibilityServiceInfo.DEFAULT or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY

        val BIXBY_PACKAGES: Set<String> = setOf(
            "com.samsung.android.bixby.agent",
            "com.samsung.android.bixby.service",
        )

        private val _state = MutableStateFlow(ServiceState())
        val state: StateFlow<ServiceState> = _state.asStateFlow()

        private val _agentState = MutableStateFlow(AgentUiState())
        val agentState: StateFlow<AgentUiState> = _agentState.asStateFlow()

        @Volatile
        private var instance: TriggerAccessibilityService? = null

        @Volatile
        private var lastLoggedPackage: String? = null

        fun current(): TriggerAccessibilityService? = instance
    }
}
