package com.yyh.aiphone.trigger

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.agent.AgentStatus
import com.yyh.aiphone.asr.AsrCaptureActivity
import com.yyh.aiphone.asr.VoiceResult
import com.yyh.aiphone.asr.VoiceSource
import com.yyh.aiphone.asr.VoiceTriggerBus
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.service.RunMode
import com.yyh.aiphone.service.TriggerAccessibilityService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Turns a Bixby voice surface into one end-to-end voice request:
 *
 *   detect → gate → 350 ms confirm → close Bixby with BACK → launch capture Activity → await
 *   → start the agent.
 *
 * Everything is single-flight. A request that fails or is dismissed sets a short cooldown; BACK
 * failures also latch the current Bixby session for 30 s so repeated events cannot fight the UI.
 * No microphone, TTS or Activity is started here: [AsrCaptureActivity] owns the prompt and the
 * recording, and only runs after all gates pass.
 */
class BixbyVoiceTrigger(
    private val service: TriggerAccessibilityService,
    private val scope: CoroutineScope,
) {

    private val repository = SettingsRepository(service)
    private val app = service.application as AiPhoneApp

    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var destroyed = false

    @Volatile
    private var lastTriggerAt = 0L

    @Volatile
    private var cooldownUntil = 0L

    @Volatile
    private var sessionLockUntil = 0L

    private val now: Long
        get() = SystemClock.uptimeMillis()

    /** Async entry point from [TriggerAccessibilityService.onAccessibilityEvent]. */
    fun onBixbyEvent(
        packageName: String?,
        className: String?,
        eventType: Int,
        texts: List<CharSequence?>,
    ) {
        if (destroyed) return
        scope.launch {
            if (!BixbyTriggerDetector.isBixbyPackage(packageName)) return@launch
            val signature = BixbyTriggerDetector.signatureOf(
                packageName = packageName,
                className = className,
                eventType = eventType,
                texts = texts,
            )
            val allowUnknownAgentClass =
                packageName == BixbyTriggerDetector.BIXBY_AGENT_PACKAGE
            when (
                val verdict = BixbyTriggerDetector.inspect(
                    className = className,
                    texts = texts,
                    allowUnknownAgentClass = allowUnknownAgentClass,
                )
            ) {
                is BixbyEventVerdict.VoiceUi -> {
                    if (!verdict.matchedClass && !verdict.matchedText) {
                        AppLog.i(TAG, "Bixby 未知类名兜底命中：${signature.format()}")
                    } else {
                        AppLog.i(
                            TAG,
                            "Bixby 语音界面命中（class=${verdict.matchedClass} " +
                                "text=${verdict.matchedText}）：${signature.format()}",
                        )
                    }
                }

                BixbyEventVerdict.ExcludedClass -> {
                    AppLog.d(TAG, "Bixby 事件命中排除类名，忽略：${signature.format()}")
                    return@launch
                }

                BixbyEventVerdict.Ignored -> {
                    // Log the metadata only so the real Bixby class names can be calibrated on a
                    // device without ever recording the spoken text.
                    AppLog.d(TAG, "Bixby 事件无语音界面提示，忽略：${signature.format()}")
                    return@launch
                }
            }
            attemptTrigger(skipBixbyConfirmation = false)
        }
    }

    /**
     * Debug/settings entry: skips Bixby detection and BACK, but still applies every other gate
     * (switch, idle, agent, screen/keyguard, call, model, permission, cooldown) and opens the same
     * capture Activity. The own-app-foreground gate is skipped because the caller is the settings
     * screen itself.
     */
    fun simulate(): Boolean {
        if (destroyed) return false
        scope.launch { attemptTrigger(skipBixbyConfirmation = true) }
        return true
    }

    fun destroy() {
        destroyed = true
    }

    private suspend fun attemptTrigger(skipBixbyConfirmation: Boolean) {
        if (!inFlight.compareAndSet(false, true)) {
            AppLog.d(TAG, "已有 Bixby 语音流程进行中，忽略本次触发")
            return
        }
        try {
            val rejection = gateRejection(skipOwnAppCheck = skipBixbyConfirmation)
            if (rejection != null) {
                AppLog.d(TAG, "Bixby 触发被门控拒绝：$rejection")
                return
            }

            if (!skipBixbyConfirmation) {
                delay(CONFIRM_DELAY_MS)
                if (TriggerAccessibilityService.state.value.mode != RunMode.IDLE) {
                    AppLog.i(TAG, "确认阶段服务已离开 IDLE，取消触发")
                    return
                }
                if (!isBixbyForeground()) {
                    AppLog.i(TAG, "确认阶段 Bixby 已不在前台，取消触发")
                    return
                }
            }

            lastTriggerAt = now

            if (!skipBixbyConfirmation && !dismissBixby()) {
                AppLog.w(TAG, "连续两次 BACK 后 Bixby 仍在前台，不启动录音")
                cooldown(BACK_FAILURE_COOLDOWN_MS)
                lockBixbySession()
                return
            }

            val requestId = VoiceTriggerBus.newRequest(VoiceSource.BIXBY)
            val started = runCatching {
                AsrCaptureActivity.start(service, requestId, VoiceSource.BIXBY)
            }.onFailure { error ->
                AppLog.w(TAG, "Activity launch 失败：${error.message}")
            }.isSuccess
            if (!started) {
                VoiceTriggerBus.cancelRequest(requestId)
                cooldown(BACK_FAILURE_COOLDOWN_MS)
                return
            }
            if (!awaitCaptureForeground()) {
                VoiceTriggerBus.cancelRequest(requestId)
                cooldown(BACK_FAILURE_COOLDOWN_MS)
                return
            }

            when (val result = VoiceTriggerBus.await(requestId, RESULT_TIMEOUT_MS)) {
                is VoiceResult.Execute -> {
                    val preview = result.text
                        .replace(Regex("\\s+"), " ")
                        .take(80)
                    AppLog.i(
                        TAG,
                        "Bixby 语音识别完成（${result.text.length} 字）：$preview",
                    )
                    // A simulated run is launched from the settings screen, so our own app is
                    // expected to be back in front after the capture Activity closes. The agent
                    // refuses to run while our own settings are foreground; return to the home
                    // screen first so the debug path can exercise the full execution chain.
                    if (skipBixbyConfirmation) {
                        if (service.isOwnAppForeground()) {
                            AppLog.i(TAG, "模拟触发：先回到桌面，避免 Agent 操作设置页")
                            withContext(Dispatchers.Main.immediate) {
                                runCatching {
                                    service.performGlobalAction(
                                        AccessibilityService.GLOBAL_ACTION_HOME,
                                    )
                                }
                            }
                            delay(300)
                        }
                    } else if (!awaitOwnAppLeft()) {
                        AppLog.w(TAG, "语音界面仍未退出，放弃启动 Agent")
                        cooldown(FAILURE_COOLDOWN_MS)
                        return
                    }
                    val agentStarted = service.startAgent(result.text)
                    if (agentStarted) {
                        AppLog.i(TAG, "已从 Bixby 语音启动 Agent")
                    } else {
                        AppLog.w(TAG, "Bixby 语音启动 Agent 被拒绝（任务运行中或服务未就绪）")
                    }
                    cooldown(FAILURE_COOLDOWN_MS)
                }

                is VoiceResult.Cancelled -> {
                    AppLog.i(TAG, "Bixby 语音输入已取消：${result.reason ?: "无原因"}")
                    cooldown(FAILURE_COOLDOWN_MS)
                }

                is VoiceResult.Error -> {
                    AppLog.w(TAG, "Bixby 语音输入失败：${result.error.message}")
                    cooldown(FAILURE_COOLDOWN_MS)
                }

                null -> {
                    AppLog.w(TAG, "等待 Bixby 语音结果超时（${RESULT_TIMEOUT_MS}ms）")
                    cooldown(BACK_FAILURE_COOLDOWN_MS)
                    if (isBixbyForeground()) lockBixbySession()
                }
            }
        } finally {
            inFlight.set(false)
        }
    }

    /**
     * Returns a human-readable rejection reason, or null when the trigger may proceed. Runs on the
     * Main dispatcher because [TriggerAccessibilityService.isOwnAppForeground] and BACK need it.
     */
    private suspend fun gateRejection(skipOwnAppCheck: Boolean): String? {
        val settings = runCatching { repository.settings.first() }.getOrNull()
        if (settings?.bixbyCaptureEnabled != true) return "Bixby 抢词开关关闭"
        if (!service.isConnected) return "无障碍服务未连接"
        if (MeetingSessionBus.isActive) return "会议正在录制"
        if (TriggerAccessibilityService.state.value.mode != RunMode.IDLE) return "服务不是待机状态"

        val agentStatus = TriggerAccessibilityService.agentState.value.status
        if (agentStatus in ACTIVE_AGENT_STATES) return "Agent 正在运行"

        if (!skipOwnAppCheck && service.isOwnAppForeground()) return "本应用在前台"

        val power = service.getSystemService(PowerManager::class.java)
        if (power?.isInteractive != true) return "屏幕关闭"
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) return "锁屏"

        val audio = service.getSystemService(AudioManager::class.java)
        if (audio != null &&
            (audio.mode == AudioManager.MODE_IN_CALL ||
                audio.mode == AudioManager.MODE_IN_COMMUNICATION)
        ) {
            return "通话中"
        }

        if (!app.asrModelManager.isReady()) return "端侧语音模型未就绪"
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "未授予麦克风权限"
        }

        val nowValue = now
        if (nowValue < sessionLockUntil) return "Bixby 会话锁存中"
        if (nowValue < cooldownUntil) return "冷却中"
        if (lastTriggerAt > 0 && nowValue - lastTriggerAt <= MIN_TRIGGER_INTERVAL_MS) {
            return "触发间隔不足 ${MIN_TRIGGER_INTERVAL_MS}ms"
        }
        return null
    }

    /**
     * Sends BACK on the main thread and waits for Bixby to leave the foreground. Bixby may close
     * itself during the 350 ms confirmation window, so never send BACK without re-checking first:
     * an unconditional BACK would navigate the underlying app (e.g. leave a WeChat chat).
     *
     * The first BACK may still target a visible (possibly non-active) Bixby window because
     * VoiceInteractionSession does not always report `isActive`. The second BACK is only sent when
     * Bixby is still genuinely active, so a closing animation cannot consume it and pop the
     * underlying app.
     */
    private suspend fun dismissBixby(): Boolean {
        if (!isBixbyForeground()) {
            AppLog.i(TAG, "Bixby 已自行关闭，跳过 BACK")
            return true
        }
        sendBack(attempt = 1)
        delay(250)
        if (!isBixbyActive()) {
            AppLog.i(TAG, "第一次 BACK 后 Bixby 已不在活动前台")
            return true
        }
        AppLog.i(TAG, "Bixby 仍在前台，再发送一次 BACK")
        sendBack(attempt = 2)
        delay(250)
        val exited = !isBixbyActive()
        AppLog.i(
            TAG,
            "第二次 BACK 后 Bixby ${if (exited) "已退出" else "仍在活动前台"}",
        )
        return exited
    }

    private suspend fun sendBack(attempt: Int) {
        AppLog.i(TAG, "发送第 $attempt 次 BACK")
        val sent = withContext(Dispatchers.Main.immediate) {
            runCatching {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }.getOrDefault(false)
        }
        if (sent) {
            AppLog.i(TAG, "第 $attempt 次 BACK 已发送")
        } else {
            AppLog.w(TAG, "第 $attempt 次 BACK 未被系统接受")
        }
    }

    /**
     * Bixby's voice surface may be an application window, an accessibility overlay or a
     * VoiceInteractionSession whose window reports `isActive` unreliably. Check the active root
     * first, then any Bixby window root that is either active or visible to the user.
     */
    private suspend fun isBixbyForeground(): Boolean {
        val activePackage = service.activePackageName()
        if (activePackage?.let { it in BixbyTriggerDetector.BIXBY_PACKAGES } == true) return true
        return withContext(Dispatchers.Main.immediate) {
            runCatching {
                service.windows.any { window ->
                    val root = runCatching { window.root }.getOrNull() ?: return@any false
                    try {
                        val isBixby = root.packageName?.toString()
                            ?.let { it in BixbyTriggerDetector.BIXBY_PACKAGES } == true
                        isBixby && (window.isActive || root.isVisibleToUser)
                    } finally {
                        runCatching { root.recycle() }
                    }
                }
            }.getOrDefault(false)
        }
    }

    /**
     * startActivity() gives no signal when Android blocks a background activity launch. Poll until
     * our own capture Activity is the active window, or give up without waiting for a result.
     */
    private suspend fun awaitCaptureForeground(): Boolean {
        val startedAt = now
        val deadline = startedAt + ACTIVITY_FOREGROUND_TIMEOUT_MS
        while (now < deadline) {
            if (service.activePackageName() == service.packageName ||
                service.isOwnAppForeground()
            ) {
                AppLog.i(TAG, "语音界面已到前台（耗时 ${now - startedAt}ms）")
                return true
            }
            delay(ACTIVITY_FOREGROUND_POLL_MS)
        }
        AppLog.w(
            TAG,
            "语音界面未能到前台（可能被后台 Activity 启动限制拦截，" +
                "等待 ${now - startedAt}ms）",
        )
        return false
    }

    /**
     * Strict "Bixby still owns the active window" check. Used before a second BACK so a closing
     * animation (visible but no longer active) is never popped into the underlying app.
     */
    private suspend fun isBixbyActive(): Boolean {
        val activePackage = service.activePackageName()
        if (activePackage?.let { it in BixbyTriggerDetector.BIXBY_PACKAGES } == true) return true
        return withContext(Dispatchers.Main.immediate) {
            runCatching {
                service.windows.any { window ->
                    if (!window.isActive) return@any false
                    val root = runCatching { window.root }.getOrNull() ?: return@any false
                    try {
                        root.packageName?.toString()
                            ?.let { it in BixbyTriggerDetector.BIXBY_PACKAGES } == true
                    } finally {
                        runCatching { root.recycle() }
                    }
                }
            }.getOrDefault(false)
        }
    }

    /**
     * The capture Activity is excluded from recents and calls finishAndRemoveTask(); poll until
     * the active application window is no longer ours before starting the agent.
     */
    private suspend fun awaitOwnAppLeft(): Boolean {
        val deadline = now + ACTIVITY_EXIT_TIMEOUT_MS
        while (now < deadline) {
            val packageName = service.activePackageName()
            if (packageName != service.packageName) return true
            delay(ACTIVITY_EXIT_POLL_MS)
        }
        return false
    }

    private fun cooldown(durationMs: Long) {
        cooldownUntil = now + durationMs
    }

    private fun lockBixbySession() {
        sessionLockUntil = now + SESSION_LOCK_MS
        AppLog.i(TAG, "Bixby 会话锁存 ${SESSION_LOCK_MS}ms")
    }

    private companion object {
        const val TAG = "BixbyTrigger"
        const val CONFIRM_DELAY_MS = 350L
        const val RESULT_TIMEOUT_MS = 30_000L
        const val MIN_TRIGGER_INTERVAL_MS = 5_000L
        const val FAILURE_COOLDOWN_MS = 5_000L
        const val BACK_FAILURE_COOLDOWN_MS = 10_000L
        const val SESSION_LOCK_MS = 30_000L
        const val ACTIVITY_FOREGROUND_TIMEOUT_MS = 2_000L
        const val ACTIVITY_FOREGROUND_POLL_MS = 100L
        const val ACTIVITY_EXIT_TIMEOUT_MS = 1_500L
        const val ACTIVITY_EXIT_POLL_MS = 100L

        val ACTIVE_AGENT_STATES = setOf(
            AgentStatus.RUNNING,
            AgentStatus.WAITING_HUMAN,
            AgentStatus.WAITING_CHOICE,
        )
    }
}
