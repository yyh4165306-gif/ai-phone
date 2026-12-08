package com.yyh.aiphone.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.yyh.aiphone.agent.ScreenSnapshot
import com.yyh.aiphone.agent.UiautomatorTreeParser
import com.yyh.aiphone.agent.UiTreePruner
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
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
    @Volatile
    private var lastRunEndedAt: Long = 0L

    val overlay: FloatingCapsuleManager?
        get() = overlayManager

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
        teardownOverlay()
        clearInstance()
        AppLog.i(TAG, "无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownOverlay()
        clearInstance()
        AppLog.i(TAG, "无障碍服务已销毁")
        super.onDestroy()
    }

    val isConnected: Boolean
        get() = instance === this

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
    suspend fun captureSnapshot(maxNodes: Int = 60): ScreenSnapshot? {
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
                    UiTreePruner.prune(this@TriggerAccessibilityService, maxNodes)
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
                        UiTreePruner.prune(this@TriggerAccessibilityService, maxNodes)
                    }.getOrNull()
                }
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
        overlayManager?.destroy()
        overlayManager = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope
        val manager = FloatingCapsuleManager(this)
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

    private fun teardownOverlay() {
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

        @Volatile
        private var instance: TriggerAccessibilityService? = null

        @Volatile
        private var lastLoggedPackage: String? = null

        fun current(): TriggerAccessibilityService? = instance
    }
}
